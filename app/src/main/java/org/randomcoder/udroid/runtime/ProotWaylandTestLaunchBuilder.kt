package org.randomcoder.udroid.runtime

import android.content.Context
import org.randomcoder.udroid.audio.AudioEndpoint
import org.randomcoder.udroid.install.ProotRuntime
import org.randomcoder.udroid.install.RootfsInstallationPipeline
import java.io.File

object ProotWaylandTestLaunchBuilder {
    private val simpleShmCandidates =
        listOf("/usr/bin/weston-simple-shm", "/usr/local/bin/weston-simple-shm")

    fun create(
        context: Context,
        runtime: ProotRuntime,
        rootfs: File,
        waylandRuntimeDirectory: File,
        audioEndpoint: AudioEndpoint? = null,
    ): ProotApplicationLaunch {
        require(File(rootfs, RootfsInstallationPipeline.READY_MARKER).isFile) {
            "The selected Linux image is not ready"
        }
        require(waylandRuntimeDirectory.isDirectory) {
            "The Wayland runtime directory is unavailable"
        }
        val guestExecutable =
            simpleShmCandidates.firstOrNull { File(rootfs, it.removePrefix("/")).isFile }
                ?: error(
                    "weston-simple-shm is not installed in this Linux image. " +
                        "Install weston/weston-clients or weston-tools inside the distro.",
                )
        val guestMountTarget = File(rootfs, "tmp/udroid-wayland")
        check(guestMountTarget.mkdirs() || guestMountTarget.isDirectory) {
            "Could not create the guest Wayland runtime directory"
        }
        val guestHome = if (File(rootfs, "root").isDirectory) "/root" else "/"
        val mounts =
            ProotMountResolver.resolve(
                context = context,
                rootfs = rootfs,
                profile = ProotMountProfileStore(context).load(rootfs.name),
                sessionMounts =
                    ProotMountResolver.sessionMounts(
                        x11SocketDirectory = null,
                        audioAuthDirectory = audioEndpoint?.hostAuthDirectory?.absolutePath,
                        waylandRuntimeDirectory = waylandRuntimeDirectory.absolutePath,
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
        val guestVariables =
            buildList {
                add("HOME=$guestHome")
                add("USER=root")
                add("LOGNAME=root")
                add("SHELL=/bin/sh")
                addAll(guestEnvironment)
                add("XDG_RUNTIME_DIR=/tmp/udroid-wayland")
                add("WAYLAND_DISPLAY=${org.randomcoder.udroid.wayland.WaylandRuntimePaths.SOCKET_NAME}")
                add("XDG_SESSION_TYPE=wayland")
                add("GDK_BACKEND=wayland")
                add("QT_QPA_PLATFORM=wayland")
            }
        val command =
            ProotEnvironmentResolver.applyManagedOverrides(
                listOf(guestExecutable),
                managedEnvironment,
            )
        val arguments =
            RootfsExecutionCommand.build(
                backend = backend,
                prootPath = runtime.executable.absolutePath,
                chrootNgPath = chrootNgPath,
                rootfsPath = ProotPathContract.rootfsPath(context, rootfs),
                guestWorkingDirectory = guestHome,
                mounts = mounts,
                launchProfile = null,
                compatibility = compatibility,
                additionalProotArguments = additionalProotArguments,
                guestEnvironment = guestVariables,
                guestCommand = command,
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
                if (backend == RootfsExecutionBackend.CHROOT_NG) arguments else
                    AndroidExecutableCommand.create(
                        runtime.executable,
                        *arguments.drop(1).toTypedArray(),
                    ),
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
}
