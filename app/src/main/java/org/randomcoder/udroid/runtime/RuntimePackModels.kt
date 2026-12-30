package org.randomcoder.udroid.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI

internal data class RuntimePackEntry(
    val path: String,
    val sha256: String,
    val size: Long,
    val executable: Boolean,
)

internal data class RuntimePackManifest(
    val format: Int,
    val abi: String,
    val version: String,
    val entries: List<RuntimePackEntry>,
)

internal data class RuntimePackIndexEntry(
    val version: String,
    val url: String,
    val sha256: String,
    val size: Long,
)

internal data class RuntimePackIndex(
    val format: Int,
    val packs: Map<String, RuntimePackIndexEntry>,
)

internal object RuntimePackCodec {
    private const val MAX_INDEX_BYTES = 256 * 1024
    private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
    private const val MAX_ENTRIES = 10_000
    private const val MAX_PATH_LENGTH = 512
    private const val MAX_URL_LENGTH = 2048
    private const val MAX_PACK_SIZE = 2L * 1024L * 1024L * 1024L
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val SAFE_TOKEN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val SAFE_PATH = Regex("[A-Za-z0-9._+@/-]+")

    fun decodeIndex(raw: String): RuntimePackIndex {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_INDEX_BYTES) {
            "Runtime pack index is too large"
        }
        val root = Json.parseToJsonElement(raw).jsonObject
        require(root.string("format").toIntOrNull() == 1) {
            "Unsupported runtime pack index format"
        }
        val packsJson = root["packs"]?.jsonObject ?: error("Runtime pack index has no packs")
        val packs =
            buildMap {
                packsJson.forEach { (abi, value) ->
                    require(SAFE_TOKEN.matches(abi)) { "Invalid runtime pack ABI: $abi" }
                    val entry = value.jsonObject
                    val version = entry.requiredString("version")
                    require(SAFE_TOKEN.matches(version)) { "Invalid runtime pack version" }
                    val url = entry.requiredString("url")
                    require(url.length <= MAX_URL_LENGTH) { "Runtime pack URL is too long" }
                    requireHttpsUrl(url)
                    val sha256 = entry.requiredString("sha256").lowercase()
                    require(SHA256.matches(sha256)) { "Invalid runtime pack digest" }
                    val size = entry.requiredLong("size")
                    require(size in 1..MAX_PACK_SIZE) { "Invalid runtime pack size" }
                    put(
                        abi,
                        RuntimePackIndexEntry(
                            version = version,
                            url = url,
                            sha256 = sha256,
                            size = size,
                        ),
                    )
                }
            }
        return RuntimePackIndex(format = 1, packs = packs)
    }

    fun decodeManifest(raw: String): RuntimePackManifest {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_MANIFEST_BYTES) {
            "Runtime pack manifest is too large"
        }
        val root = Json.parseToJsonElement(raw).jsonObject
        require(root.string("format").toIntOrNull() == 1) {
            "Unsupported runtime pack manifest format"
        }
        val abi = root.requiredString("abi")
        require(SAFE_TOKEN.matches(abi)) { "Invalid runtime pack manifest ABI" }
        val version = root.requiredString("version")
        require(SAFE_TOKEN.matches(version)) { "Invalid runtime pack manifest version" }
        val entriesJson = root["entries"]?.jsonArray ?: error("Runtime pack manifest has no entries")
        require(entriesJson.size <= MAX_ENTRIES) { "Runtime pack has too many entries" }
        val entries =
            entriesJson.map { element ->
                val entry = element.jsonObject
                val path = entry.requiredString("path")
                require(isSafeRelativePath(path)) { "Unsafe runtime pack entry: $path" }
                val sha256 = entry.requiredString("sha256").lowercase()
                require(SHA256.matches(sha256)) { "Invalid runtime pack entry digest: $path" }
                val size = entry.requiredLong("size")
                require(size in 0..MAX_PACK_SIZE) { "Invalid runtime pack entry size: $path" }
                val executable =
                    entry["executable"]?.jsonPrimitive?.booleanOrNull
                        ?: error("Missing runtime pack executable flag: $path")
                RuntimePackEntry(path = path, sha256 = sha256, size = size, executable = executable)
            }
        require(entries.isNotEmpty()) { "Runtime pack manifest is empty" }
        require(entries.map(RuntimePackEntry::path).distinct().size == entries.size) {
            "Runtime pack manifest contains duplicate entries"
        }
        return RuntimePackManifest(format = 1, abi = abi, version = version, entries = entries)
    }

    fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank() || path.length > MAX_PATH_LENGTH) return false
        if (!SAFE_PATH.matches(path)) return false
        if (path.startsWith('/') || path.endsWith('/')) return false
        if (path.any { it.code < 0x20 || it.code == 0x7f }) return false
        return path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun requireHttpsUrl(value: String) {
        val uri = runCatching { URI(value) }.getOrNull() ?: error("Invalid runtime pack URL")
        require(uri.scheme.equals("https", ignoreCase = true)) { "Runtime pack URL must use HTTPS" }
        require(!uri.host.isNullOrBlank()) { "Runtime pack URL has no host" }
        require(uri.userInfo == null) { "Runtime pack URL must not contain credentials" }
    }

    private fun kotlinx.serialization.json.JsonObject.string(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun kotlinx.serialization.json.JsonObject.requiredString(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: error("Missing runtime pack field: $key")

    private fun kotlinx.serialization.json.JsonObject.requiredLong(key: String): Long =
        this[key]?.jsonPrimitive?.longOrNull ?: error("Missing runtime pack field: $key")
}
