package org.randomcoder.udroid.runtime

import android.content.Context
import android.os.Build
import org.randomcoder.udroid.BuildConfig
import java.io.File

internal enum class RootfsExecutionBackend { PROOT, CHROOT_NG }

internal data class RootfsLaunchOptions(
    val backend: RootfsExecutionBackend = RootfsExecutionBackend.PROOT,
    val prootLink2Symlink: Boolean = true,
    val prootKillOnExit: Boolean = true,
    val prootRootId: Boolean = true,
    val chrootFakeId: Boolean = true,
    val chrootLink2Symlink: Boolean = true,
    val chrootRewrite: Boolean = false,
    val prootArguments: String = "",
    val chrootArguments: String = "",
) {
    fun arguments(backend: RootfsExecutionBackend): List<String> {
        val source = if (backend == RootfsExecutionBackend.PROOT) prootArguments else chrootArguments
        require(source.length <= 8192) { "Launch options are too long" }
        val arguments = source.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        require(arguments.size <= 128 && arguments.none { argument -> argument.any(Char::isISOControl) }) {
            "Launch options contain too many or invalid arguments"
        }
        return arguments
    }

    fun validated(): RootfsLaunchOptions {
        arguments(RootfsExecutionBackend.PROOT)
        arguments(RootfsExecutionBackend.CHROOT_NG)
        return this
    }
}

internal class RootfsLaunchOptionsStore(context: Context) {
    private val preferences =
        context.applicationContext.getSharedPreferences("rootfs-execution-backend", Context.MODE_PRIVATE)

    fun load(systemId: String): RootfsLaunchOptions {
        requireSafeSystemId(systemId)
        return RootfsLaunchOptions(
            backend = if (supportsChrootNg() && preferences.getBoolean(
                    key(systemId, "chroot-ng"), preferences.getBoolean("chroot-ng", false))) {
                RootfsExecutionBackend.CHROOT_NG
            } else RootfsExecutionBackend.PROOT,
            prootLink2Symlink = preferences.getBoolean(key(systemId, "proot-link2symlink"), true),
            prootKillOnExit = preferences.getBoolean(key(systemId, "proot-kill-on-exit"), true),
            prootRootId = preferences.getBoolean(key(systemId, "proot-root-id"), true),
            chrootFakeId = preferences.getBoolean(key(systemId, "chroot-fake-id"), true),
            chrootLink2Symlink = preferences.getBoolean(key(systemId, "chroot-link2symlink"), true),
            chrootRewrite = preferences.getBoolean(key(systemId, "chroot-rewrite"), false),
            prootArguments = preferences.getString(key(systemId, "proot-arguments"), "").orEmpty(),
            chrootArguments = preferences.getString(key(systemId, "chroot-arguments"), "").orEmpty(),
        )
    }

    fun save(systemId: String, options: RootfsLaunchOptions): RootfsLaunchOptions {
        requireSafeSystemId(systemId)
        options.validated()
        check(options.backend != RootfsExecutionBackend.CHROOT_NG || supportsChrootNg()) {
            "fake-chroot-ng is available only in arm64 uDroid Dev builds"
        }
        check(preferences.edit()
            .putBoolean(key(systemId, "chroot-ng"), options.backend == RootfsExecutionBackend.CHROOT_NG)
            .putBoolean(key(systemId, "proot-link2symlink"), options.prootLink2Symlink)
            .putBoolean(key(systemId, "proot-kill-on-exit"), options.prootKillOnExit)
            .putBoolean(key(systemId, "proot-root-id"), options.prootRootId)
            .putBoolean(key(systemId, "chroot-fake-id"), options.chrootFakeId)
            .putBoolean(key(systemId, "chroot-link2symlink"), options.chrootLink2Symlink)
            .putBoolean(key(systemId, "chroot-rewrite"), options.chrootRewrite)
            .putString(key(systemId, "proot-arguments"), options.prootArguments)
            .putString(key(systemId, "chroot-arguments"), options.chrootArguments)
            .commit()) {
            "Could not save launch options for $systemId"
        }
        return options
    }

    fun remove(systemId: String) {
        requireSafeSystemId(systemId)
        val prefix = "$systemId:"
        val editor = preferences.edit()
        preferences.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        // A legacy global selection must not reactivate for a deleted and reinstalled system.
        if (preferences.getBoolean("chroot-ng", false)) editor.putBoolean(key(systemId, "chroot-ng"), false)
        check(editor.commit()) { "Could not remove launch options for $systemId" }
    }

    private fun key(systemId: String, option: String) = "$systemId:$option"

    private fun requireSafeSystemId(systemId: String) {
        require(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}").matches(systemId)) {
            "Invalid Linux system ID"
        }
    }

    private fun supportsChrootNg() =
        BuildConfig.APPLICATION_ID.endsWith(".dev") && "arm64-v8a" in Build.SUPPORTED_ABIS
}

internal object ChrootNgRuntimeInstaller {
    fun install(context: Context): File {
        check(BuildConfig.APPLICATION_ID.endsWith(".dev")) { "fake-chroot-ng is available only in uDroid Dev" }
        return File(context.applicationInfo.nativeLibraryDir, "libchroot-ng.so").also {
            check(it.isFile && it.canExecute()) { "Packaged fake-chroot-ng executable is unavailable" }
        }
    }
}

internal object RootfsExecutionCommand {
    fun build(
        backend: RootfsExecutionBackend,
        prootPath: String,
        chrootNgPath: String?,
        rootfsPath: String,
        guestWorkingDirectory: String,
        mounts: List<ResolvedProotMount>,
        launchProfile: ProotLaunchProfile?,
        compatibility: ProotCompatibilityConfiguration,
        additionalProotArguments: List<String>,
        guestEnvironment: List<String>,
        guestCommand: List<String>,
        launchOptions: RootfsLaunchOptions = RootfsLaunchOptions(),
    ): List<String> =
        buildList {
            when (backend) {
                RootfsExecutionBackend.PROOT -> {
                    add(prootPath)
                    if (launchOptions.prootLink2Symlink) add("--link2symlink")
                    if (launchOptions.prootKillOnExit) add("--kill-on-exit")
                    if (launchOptions.prootRootId) add("--root-id")
                    addProotCompatibilityOptions(compatibility)
                    add("--rootfs=$rootfsPath")
                    addProotBindMounts(mounts)
                    launchProfile?.addBindings(this)
                    add("--cwd=$guestWorkingDirectory")
                    addAll(additionalProotArguments)
                    addAll(launchOptions.arguments(RootfsExecutionBackend.PROOT))
                }
                RootfsExecutionBackend.CHROOT_NG -> {
                    require(!chrootNgPath.isNullOrBlank()) { "fake-chroot-ng is not installed" }
                    add(chrootNgPath)
                    if (launchOptions.chrootFakeId) add("-u")
                    if (launchOptions.chrootLink2Symlink) add("-l")
                    if (launchOptions.chrootRewrite) add("-R")
                    add("-w")
                    add(guestWorkingDirectory)
                    (mounts + launchProfile?.bindings().orEmpty()).forEach { mount ->
                        add("-b")
                        add("${mount.hostSource}:${mount.guestTarget}")
                    }
                    addAll(launchOptions.arguments(RootfsExecutionBackend.CHROOT_NG))
                    add(rootfsPath)
                }
            }
            // /usr/bin/env is an ELF entry point; fake-chroot-ng cannot enter a shell script directly.
            add("/usr/bin/env")
            add("-i")
            addAll(guestEnvironment)
            addAll(launchProfile?.wrapGuestCommand(guestCommand) ?: guestCommand)
        }
}
