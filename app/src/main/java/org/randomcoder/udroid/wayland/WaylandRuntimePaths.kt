package org.randomcoder.udroid.wayland

import android.content.Context
import org.randomcoder.udroid.runtime.RuntimePackStore
import java.io.File

object WaylandRuntimePaths {
    const val SOCKET_NAME = "wayland-0"
    const val CLIPBOARD_DIRECTORY = "clipboard"
    const val GUEST_RUNTIME_DIRECTORY = "/tmp/udroid-wayland"
    const val GUEST_CLIPBOARD_DIRECTORY = "/tmp/udroid-wayland/clipboard"

    fun runtimeDirectory(context: Context): File =
        File(context.filesDir, "runtime/wayland")

    fun clipboardDirectory(context: Context): File =
        File(runtimeDirectory(context), CLIPBOARD_DIRECTORY)

    fun displaySocket(context: Context): File =
        File(runtimeDirectory(context), SOCKET_NAME)

    fun xkbRoot(
        context: Context,
        rootfs: File?,
    ): File {
        val abi = runCatching { RuntimePackStore.currentAbi() }.getOrNull()
        if (abi != null) {
            val packaged =
                File(
                    RuntimePackStore.installedDirectory(context, abi),
                    "runtime/$abi/xkb",
                )
            if (packaged.isDirectory) return packaged
        }
        return File(requireNotNull(rootfs) { "No XKB data is available" }, "usr/share/X11/xkb")
    }
}
