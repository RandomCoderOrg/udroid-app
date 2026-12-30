package org.randomcoder.udroid.runtime

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimePackArchiveTest {
    @Test
    fun indexRequiresHttpsAndValidDigest() {
        val valid =
            RuntimePackCodec.decodeIndex(
                """
                {
                  "format": 1,
                  "packs": {
                    "arm64-v8a": {
                      "version": "abc123",
                      "url": "https://example.invalid/runtime.zip",
                      "sha256": "${"a".repeat(64)}",
                      "size": 1234
                    }
                  }
                }
                """.trimIndent(),
            )
        assertEquals("abc123", valid.packs.getValue("arm64-v8a").version)

        for (badUrl in listOf("http://example.invalid/runtime.zip", "file:///tmp/runtime.zip")) {
            val failure =
                runCatching {
                    RuntimePackCodec.decodeIndex(
                        """
                        {"format":1,"packs":{"arm64-v8a":{"version":"v1","url":"$badUrl","sha256":"${"a".repeat(64)}","size":1}}}
                        """.trimIndent(),
                    )
                }
            assertTrue(failure.isFailure)
        }
    }

    @Test
    fun manifestRejectsUnsafeEntryPath() {
        val failure =
            runCatching {
                RuntimePackCodec.decodeManifest(
                    """
                    {"format":1,"abi":"arm64-v8a","version":"v1","entries":[
                      {"path":"runtime/arm64-v8a/../escape","sha256":"${"a".repeat(64)}","size":1,"executable":true}
                    ]}
                    """.trimIndent(),
                )
            }
        assertTrue(failure.isFailure)
    }

    @Test
    fun archiveInstallsVerifiedFilesWithExecutableMode() {
        val root = Files.createTempDirectory("udroid-pack-archive").toFile()
        try {
            val zip = File(root, "pack.zip")
            val payload = byteArrayOf(1, 2, 3, 4)
            val manifest =
                RuntimePackManifest(
                    format = 1,
                    abi = "arm64-v8a",
                    version = "v1",
                    entries =
                        listOf(
                            RuntimePackEntry(
                                path = "runtime/arm64-v8a/proot",
                                sha256 = sha256(payload),
                                size = payload.size.toLong(),
                                executable = true,
                            ),
                        ),
                )
            writeZip(zip, mapOf("runtime/arm64-v8a/proot" to payload), manifest)
            val destination = File(root, "installed")

            RuntimePackArchive.install(destination, manifest, zip)

            val installed = File(destination, "runtime/arm64-v8a/proot")
            assertTrue(installed.isFile)
            assertTrue(installed.canExecute())
            assertTrue(installed.readBytes().contentEquals(payload))
            assertEquals(manifest, RuntimePackArchive.readManifest(zip))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun archiveRejectsTamperedPayload() {
        val root = Files.createTempDirectory("udroid-pack-tamper").toFile()
        try {
            val zip = File(root, "pack.zip")
            val manifest =
                RuntimePackManifest(
                    format = 1,
                    abi = "arm64-v8a",
                    version = "v1",
                    entries =
                        listOf(
                            RuntimePackEntry(
                                path = "runtime/arm64-v8a/proot",
                                sha256 = sha256(byteArrayOf(1, 2, 3)),
                                size = 3,
                                executable = false,
                            ),
                        ),
                )
            writeZip(zip, mapOf("runtime/arm64-v8a/proot" to byteArrayOf(4, 5, 6)), manifest)
            runCatching {
                RuntimePackArchive.install(File(root, "installed"), manifest, zip)
            }
            assertFalse(File(root, "installed").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun writeZip(
        file: File,
        entries: Map<String, ByteArray>,
        manifest: RuntimePackManifest,
    ) {
        FileOutputStream(file).use { output ->
            ZipOutputStream(output).use { zip ->
                entries.forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
                val manifestJson =
                    """
                    {
                      "format": ${manifest.format},
                      "abi": "${manifest.abi}",
                      "version": "${manifest.version}",
                      "entries": [
                        ${manifest.entries.joinToString(",") { entry ->
                        """{"path":"${entry.path}","sha256":"${entry.sha256}","size":${entry.size},"executable":${entry.executable}}"""
                    }}
                      ]
                    }
                    """.trimIndent()
                zip.putNextEntry(ZipEntry("PACK_MANIFEST.json"))
                zip.write(manifestJson.toByteArray())
                zip.closeEntry()
            }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
