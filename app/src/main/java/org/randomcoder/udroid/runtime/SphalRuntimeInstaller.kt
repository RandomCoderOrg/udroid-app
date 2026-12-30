package org.randomcoder.udroid.runtime

import android.content.Context
import org.randomcoder.udroid.gfxstream.VerifiedRuntimeAssetBundle
import org.randomcoder.udroid.gfxstream.VerifiedRuntimeAssetInstaller
import java.io.File
import java.util.Properties

internal object SphalRuntimeInstaller {
    const val GUEST_DIRECTORY = "/opt/proot-sphal"
    private const val ASSET_DIRECTORY = "runtime/arm64-v8a/proot-sphal"
    private const val VERSION = "3e23b8cf8c97acb70cae2e5887f0a4995e628e12"
    private val safeEntry = Regex("[A-Za-z0-9._/-]+")

    fun isPackaged(context: Context): Boolean =
        runCatching { RuntimePackStore.open(context, "$ASSET_DIRECTORY/MANIFEST.properties").close() }.isSuccess

    fun install(context: Context): File {
        val manifest =
            Properties().apply {
                RuntimePackStore.open(context, "$ASSET_DIRECTORY/MANIFEST.properties").use(::load)
            }
        val entries = parseEntries(manifest.getProperty("entries"))
        return VerifiedRuntimeAssetInstaller.install(
            context,
            VerifiedRuntimeAssetBundle(
                name = "Mali SPHAL runtime",
                assetDirectory = "proot-sphal",
                destinationPrefix = "proot-sphal",
                version = VERSION,
                entries = entries,
                executables = entries.filter { it.startsWith("bin/") || it.startsWith("libexec/") }.toSet(),
                metadataKeys = setOf("mali_termux_wsi_commit"),
            ),
        )
    }

    internal fun parseEntries(value: String?): List<String> {
        val entries = value?.split(',').orEmpty()
        check(entries.isNotEmpty() && entries.size == entries.distinct().size) {
            "Invalid proot-sphal asset list"
        }
        check(entries.all { entry ->
            safeEntry.matches(entry) &&
                !entry.startsWith('/') &&
                entry.split('/').none { it == ".." || it == "." || it.isEmpty() } &&
                entry != "MANIFEST.properties"
        }) { "Unsafe proot-sphal asset list" }
        return entries
    }
}
