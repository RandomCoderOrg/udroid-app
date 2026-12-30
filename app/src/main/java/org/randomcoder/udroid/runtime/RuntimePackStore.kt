package org.randomcoder.udroid.runtime

import android.content.Context
import android.os.Build
import java.io.File
import java.io.InputStream

internal object RuntimePackStore {
    private const val ROOT_DIRECTORY = "runtime-packs"
    private const val INSTALLED_DIRECTORY = "installed"
    private const val MANIFEST_FILE = "PACK_MANIFEST.json"
    private val SUPPORTED_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

    fun currentAbi(): String =
        Build.SUPPORTED_ABIS.firstOrNull { it in SUPPORTED_ABIS }
            ?: error("No runtime pack supports ${Build.SUPPORTED_ABIS.joinToString()}")

    fun baseDirectory(context: Context): File =
        File(context.applicationContext.filesDir, ROOT_DIRECTORY)

    fun installedDirectory(
        context: Context,
        abi: String = currentAbi(),
    ): File = File(baseDirectory(context), "$INSTALLED_DIRECTORY/$abi")

    fun installedManifest(
        context: Context,
        abi: String = currentAbi(),
    ): RuntimePackManifest? {
        val file = File(installedDirectory(context, abi), MANIFEST_FILE)
        if (!file.isFile) return null
        return runCatching { RuntimePackCodec.decodeManifest(file.readText()) }.getOrNull()
    }

    fun isInstalled(
        context: Context,
        pack: RuntimePackIndexEntry,
    ): Boolean {
        val abi = runCatching { currentAbi() }.getOrNull() ?: return false
        val manifest = installedManifest(context, abi) ?: return false
        if (manifest.abi != abi || manifest.version != pack.version) return false
        val root = installedDirectory(context, abi)
        return manifest.entries.all { entry ->
            val file = File(root, entry.path)
            file.isFile && file.length() == entry.size
        }
    }

    fun installedFile(
        context: Context,
        relativePath: String,
    ): File? {
        if (!RuntimePackCodec.isSafeRelativePath(relativePath)) return null
        val abi = runCatching { currentAbi() }.getOrNull() ?: return null
        val root = installedDirectory(context, abi)
        if (!File(root, MANIFEST_FILE).isFile) return null
        val rootPath = root.canonicalFile.toPath()
        val file = File(root, relativePath)
        val canonical = file.canonicalFile
        if (!canonical.toPath().startsWith(rootPath)) return null
        return canonical.takeIf(File::isFile)
    }

    fun open(
        context: Context,
        relativePath: String,
    ): InputStream {
        require(RuntimePackCodec.isSafeRelativePath(relativePath)) {
            "Unsafe runtime path: $relativePath"
        }
        return installedFile(context, relativePath)?.inputStream()
            ?: context.assets.open(relativePath)
    }

    fun hasLegacyRuntimeAssets(context: Context): Boolean {
        val abi = runCatching { currentAbi() }.getOrNull() ?: return false
        return runCatching {
            context.assets.open("runtime/$abi/proot").use { }
        }.isSuccess
    }

    fun install(
        context: Context,
        manifest: RuntimePackManifest,
        zipFile: File,
    ) {
        RuntimePackArchive.install(
            destination = installedDirectory(context, manifest.abi),
            manifest = manifest,
            zipFile = zipFile,
        )
    }
}
