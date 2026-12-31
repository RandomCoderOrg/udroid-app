package org.randomcoder.udroid.runtime

import android.content.Context
import android.util.Log
import org.randomcoder.udroid.audio.AudioEndpoint
import org.randomcoder.udroid.install.AndroidRootfsConfigurator
import org.randomcoder.udroid.install.ProotRuntime
import org.randomcoder.udroid.install.RootfsInstallationPipeline
import org.randomcoder.udroid.wayland.WaylandRuntimePaths
import java.io.File
import java.nio.file.Files

data class ProotTerminalLaunch(
    val executable: String,
    val workingDirectory: String,
    val arguments: Array<String>,
    val environment: Array<String>,
    val rootfs: File,
    val mounts: List<ResolvedProotMount>,
    val guestWorkingDirectory: String,
)

object InstalledRootfsResolver {
    fun resolve(
        context: Context,
        name: String? = null,
    ): File = InstalledRootfsRegistry(context).resolve(name)
}

object ProotTerminalLaunchBuilder {
    fun create(
        context: Context,
        runtime: ProotRuntime,
        rootfs: File = InstalledRootfsResolver.resolve(context),
        x11SocketDirectory: File? = null,
        audioEndpoint: AudioEndpoint? = null,
        launchProfile: ProotLaunchProfile? = null,
        requestedWorkingDirectory: String? = null,
        waylandRuntimeDirectory: File? = null,
    ): ProotTerminalLaunch {
        require(RootfsInstallationPipeline.isReady(rootfs)) {
            "The selected Linux image is not ready"
        }
        if (waylandRuntimeDirectory != null) {
            require(waylandRuntimeDirectory.isDirectory) {
                "The Wayland runtime directory is unavailable"
            }
            val guestMountTarget = File(rootfs, "tmp/udroid-wayland")
            check(guestMountTarget.mkdirs() || guestMountTarget.isDirectory) {
                "Could not create the guest Wayland runtime directory"
            }
        }
        runCatching { AndroidRootfsConfigurator().configureShellProfile(rootfs) }
            .onFailure { error ->
                Log.w("uDroidTerminal", "Could not refresh guest shell integration", error)
            }
        val linker = AndroidExecutableCommand.systemLinkerPath()
        val temporaryDirectory =
            File(context.cacheDir, "proot").apply {
                check(mkdirs() || isDirectory) {
                    "Could not create PRoot temporary storage"
                }
            }
        val guestHome =
            if (File(rootfs, "root").isDirectory) {
                "/root"
            } else {
                "/"
            }
        val guestShell =
            findGuestShell(rootfs)
                ?: error("The installed Linux image has no supported shell")
        val mounts =
            ProotMountResolver.resolve(
                context = context,
                rootfs = rootfs,
                profile = ProotMountProfileStore(context).load(rootfs.name),
                sessionMounts =
                    ProotMountResolver.sessionMounts(
                        x11SocketDirectory = x11SocketDirectory?.absolutePath,
                        audioAuthDirectory = audioEndpoint?.hostAuthDirectory?.absolutePath,
                        waylandRuntimeDirectory = waylandRuntimeDirectory?.absolutePath,
                    ),
            )
        val environmentProfile = ProotEnvironmentProfileStore(context).load(rootfs.name)
        val compatibility = ProotCompatibilityConfigurationStore(context).load(rootfs.name)
        val additionalProotArguments = ProotLaunchFlags.load()
        val guestEnvironment = ProotEnvironmentResolver.resolve(environmentProfile)
        val managedEnvironment =
            ProotEnvironmentResolver.resolveManagedOverrides(environmentProfile)
        val guestWorkingDirectory =
            resolveGuestWorkingDirectory(rootfs, mounts, requestedWorkingDirectory, guestHome)
        val launchOptions = RootfsLaunchOptionsStore(context).load(rootfs.name)
        val backend = launchOptions.backend
        val chrootNgPath =
            if (backend == RootfsExecutionBackend.CHROOT_NG) {
                ChrootNgRuntimeInstaller.install(context).absolutePath
            } else null

        val arguments =
            buildArguments(
                linker = linker,
                prootPath = runtime.executable.absolutePath,
                rootfsPath = ProotPathContract.rootfsPath(context, rootfs),
                guestHome = guestHome,
                guestWorkingDirectory = guestWorkingDirectory,
                guestShell = guestShell,
                x11SocketDirectory = x11SocketDirectory?.absolutePath,
                waylandRuntimeDirectory = waylandRuntimeDirectory?.absolutePath,
                audioAuthDirectory = audioEndpoint?.hostAuthDirectory?.absolutePath,
                launchProfile = launchProfile,
                compatibility = compatibility,
                additionalProotArguments = additionalProotArguments,
                mounts = mounts,
                guestEnvironment = guestEnvironment,
                managedEnvironment = managedEnvironment,
                backend = backend,
                chrootNgPath = chrootNgPath,
                launchOptions = launchOptions,
            )
        val environment =
            buildEnvironment(
                androidHome = context.filesDir.absolutePath,
                loaderPath = runtime.loader.absolutePath,
                temporaryDirectory = temporaryDirectory.absolutePath,
                shmHelperLauncher = linker,
                prootPath = runtime.executable.absolutePath,
            )

        return ProotTerminalLaunch(
            executable = if (backend == RootfsExecutionBackend.CHROOT_NG) checkNotNull(chrootNgPath) else linker,
            workingDirectory = context.filesDir.absolutePath,
            arguments = arguments,
            environment = environment,
            rootfs = rootfs,
            mounts = mounts,
            guestWorkingDirectory = guestWorkingDirectory,
        )
    }

    internal fun buildArguments(
        linker: String,
        prootPath: String,
        rootfsPath: String,
        guestHome: String,
        guestWorkingDirectory: String = guestHome,
        guestShell: String,
        x11SocketDirectory: String? = null,
        waylandRuntimeDirectory: String? = null,
        audioAuthDirectory: String? = null,
        launchProfile: ProotLaunchProfile? = null,
        compatibility: ProotCompatibilityConfiguration = ProotCompatibilityConfiguration(),
        additionalProotArguments: List<String> = emptyList(),
        mounts: List<ResolvedProotMount> =
            ProotMountResolver.defaults(
                x11SocketDirectory,
                audioAuthDirectory,
                waylandRuntimeDirectory,
            ),
        guestEnvironment: List<String> = ProotEnvironmentResolver.resolve(),
        managedEnvironment: List<String> = emptyList(),
        backend: RootfsExecutionBackend = RootfsExecutionBackend.PROOT,
        chrootNgPath: String? = null,
        launchOptions: RootfsLaunchOptions = RootfsLaunchOptions(),
    ): Array<String> =
        buildList {
            val environment =
                buildList {
                    add("HOME=$guestHome")
                    add("USER=root")
                    add("LOGNAME=root")
                    add("SHELL=$guestShell")
                    addAll(guestEnvironment)
                    if (waylandRuntimeDirectory != null) {
                        add("XDG_RUNTIME_DIR=/tmp/udroid-wayland")
                        add("WAYLAND_DISPLAY=${WaylandRuntimePaths.SOCKET_NAME}")
                        add("XDG_SESSION_TYPE=wayland")
                        add("GDK_BACKEND=wayland")
                        add("QT_QPA_PLATFORM=wayland")
                        add("ELECTRON_OZONE_PLATFORM_HINT=wayland")
                        add("XDG_CURRENT_DESKTOP=UDROID")
                    } else if (x11SocketDirectory != null) {
                        add("DISPLAY=:0")
                    }
                    if (audioAuthDirectory != null) {
                        add("PULSE_SERVER=${AudioEndpoint.GUEST_SERVER}")
                        add("PULSE_COOKIE=${AudioEndpoint.GUEST_AUTH_DIRECTORY}/${AudioEndpoint.COOKIE_NAME}")
                    }
                }
            val shellCommand =
                listOf(guestShell) + if (guestShell.endsWith("bash")) listOf("--login") else emptyList()
            val command = ProotEnvironmentResolver.applyManagedOverrides(shellCommand, managedEnvironment)
            val rootfsCommand =
                RootfsExecutionCommand.build(
                    backend, prootPath, chrootNgPath, rootfsPath, guestWorkingDirectory,
                    mounts, launchProfile, compatibility, additionalProotArguments, environment, command,
                    launchOptions,
                )
            // TerminalSession passes the full vector to execvp(), including argv[0].
            if (backend == RootfsExecutionBackend.PROOT) add(linker)
            addAll(rootfsCommand)
        }.toTypedArray()

    internal fun buildEnvironment(
        androidHome: String,
        loaderPath: String,
        temporaryDirectory: String,
        shmHelperLauncher: String,
        prootPath: String,
    ): Array<String> =
        arrayOf(
            "ANDROID_DATA=/data",
            "ANDROID_ROOT=/system",
            "ANDROID_RUNTIME_ROOT=/apex/com.android.runtime",
            "ANDROID_TZDATA_ROOT=/apex/com.android.tzdata",
            "HOME=$androidHome",
            "PATH=/system/bin",
            "PROOT_LOADER=$loaderPath",
            "PROOT_TMP_DIR=$temporaryDirectory",
            "PROOT_SHM_HELPER_LAUNCHER=$shmHelperLauncher",
            "PROOT_SHM_HELPER_EXECUTABLE=$prootPath",
            "TMPDIR=$temporaryDirectory",
        )

    internal fun findGuestShell(rootfs: File): String? =
        listOf("/bin/bash", "/usr/bin/bash", "/bin/sh")
            .firstOrNull { guestPath ->
                File(rootfs, guestPath.removePrefix("/")).let { candidate ->
                    candidate.isFile || Files.isSymbolicLink(candidate.toPath())
                }
            }

    internal fun resolveGuestWorkingDirectory(
        rootfs: File,
        mounts: List<ResolvedProotMount>,
        requestedPath: String?,
        fallback: String,
    ): String {
        if (requestedPath == null ||
            requestedPath.length > 4096 ||
            !requestedPath.startsWith('/') ||
            requestedPath.any(Char::isISOControl) ||
            requestedPath.split('/').any { it == "." || it == ".." }
        ) {
            return fallback
        }
        val mount =
            mounts
                .filter {
                    requestedPath == it.guestTarget ||
                        requestedPath.startsWith("${it.guestTarget.trimEnd('/')}/")
                }
                .maxByOrNull { it.guestTarget.length }
        val hostPath =
            if (mount == null) {
                File(rootfs, requestedPath.removePrefix("/"))
            } else {
                File(
                    mount.hostSource,
                    requestedPath.removePrefix(mount.guestTarget).removePrefix("/"),
                )
            }
        return requestedPath.takeIf { hostPath.isDirectory } ?: fallback
    }
}
