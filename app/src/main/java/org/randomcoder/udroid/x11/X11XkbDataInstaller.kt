package org.randomcoder.udroid.x11

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Supplies the XKB configuration tree for the embedded X11 server.
 *
 * The server needs XKB rules, symbols, keycodes, types, and compatibility data
 * to translate input, but not every installed rootfs ships
 * `/usr/share/X11/xkb`. A pinned xkeyboard-config tree is bundled in the APK
 * and used whenever the rootfs copy is missing or incomplete.
 */
object X11XkbDataInstaller {
    private const val TAG = "UdroidXkbData"
    private const val BUNDLED_VERSION = "2.42"
    private const val ASSET_PATH = "runtime/xkb/xkb-data.zip"
    private const val COMPLETE_MARKER = ".complete"
    private val allowedRoots =
        setOf("rules", "symbols", "keycodes", "types", "compat", "geometry", "COPYING")
    private val requiredEntries =
        listOf(
            "rules/evdev",
            "symbols/us",
            "keycodes/evdev",
            "types/complete",
            "compat/complete",
        )

    /**
     * Prefers the rootfs XKB tree so distro layouts keep working, and falls
     * back to the bundled tree when the rootfs does not provide one.
     */
    fun resolve(
        context: Context,
        rootfsXkb: File,
    ): File =
        if (isUsable(rootfsXkb)) {
            rootfsXkb
        } else {
            Log.w(
                TAG,
                "Rootfs XKB data is missing or incomplete at ${rootfsXkb.absolutePath}; " +
                    "using bundled xkeyboard-config $BUNDLED_VERSION",
            )
            installBundled(context)
        }

    fun isUsable(directory: File): Boolean = requiredEntries.all { File(directory, it).isFile }

    fun installBundled(context: Context): File {
        val runtimeParent = File(context.filesDir, "runtime").apply { mkdirs() }
        val destination = File(runtimeParent, "x11-xkb/$BUNDLED_VERSION")
        if (isComplete(destination)) return destination
        synchronized(this) {
            if (isComplete(destination)) return destination
            val staging =
                File(runtimeParent, ".x11-xkb-${UUID.randomUUID()}.staging").apply {
                    check(mkdirs()) { "Could not prepare XKB data staging" }
                }
            try {
                extract(context, staging)
                check(isUsable(staging)) { "Packaged XKB data is incomplete" }
                File(staging, COMPLETE_MARKER).writeText(BUNDLED_VERSION)
                val parent = checkNotNull(destination.parentFile)
                check(parent.mkdirs() || parent.isDirectory) {
                    "Could not prepare the XKB data directory"
                }
                if (destination.exists()) {
                    check(destination.deleteRecursively()) {
                        "Could not replace the previous XKB data"
                    }
                }
                check(staging.renameTo(destination)) {
                    "Could not atomically activate the XKB data"
                }
                parent.listFiles()?.forEach { sibling ->
                    if (sibling.name != BUNDLED_VERSION) sibling.deleteRecursively()
                }
                return destination
            } finally {
                if (staging.exists()) staging.deleteRecursively()
            }
        }
    }

    private fun extract(
        context: Context,
        destination: File,
    ) {
        val destinationRoot = destination.canonicalFile.toPath()
        context.assets.open(ASSET_PATH).buffered().use { raw ->
            ZipInputStream(raw).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val name = entry.name.removePrefix("./").removeSuffix("/")
                    if (name.isBlank()) continue
                    check(name.substringBefore('/') in allowedRoots) {
                        "Unexpected XKB data entry: $name"
                    }
                    val output = File(destination, name)
                    check(output.canonicalFile.toPath().startsWith(destinationRoot)) {
                        "Unsafe XKB data entry: $name"
                    }
                    if (entry.isDirectory) {
                        check(output.mkdirs() || output.isDirectory) {
                            "Could not create the XKB data directory for $name"
                        }
                    } else {
                        val parent = checkNotNull(output.parentFile)
                        check(parent.mkdirs() || parent.isDirectory) {
                            "Could not create the parent directory for $name"
                        }
                        FileOutputStream(output).use { stream ->
                            input.copyTo(stream)
                        }
                        check(output.setReadable(true, true)) { "Could not make $name readable" }
                    }
                    input.closeEntry()
                }
            }
        }
    }

    private fun isComplete(directory: File): Boolean =
        File(directory, COMPLETE_MARKER).takeIf(File::isFile)?.readText()?.trim() == BUNDLED_VERSION &&
            isUsable(directory)
}
