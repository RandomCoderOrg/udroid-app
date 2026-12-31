package org.randomcoder.udroid.runtime

import android.content.Context
import android.system.Os
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID

data class ProotDefaultMount(
    val id: String,
    val hostSource: String,
    val guestTarget: String = hostSource,
    val label: String,
)

val PROOT_DEFAULT_MOUNTS =
    listOf(
        ProotDefaultMount("android.system", "/system", label = "Device system"),
        ProotDefaultMount("android.apex", "/apex", label = "Android runtime"),
        ProotDefaultMount("android.dev", "/dev", label = "Device interfaces"),
        ProotDefaultMount("android.proc", "/proc", label = "Process information"),
        ProotDefaultMount("android.sys", "/sys", label = "Kernel information"),
        ProotDefaultMount(
            "android.linkerconfig",
            "/linkerconfig/ld.config.txt",
            label = "Android linker configuration",
        ),
    )

data class ProotCustomMount(
    val id: String = UUID.randomUUID().toString(),
    val enabled: Boolean = true,
    val hostSource: String,
    val guestTarget: String,
)

data class ProotMountProfile(
    val name: String = "Default profile",
    val sourceSystemId: String? = null,
    val defaultOverrides: Map<String, Boolean> = emptyMap(),
    val customMounts: List<ProotCustomMount> = emptyList(),
) {
    fun isDefaultEnabled(id: String): Boolean = defaultOverrides[id] ?: true

    fun withDefaultEnabled(
        id: String,
        enabled: Boolean,
    ): ProotMountProfile {
        require(PROOT_DEFAULT_MOUNTS.any { it.id == id }) { "Unknown default mount $id" }
        val overrides = defaultOverrides.toMutableMap()
        if (enabled) overrides.remove(id) else overrides[id] = false
        return copy(defaultOverrides = overrides)
    }

    fun independentCopy(): ProotMountProfile =
        copy(customMounts = customMounts.map { it.copy(id = UUID.randomUUID().toString()) })
}

data class ResolvedProotMount(
    val hostSource: String,
    val guestTarget: String,
    val origin: String,
) {
    val argument: String
        get() = if (hostSource == guestTarget) hostSource else "$hostSource:$guestTarget"
}

object ProotMountProfileValidator {
    fun requireValid(profile: ProotMountProfile): ProotMountProfile {
        require(profile.name.isNotBlank() && profile.name == profile.name.trim()) {
            "Profile name must not be blank"
        }
        require(profile.name.length <= MAX_PROFILE_NAME_LENGTH) {
            "Profile name is too long"
        }
        require(profile.sourceSystemId == null || SAFE_SYSTEM_ID.matches(profile.sourceSystemId)) {
            "Profile source system ID is invalid"
        }
        require(profile.customMounts.size <= MAX_CUSTOM_MOUNTS) {
            "A mount profile supports at most $MAX_CUSTOM_MOUNTS custom mappings"
        }
        val knownDefaults = PROOT_DEFAULT_MOUNTS.mapTo(mutableSetOf(), ProotDefaultMount::id)
        require(profile.defaultOverrides.keys.all(knownDefaults::contains)) {
            "The profile contains an unknown default mount"
        }
        require(profile.customMounts.map(ProotCustomMount::id).distinct().size == profile.customMounts.size) {
            "Custom mount IDs must be unique"
        }
        profile.customMounts.forEach { mount ->
            require(SAFE_ID.matches(mount.id)) { "Invalid custom mount ID" }
            requireSafePath(mount.hostSource, "Host source")
            requireSafePath(mount.guestTarget, "Guest target")
        }

        return profile
    }

    private fun requireSafePath(
        path: String,
        label: String,
    ) {
        require(path.isNotBlank() && path == path.trim()) { "$label must not be blank" }
        require(path.startsWith('/')) { "$label must be an absolute path" }
        require(path.length <= MAX_PATH_LENGTH) { "$label is too long" }
        require('\u0000' !in path && '\n' !in path && '\r' !in path) {
            "$label contains unsupported characters"
        }
        require(':' !in path) { "$label cannot contain ':' because PRoot uses it as a delimiter" }
        require(path.split('/').none { it == "." || it == ".." }) {
            "$label must not contain '.' or '..' segments"
        }
    }

    private const val MAX_CUSTOM_MOUNTS = 64
    private const val MAX_PROFILE_NAME_LENGTH = 64
    private const val MAX_PATH_LENGTH = 1024
    private val SAFE_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
    private val SAFE_SYSTEM_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
}

object ProotMountResolver {
    fun resolve(
        context: Context,
        rootfs: File,
        profile: ProotMountProfile,
        sessionMounts: List<ResolvedProotMount> = emptyList(),
    ): List<ResolvedProotMount> {
        val customTargets =
            profile.customMounts.filter(ProotCustomMount::enabled).mapTo(mutableSetOf()) {
                it.guestTarget
            }
        val compatibilityMounts =
            if (profile.isDefaultEnabled("android.proc")) {
                prepareCompatibilityMounts(runtimeDirectory(context, rootfs).resolve("sysdata"))
                    .filterNot { isShadowedByCustomTarget(it.guestTarget, customTargets) }
            } else {
                emptyList()
            }
        val systemCompatibilityMounts =
            if (profile.isDefaultEnabled("android.sys")) {
                prepareSystemCompatibilityMounts(runtimeDirectory(context, rootfs).resolve("sysdata"))
                    .filterNot { isShadowedByCustomTarget(it.guestTarget, customTargets) }
            } else {
                emptyList()
            }
        val sharedMemoryMount =
            prepareSharedMemoryMount(runtimeDirectory(context, rootfs).resolve("shm"))
                .takeIf { !isShadowedByCustomTarget(it.guestTarget, customTargets) }
        return resolve(
            profile = profile,
            sessionMounts =
                sessionMounts +
                    compatibilityMounts +
                    systemCompatibilityMounts +
                    listOfNotNull(sharedMemoryMount),
        )
    }

    fun resolve(
        profile: ProotMountProfile,
        sessionMounts: List<ResolvedProotMount> = emptyList(),
    ): List<ResolvedProotMount> {
        ProotMountProfileValidator.requireValid(profile)
        val resolved =
            buildList {
                PROOT_DEFAULT_MOUNTS
                    .filter { profile.isDefaultEnabled(it.id) }
                    .forEach {
                        add(
                            ResolvedProotMount(
                                hostSource = it.hostSource,
                                guestTarget = it.guestTarget,
                                origin = "default:${it.id}",
                            ),
                        )
                    }
                profile.customMounts.filter(ProotCustomMount::enabled).forEach {
                    add(
                        ResolvedProotMount(
                            hostSource = it.hostSource,
                            guestTarget = it.guestTarget,
                            origin = "custom:${it.id}",
                        ),
                    )
                }
                addAll(sessionMounts)
            }
        return resolved
    }

    internal fun sharedMemoryMount(hostSource: String): ResolvedProotMount =
        ResolvedProotMount(
            hostSource = hostSource,
            guestTarget = "/dev/shm",
            origin = "runtime:shm",
        )

    private fun runtimeDirectory(
        context: Context,
        rootfs: File,
    ): File {
        require(SAFE_SYSTEM_ID.matches(rootfs.name)) { "Unsafe Linux system ID: ${rootfs.name}" }
        return File(context.noBackupFilesDir, "proot/${rootfs.name}")
    }

    fun removeRuntime(
        context: Context,
        systemId: String,
    ) {
        require(SAFE_SYSTEM_ID.matches(systemId)) { "Unsafe Linux system ID: $systemId" }
        val parent = File(context.noBackupFilesDir, "proot").toPath()
        val target = parent.resolve(systemId)
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            RootfsTreeDeleter.delete(parent, systemId)
        } else {
            Files.deleteIfExists(target)
        }
    }

    internal fun isShadowedByCustomTarget(
        guestTarget: String,
        customTargets: Set<String>,
    ): Boolean {
        val target = File(guestTarget).toPath().normalize().toString()
        return customTargets.any { custom ->
            val normalized = File(custom).toPath().normalize().toString()
            normalized == "/" || target == normalized || target.startsWith("$normalized/")
        }
    }

    private fun prepareSharedMemoryMount(directory: File): ResolvedProotMount {
        directory.apply {
            check(mkdirs() || isDirectory) {
                "Could not prepare shared memory storage"
            }
            Os.chmod(absolutePath, 0x3ff) // 01777, matching a normal Linux /dev/shm.
        }
        return sharedMemoryMount(directory.absolutePath)
    }

    @Synchronized
    internal fun prepareCompatibilityMounts(
        directory: File,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1_000L,
        cpuCount: Int = Runtime.getRuntime().availableProcessors(),
        readable: (String) -> Boolean = ::isReadable,
    ): List<ResolvedProotMount> {
        if (!prepareDirectory(directory)) return emptyList()
        val files = compatibilityFiles(nowEpochSeconds, cpuCount.coerceAtLeast(1)).mapNotNull { entry ->
            if (readable(entry.guestTarget)) return@mapNotNull null
            val source = File(directory, entry.name)
            if (!writeCompatibilityFile(directory, source, entry.contents)) return@mapNotNull null
            ResolvedProotMount(
                hostSource = source.absolutePath,
                guestTarget = entry.guestTarget,
                origin = "runtime:compatibility",
            )
        }
        val procNet =
            if (readable("/proc/net/dev")) {
                null
            } else {
                val source = File(directory, "proc_net")
                val dev = File(source, "dev")
                if (
                    prepareDirectory(source) &&
                    writeCompatibilityFile(source, dev, PROC_NET_DEV_HEADER)
                ) {
                    ResolvedProotMount(
                        hostSource = source.absolutePath,
                        guestTarget = "/proc/net",
                        origin = "runtime:compatibility",
                    )
                } else {
                    null
                }
            }
        return files + listOfNotNull(procNet)
    }

    @Synchronized
    internal fun prepareSystemCompatibilityMounts(
        directory: File,
        readable: (String) -> Boolean = ::isDirectoryReadable,
    ): List<ResolvedProotMount> {
        if (!prepareDirectory(directory)) return emptyList()
        return listOf(
            Triple("sys_empty", "/sys/fs/selinux", false),
            Triple("sys_block", "/sys/block", true),
            Triple("power_supply", "/sys/class/power_supply", true),
        ).mapNotNull { (name, guestTarget, checkReadable) ->
            if (checkReadable && readable(guestTarget)) return@mapNotNull null
            val source = File(directory, name)
            if (!prepareDirectory(source)) return@mapNotNull null
            ResolvedProotMount(
                hostSource = source.absolutePath,
                guestTarget = guestTarget,
                origin = "runtime:compatibility",
            )
        }
    }

    private fun prepareDirectory(directory: File): Boolean =
        !Files.isSymbolicLink(directory.toPath()) && (directory.mkdirs() || directory.isDirectory)

    private fun moveReplacing(
        source: File,
        target: File,
    ) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun isReadable(path: String): Boolean =
        runCatching { File(path).inputStream().use { it.read() } }.isSuccess

    private fun isDirectoryReadable(path: String): Boolean = File(path).list() != null

    fun defaults(
        x11SocketDirectory: String? = null,
        audioAuthDirectory: String? = null,
        waylandRuntimeDirectory: String? = null,
    ): List<ResolvedProotMount> =
        resolve(
            profile = ProotMountProfile(),
            sessionMounts =
                sessionMounts(x11SocketDirectory, audioAuthDirectory, waylandRuntimeDirectory),
        )

    fun sessionMounts(
        x11SocketDirectory: String?,
        audioAuthDirectory: String?,
        waylandRuntimeDirectory: String? = null,
    ): List<ResolvedProotMount> =
        buildList {
            if (x11SocketDirectory != null) {
                val socketDirectory = File(x11SocketDirectory)
                require(socketDirectory.name == ".X11-unix") {
                    "X11 socket directory must end with .X11-unix"
                }
                val runtimeDirectory =
                    requireNotNull(socketDirectory.parentFile) {
                        "X11 socket directory must have a runtime parent"
                    }
                add(
                    ResolvedProotMount(
                        hostSource = x11SocketDirectory,
                        guestTarget = "/tmp/.X11-unix",
                        origin = "runtime:x11",
                    ),
                )
                add(
                    ResolvedProotMount(
                        hostSource = File(runtimeDirectory, ".X0-lock").path,
                        guestTarget = "/tmp/.X0-lock",
                        origin = "runtime:x11-lock",
                    ),
                )
            }
            if (audioAuthDirectory != null) {
                add(
                    ResolvedProotMount(
                        hostSource = audioAuthDirectory,
                        guestTarget = "/tmp/.udroid-pulse",
                        origin = "runtime:audio",
                    ),
                )
            }
            if (waylandRuntimeDirectory != null) {
                add(
                    ResolvedProotMount(
                        hostSource = waylandRuntimeDirectory,
                        guestTarget = "/tmp/udroid-wayland",
                        origin = "runtime:wayland",
                    ),
                )
            }
        }

    private data class CompatibilityFile(
        val name: String,
        val guestTarget: String,
        val contents: String,
    )

    private fun compatibilityFiles(
        nowEpochSeconds: Long,
        cpuCount: Int,
    ) =
        listOf(
            CompatibilityFile("loadavg", "/proc/loadavg", "0.00 0.00 0.00 1/1 1\n"),
            CompatibilityFile(
                "stat",
                "/proc/stat",
                buildString {
                    append("cpu  $cpuCount 0 $cpuCount $cpuCount 0 0 0 0 0 0\n")
                    repeat(cpuCount) { index ->
                        append("cpu$index 1 0 1 1 0 0 0 0 0 0\n")
                    }
                    append("btime $nowEpochSeconds\n")
                },
            ),
            CompatibilityFile("uptime", "/proc/uptime", "0.00 0.00\n"),
            CompatibilityFile(
                "version",
                "/proc/version",
                "Linux version 5.4.0-udroid-faked (udroid@android)\n",
            ),
            CompatibilityFile(
                "vmstat",
                "/proc/vmstat",
                "nr_free_pages 0\npswpin 0\npswpout 0\n",
            ),
            CompatibilityFile("filesystems", "/proc/filesystems", ""),
            CompatibilityFile("cap_last_cap", "/proc/sys/kernel/cap_last_cap", "40\n"),
            CompatibilityFile(
                "inotify_max_user_watches",
                "/proc/sys/fs/inotify/max_user_watches",
                "4096\n",
            ),
            CompatibilityFile("overflowuid", "/proc/sys/kernel/overflowuid", "65534\n"),
            CompatibilityFile("overflowgid", "/proc/sys/kernel/overflowgid", "65534\n"),
            CompatibilityFile("pci_devices", "/proc/bus/pci/devices", ""),
        )

    private fun writeCompatibilityFile(
        directory: File,
        target: File,
        contents: String,
    ): Boolean {
        val staging = runCatching {
            Files.createTempFile(directory.toPath(), ".compat-", ".tmp").toFile()
        }.getOrNull() ?: return false
        return try {
            FileOutputStream(staging).use { output ->
                output.write(contents.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            moveReplacing(staging, target)
            Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            false
        } finally {
            staging.delete()
        }
    }

    private val SAFE_SYSTEM_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
    private const val PROC_NET_DEV_HEADER =
        "Inter-|   Receive                                                |  Transmit\n" +
            " face |bytes    packets errs drop fifo frame compressed multicast|" +
            "bytes    packets errs drop fifo colls carrier compressed\n"
}

class ProotMountProfileStore(context: Context) {
    private val systemsDirectory = File(context.applicationContext.filesDir, "linux-systems")

    @Synchronized
    fun systemIds(): List<String> =
        systemsDirectory
            .listFiles()
            .orEmpty()
            .asSequence()
            .filter(File::isDirectory)
            .filter { File(it, PROFILE_FILE_NAME).isFile }
            .map(File::getName)
            .filter(SAFE_SYSTEM_ID::matches)
            .sorted()
            .toList()

    @Synchronized
    fun load(systemId: String): ProotMountProfile {
        val file = profileFile(systemId)
        if (!file.isFile) return ProotMountProfile()
        return ProotMountProfileCodec.decode(file.readText())
    }

    @Synchronized
    fun save(
        systemId: String,
        profile: ProotMountProfile,
    ): ProotMountProfile {
        requireSafeSystemId(systemId)
        val validated = ProotMountProfileValidator.requireValid(profile)
        val target = profileFile(systemId)
        check(target.parentFile?.mkdirs() == true || target.parentFile?.isDirectory == true) {
            "Could not create mount profile storage for $systemId"
        }
        val temporary = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(temporary).use { output ->
            output.write(ProotMountProfileCodec.encode(validated).toByteArray())
            output.fd.sync()
        }
        try {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        return validated
    }

    @Synchronized
    fun restoreDefaults(systemId: String): ProotMountProfile = save(systemId, ProotMountProfile())

    @Synchronized
    fun copy(
        sourceSystemId: String,
        destinationSystemId: String,
    ): ProotMountProfile {
        val source = load(sourceSystemId)
        return save(
            destinationSystemId,
            source
                .copy(sourceSystemId = source.sourceSystemId ?: sourceSystemId)
                .independentCopy(),
        )
    }

    @Synchronized
    fun remove(systemId: String) {
        val file = profileFile(systemId)
        if (file.exists()) check(file.delete()) { "Could not delete mount profile for $systemId" }
        file.parentFile?.takeIf { it.listFiles().isNullOrEmpty() }?.delete()
    }

    private fun profileFile(systemId: String): File {
        requireSafeSystemId(systemId)
        return File(File(systemsDirectory, systemId), PROFILE_FILE_NAME)
    }

    private fun requireSafeSystemId(systemId: String) {
        require(SAFE_SYSTEM_ID.matches(systemId)) { "Unsafe Linux system ID: $systemId" }
    }

    private companion object {
        const val PROFILE_FILE_NAME = "mounts.json"
        val SAFE_SYSTEM_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
    }
}

internal object ProotMountProfileCodec {
    fun encode(profile: ProotMountProfile): String =
        buildJsonObject {
            put("format", FORMAT)
            put("defaults_revision", DEFAULTS_REVISION)
            put("name", profile.name)
            profile.sourceSystemId?.let { put("source_system_id", it) }
            put(
                "default_overrides",
                JsonObject(profile.defaultOverrides.mapValues { JsonPrimitive(it.value) }),
            )
            put(
                "custom_mounts",
                JsonArray(
                    profile.customMounts.map { mount ->
                        buildJsonObject {
                            put("id", mount.id)
                            put("enabled", mount.enabled)
                            put("host_source", mount.hostSource)
                            put("guest_target", mount.guestTarget)
                        }
                    },
                ),
            )
        }.toString()

    fun decode(encoded: String): ProotMountProfile {
        require(encoded.length <= MAX_ENCODED_LENGTH) { "Mount profile is too large" }
        val value = Json.parseToJsonElement(encoded).jsonObject
        require(value.requiredString("format") == FORMAT) { "Unsupported mount profile format" }
        val name = value["name"]?.jsonPrimitive?.content ?: "Default profile"
        val sourceSystemId = value["source_system_id"]?.jsonPrimitive?.content
        val overrides =
            value["default_overrides"]
                ?.jsonObject
                ?.mapValues { (_, enabled) -> enabled.jsonPrimitive.boolean }
                .orEmpty()
        val customMounts =
            value["custom_mounts"]
                ?.jsonArray
                ?.map { element ->
                    val mount = element.jsonObject
                    ProotCustomMount(
                        id = mount.requiredString("id"),
                        enabled = mount.getValue("enabled").jsonPrimitive.boolean,
                        hostSource = mount.requiredString("host_source"),
                        guestTarget = mount.requiredString("guest_target"),
                    )
                }.orEmpty()
        return ProotMountProfileValidator.requireValid(
            ProotMountProfile(
                name = name,
                sourceSystemId = sourceSystemId,
                defaultOverrides = overrides,
                customMounts = customMounts,
            ),
        )
    }

    private fun JsonObject.requiredString(key: String): String =
        getValue(key).jsonPrimitive.content

    private const val FORMAT = "1"
    private const val DEFAULTS_REVISION = 1
    private const val MAX_ENCODED_LENGTH = 128 * 1024
}
