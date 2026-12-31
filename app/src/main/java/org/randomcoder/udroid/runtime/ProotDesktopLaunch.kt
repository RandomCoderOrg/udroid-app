package org.randomcoder.udroid.runtime

import android.content.Context
import org.randomcoder.udroid.audio.AudioEndpoint
import org.randomcoder.udroid.install.ProotRuntime
import org.randomcoder.udroid.install.RootfsInstallationPipeline
import org.randomcoder.udroid.wayland.WaylandRuntimePaths
import java.io.File

object ProotDesktopLaunchBuilder {
    fun create(
        context: Context,
        runtime: ProotRuntime,
        rootfs: File,
        x11SocketDirectory: File? = null,
        environment: DesktopEnvironment,
        configuration: DesktopConfiguration,
        audioEndpoint: AudioEndpoint? = null,
        launchProfile: ProotLaunchProfile? = null,
        waylandRuntimeDirectory: File? = null,
    ): ProotApplicationLaunch {
        require(RootfsInstallationPipeline.isReady(rootfs)) {
            "The selected Linux image is not ready"
        }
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
        val arguments =
            buildArguments(
                prootPath = runtime.executable.absolutePath,
                rootfsPath = ProotPathContract.rootfsPath(context, rootfs),
                x11SocketDirectory = x11SocketDirectory?.absolutePath,
                waylandRuntimeDirectory = waylandRuntimeDirectory?.absolutePath,
                guestHome = guestHome,
                environment = environment,
                configuration = configuration,
                audioAuthDirectory = audioEndpoint?.hostAuthDirectory?.absolutePath,
                launchProfile = launchProfile,
                compatibility = compatibility,
                additionalProotArguments = additionalProotArguments,
                mounts = mounts,
                guestEnvironment = guestEnvironment,
                managedEnvironment = managedEnvironment,
                hasDbusRunSession =
                    File(rootfs, "usr/bin/dbus-run-session").isFile ||
                        File(rootfs, "bin/dbus-run-session").isFile,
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
                if (backend == RootfsExecutionBackend.CHROOT_NG) arguments else
                    AndroidExecutableCommand.create(runtime.executable, *arguments.drop(1).toTypedArray()),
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
        waylandRuntimeDirectory: String? = null,
        guestHome: String,
        environment: DesktopEnvironment,
        configuration: DesktopConfiguration,
        hasDbusRunSession: Boolean,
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
    ): List<String> =
        buildList {
            val guestVariables = mutableListOf<String>().apply {
                add("HOME=$guestHome")
                add("USER=root")
                add("LOGNAME=root")
                add("SHELL=/bin/sh")
                addAll(guestEnvironment)
                if (audioAuthDirectory != null) {
                    add("PULSE_SERVER=${AudioEndpoint.GUEST_SERVER}")
                    add("PULSE_COOKIE=${AudioEndpoint.GUEST_AUTH_DIRECTORY}/${AudioEndpoint.COOKIE_NAME}")
                }
                add("XDG_CURRENT_DESKTOP=${environment.kind.desktopName}")
                add("DESKTOP_SESSION=${environment.id}")
                if (waylandRuntimeDirectory != null) {
                    add("XDG_RUNTIME_DIR=/tmp/udroid-wayland")
                    add("WAYLAND_DISPLAY=${WaylandRuntimePaths.SOCKET_NAME}")
                    add("XDG_SESSION_TYPE=wayland")
                    add("GDK_BACKEND=wayland")
                    add("QT_QPA_PLATFORM=wayland")
                    add("ELECTRON_OZONE_PLATFORM_HINT=wayland")
                } else {
                    add("DISPLAY=:0")
                    add("XDG_SESSION_TYPE=x11")
                    add("GDK_BACKEND=x11")
                    add("QT_QPA_PLATFORM=xcb")
                }
            }
            if (configuration.touchScaleEnabled) {
                guestVariables += listOf("GDK_SCALE=2", "QT_SCALE_FACTOR=2", "XCURSOR_SIZE=48")
            }
            val desktopCommand =
                buildList {
                    if (hasDbusRunSession) {
                        add("/usr/bin/dbus-run-session")
                        add("--")
                    }
                    add("/bin/sh")
                    add("-lc")
                    add(compositorScript(environment.kind, configuration.effectiveCompositingEnabled))
                    add("udroid-desktop")
                    addAll(environment.command)
                }
            val overriddenCommand =
                ProotEnvironmentResolver.applyManagedOverrides(desktopCommand, managedEnvironment)
            addAll(
                RootfsExecutionCommand.build(
                    backend, prootPath, chrootNgPath, rootfsPath, guestHome,
                    mounts, launchProfile, compatibility, additionalProotArguments,
                    guestVariables, overriddenCommand,
                    launchOptions,
                ),
            )
        }

    internal fun compositorScript(
        kind: DesktopEnvironmentKind,
        enabled: Boolean,
    ): String {
        val value = enabled.toString()
        if (kind == DesktopEnvironmentKind.XFCE) {
            return "if command -v xfconf-query >/dev/null 2>&1; then " +
                "attempt=0; " +
                "while [ \"\$attempt\" -lt 5 ]; do " +
                "xfconf-query -c xfwm4 -p /general/use_compositing " +
                "-n -t bool -s $value >/dev/null 2>&1 && break; " +
                "attempt=\$((attempt + 1)); sleep 0.2; " +
                "done; fi; exec \"\$@\""
        }
        val configuration =
            when (kind) {
                DesktopEnvironmentKind.XFCE -> error("Handled above")
                DesktopEnvironmentKind.PLASMA ->
                    "if command -v kwriteconfig6 >/dev/null 2>&1; then " +
                        "kwriteconfig6 --file kwinrc --group Compositing " +
                        "--key Enabled $value; " +
                        "elif command -v kwriteconfig5 >/dev/null 2>&1; then " +
                        "kwriteconfig5 --file kwinrc --group Compositing " +
                        "--key Enabled $value; fi"
                DesktopEnvironmentKind.MATE ->
                    "if command -v gsettings >/dev/null 2>&1; then " +
                        "gsettings set org.mate.Marco.general compositing-manager " +
                        "$value >/dev/null 2>&1 || true; fi"
                DesktopEnvironmentKind.GNOME,
                DesktopEnvironmentKind.LXQT,
                DesktopEnvironmentKind.OTHER,
                -> ""
            }
        return listOf(configuration, "exec \"\$@\"")
            .filter(String::isNotBlank)
            .joinToString("; ")
    }
}
