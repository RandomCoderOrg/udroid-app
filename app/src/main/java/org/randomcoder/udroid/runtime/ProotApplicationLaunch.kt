package org.randomcoder.udroid.runtime

import android.content.Context
import org.randomcoder.udroid.audio.AudioEndpoint
import org.randomcoder.udroid.install.ProotRuntime
import org.randomcoder.udroid.linuxapps.LinuxApplication
import org.randomcoder.udroid.wayland.WaylandRuntimePaths
import java.io.File

data class ProotApplicationLaunch(
    val command: List<String>,
    val workingDirectory: File,
    val environment: Map<String, String>,
    val mounts: List<ResolvedProotMount>,
)

object ProotApplicationLaunchBuilder {
    fun create(
        context: Context,
        runtime: ProotRuntime,
        rootfs: File,
        x11SocketDirectory: File?,
        application: LinuxApplication,
        audioEndpoint: AudioEndpoint? = null,
        launchProfile: ProotLaunchProfile? = null,
        waylandRuntimeDirectory: File? = null,
    ): ProotApplicationLaunch {
        require(application.executable.isNotBlank()) { "Application executable is empty" }
        require(x11SocketDirectory != null || waylandRuntimeDirectory != null) {
            "An X11 socket or Wayland runtime directory is required"
        }
        if (x11SocketDirectory != null) {
            require(x11SocketDirectory.isDirectory) { "The X11 socket directory is unavailable" }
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
        val guestHome = if (File(rootfs, "root").isDirectory) "/root" else "/"
        val guestWorkingDirectory =
            application.workingDirectory
                .takeIf { guestPathExists(rootfs, it, directory = true) }
                ?: guestHome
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
        val launchOptions = RootfsLaunchOptionsStore(context).load(rootfs.name)
        val backend = launchOptions.backend
        val chrootNgPath =
            if (backend == RootfsExecutionBackend.CHROOT_NG) {
                ChrootNgRuntimeInstaller.install(context).absolutePath
            } else null
        val prootArguments =
            buildArguments(
                prootPath = runtime.executable.absolutePath,
                rootfsPath = ProotPathContract.rootfsPath(context, rootfs),
                x11SocketDirectory = x11SocketDirectory?.absolutePath,
                waylandRuntimeDirectory = waylandRuntimeDirectory?.absolutePath,
                guestHome = guestHome,
                guestWorkingDirectory = guestWorkingDirectory,
                applicationArguments =
                    listOf(application.executable) + application.arguments,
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
        val temporaryDirectory =
            File(context.cacheDir, "proot").apply {
                check(mkdirs() || isDirectory) {
                    "Could not prepare PRoot temporary storage"
                }
            }
        return ProotApplicationLaunch(
            command =
                if (backend == RootfsExecutionBackend.CHROOT_NG) prootArguments else
                    AndroidExecutableCommand.create(runtime.executable, *prootArguments.drop(1).toTypedArray()),
            workingDirectory = context.filesDir,
            environment =
                ProotTerminalLaunchBuilder
                    .buildEnvironment(
                        androidHome = context.filesDir.absolutePath,
                        loaderPath = runtime.loader.absolutePath,
                        temporaryDirectory = temporaryDirectory.absolutePath,
                        shmHelperLauncher = AndroidExecutableCommand.systemLinkerPath(),
                        prootPath = runtime.executable.absolutePath,
                    ).associate {
                        val separator = it.indexOf('=')
                        it.substring(0, separator) to it.substring(separator + 1)
                    },
            mounts = mounts,
        )
    }

    internal fun buildArguments(
        prootPath: String,
        rootfsPath: String,
        x11SocketDirectory: String? = null,
        guestHome: String,
        guestWorkingDirectory: String,
        applicationArguments: List<String>,
        audioAuthDirectory: String? = null,
        launchProfile: ProotLaunchProfile? = null,
        waylandRuntimeDirectory: String? = null,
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
    ): List<String> {
        require(applicationArguments.isNotEmpty())
        require(x11SocketDirectory != null || waylandRuntimeDirectory != null) {
            "An X11 socket or Wayland runtime directory is required"
        }
        return buildList {
            val guestVariables = buildList {
                add("HOME=$guestHome")
                add("USER=root")
                add("LOGNAME=root")
                add("SHELL=/bin/sh")
                addAll(guestEnvironment)
                if (audioAuthDirectory != null) {
                    add("PULSE_SERVER=${AudioEndpoint.GUEST_SERVER}")
                    add("PULSE_COOKIE=${AudioEndpoint.GUEST_AUTH_DIRECTORY}/${AudioEndpoint.COOKIE_NAME}")
                }
                add("XDG_CURRENT_DESKTOP=UDROID")
                if (waylandRuntimeDirectory != null) {
                    add("XDG_RUNTIME_DIR=/tmp/udroid-wayland")
                    add("WAYLAND_DISPLAY=${WaylandRuntimePaths.SOCKET_NAME}")
                    add("XDG_SESSION_TYPE=wayland")
                    add("GDK_BACKEND=wayland")
                    add("QT_QPA_PLATFORM=wayland")
                    add("ELECTRON_OZONE_PLATFORM_HINT=wayland")
                } else {
                    add("DISPLAY=:0")
                    add("GDK_BACKEND=x11")
                    add("QT_QPA_PLATFORM=xcb")
                }
            }
            val overriddenCommand =
                ProotEnvironmentResolver.applyManagedOverrides(
                    applicationArguments,
                    managedEnvironment,
                )
            addAll(
                RootfsExecutionCommand.build(
                    backend, prootPath, chrootNgPath, rootfsPath, guestWorkingDirectory,
                    mounts, launchProfile, compatibility, additionalProotArguments,
                    guestVariables, overriddenCommand,
                    launchOptions,
                ),
            )
        }
    }

    private fun guestPathExists(
        rootfs: File,
        guestPath: String,
        directory: Boolean,
    ): Boolean {
        if (!guestPath.startsWith('/')) return false
        val root = rootfs.canonicalFile
        val target = File(root, guestPath.removePrefix("/")).canonicalFile
        if (target != root && !target.toPath().startsWith(root.toPath())) return false
        return if (directory) target.isDirectory else target.isFile
    }
}
