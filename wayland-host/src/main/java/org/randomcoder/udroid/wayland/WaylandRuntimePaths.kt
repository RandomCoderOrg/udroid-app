package org.randomcoder.udroid.wayland

import android.content.Context
import android.os.Build
import java.io.File

object WaylandRuntimePaths {
    const val SOCKET_NAME = "wayland-0"
    const val CLIPBOARD_DIRECTORY = "clipboard"
    const val GUEST_RUNTIME_DIRECTORY = "/tmp/udroid-wayland"
    const val GUEST_CLIPBOARD_DIRECTORY = "/tmp/udroid-wayland/clipboard"

    /** Optional host-application override for the runtime/socket directory. */
    @Volatile
    var runtimeDirectoryResolver: ((Context) -> File)? = null

    /** Optional host-application override for locating guest XKB data. */
    @Volatile
    var xkbRootResolver: ((Context, File?) -> File)? = null

    fun runtimeDirectory(context: Context): File =
        runtimeDirectoryResolver?.invoke(context)
            ?: File(context.filesDir, "runtime/wayland")

    fun clipboardDirectory(context: Context): File =
        File(runtimeDirectory(context), CLIPBOARD_DIRECTORY)

    fun displaySocket(context: Context): File =
        File(runtimeDirectory(context), SOCKET_NAME)

    fun xkbRoot(
        context: Context,
        rootfs: File?,
    ): File {
        xkbRootResolver?.let { return it(context, rootfs) }
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in SUPPORTED_ABIS }
        if (abi != null) {
            val candidates =
                listOf(
                    File(context.filesDir, "runtime-packs/installed/$abi/runtime/$abi/xkb"),
                    File(context.filesDir, "runtime/$abi/xkb"),
                )
            candidates.firstOrNull(File::isDirectory)?.let { return it }
        }
        return File(requireNotNull(rootfs) { "No XKB data is available" }, "usr/share/X11/xkb")
    }

    private val SUPPORTED_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
}
