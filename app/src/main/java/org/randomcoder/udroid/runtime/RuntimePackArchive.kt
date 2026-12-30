package org.randomcoder.udroid.runtime

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

internal object RuntimePackArchive {
    private const val MANIFEST_ENTRY = "PACK_MANIFEST.json"
    private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
    private const val MAX_ENTRY_BYTES = 512L * 1024L * 1024L

    fun readManifest(zipFile: File): RuntimePackManifest {
        ZipFile(zipFile).use { zip ->
            val entry = zip.getEntry(MANIFEST_ENTRY) ?: error("Runtime pack has no manifest")
            check(!entry.isDirectory) { "Runtime pack manifest is a directory" }
            val raw =
                zip.getInputStream(entry).use { input ->
                    readBoundedText(input, MAX_MANIFEST_BYTES)
                }
            return RuntimePackCodec.decodeManifest(raw)
        }
    }

    fun install(
        destination: File,
        manifest: RuntimePackManifest,
        zipFile: File,
    ) {
        val parent = checkNotNull(destination.parentFile) { "Runtime pack destination has no parent" }
        check(parent.mkdirs() || parent.isDirectory) {
            "Could not create runtime pack storage"
        }
        val expectedPaths = manifest.entries.mapTo(mutableSetOf(), RuntimePackEntry::path)
        check(expectedPaths.size == manifest.entries.size) {
            "Runtime pack manifest contains duplicate entries"
        }
        val staging =
            File(parent, ".${destination.name}-${UUID.randomUUID()}.staging")
        check(staging.mkdirs()) { "Could not create runtime pack staging directory" }
        try {
            ZipFile(zipFile).use { zip ->
                val zipPaths = linkedSetOf<String>()
                val zipEntries = zip.entries()
                while (zipEntries.hasMoreElements()) {
                    val entry = zipEntries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    check(RuntimePackCodec.isSafeRelativePath(name)) {
                        "Unsafe runtime pack entry: $name"
                    }
                    check(zipPaths.add(name)) { "Duplicate runtime pack entry: $name" }
                    if (name == MANIFEST_ENTRY) continue
                    check(name in expectedPaths) { "Unexpected runtime pack entry: $name" }
                }
                check(MANIFEST_ENTRY in zipPaths) { "Runtime pack has no manifest entry" }
                val missing = expectedPaths - zipPaths
                check(missing.isEmpty()) {
                    "Runtime pack is missing ${missing.sorted().joinToString()}"
                }
                val manifestEntry = checkNotNull(zip.getEntry(MANIFEST_ENTRY))
                val rawManifest =
                    zip.getInputStream(manifestEntry).use { input ->
                        readBoundedText(input, MAX_MANIFEST_BYTES)
                    }
                check(RuntimePackCodec.decodeManifest(rawManifest) == manifest) {
                    "Runtime pack manifest changed before extraction"
                }
                manifest.entries.forEach { expected ->
                    val entry = checkNotNull(zip.getEntry(expected.path))
                    val output = safeOutput(staging, expected.path)
                    val outputParent = checkNotNull(output.parentFile)
                    check(outputParent.mkdirs() || outputParent.isDirectory) {
                        "Could not create runtime pack directory for ${expected.path}"
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(output).use { stream ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                check(total <= MAX_ENTRY_BYTES) {
                                    "Runtime pack entry is too large: ${expected.path}"
                                }
                                digest.update(buffer, 0, count)
                                stream.write(buffer, 0, count)
                            }
                            stream.fd.sync()
                        }
                    }
                    check(total == expected.size) {
                        "Runtime pack entry size mismatch: ${expected.path}"
                    }
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    check(actual == expected.sha256) {
                        "Runtime pack entry digest mismatch: ${expected.path}"
                    }
                    check(output.setReadable(true, true)) {
                        "Could not make ${expected.path} readable"
                    }
                    check(output.setWritable(true, true)) {
                        "Could not make ${expected.path} writable"
                    }
                    check(output.setExecutable(expected.executable, true)) {
                        "Could not set executable mode for ${expected.path}"
                    }
                }
                val manifestFile = File(staging, MANIFEST_ENTRY)
                FileOutputStream(manifestFile).use { output ->
                    output.write(rawManifest.toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                check(manifestFile.setReadable(true, true) && manifestFile.setWritable(true, true)) {
                    "Could not secure runtime pack manifest"
                }
            }
            val previous =
                File(parent, ".${destination.name}-${UUID.randomUUID()}.previous")
            if (destination.exists()) {
                check(destination.renameTo(previous)) {
                    "Could not move the previous runtime pack aside"
                }
            }
            try {
                check(staging.renameTo(destination)) {
                    "Could not activate the extracted runtime pack"
                }
            } catch (error: Throwable) {
                if (previous.exists()) runCatching { previous.renameTo(destination) }
                throw error
            }
            if (previous.exists()) previous.deleteRecursively()
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    private fun safeOutput(
        root: File,
        relativePath: String,
    ): File {
        val output = File(root, relativePath)
        val rootPath = root.canonicalFile.toPath()
        val outputPath = output.canonicalFile.toPath()
        check(outputPath.startsWith(rootPath)) {
            "Runtime pack entry escaped its root: $relativePath"
        }
        return output
    }

    private fun readBoundedText(
        input: InputStream,
        limit: Int,
    ): String {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(output.size() + count <= limit) { "Runtime pack manifest exceeded limit" }
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }
}
