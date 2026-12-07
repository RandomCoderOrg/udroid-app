package org.randomcoder.udroid.runtime

import java.io.File

internal data class SphalProotLaunchProfile(
    val runtimeDirectory: File,
    val maliLibrary: String,
    val vulkanLibrary: String?,
    val extraVendorDirectories: List<String>,
) : ProotLaunchProfile {
    init {
        require(runtimeDirectory.isDirectory) { "The Mali SPHAL runtime is unavailable" }
        require(maliLibrary.startsWith("/vendor/") || maliLibrary.startsWith("/odm/")) {
            "The Mali library must be on a vendor partition"
        }
    }

    override fun bindings(): List<ResolvedProotMount> =
        listOf(
            ResolvedProotMount(runtimeDirectory.absolutePath, SphalRuntimeInstaller.GUEST_DIRECTORY, "sphal"),
        ) + listOf("/vendor", "/odm", "/product", "/system_ext", "/linkerconfig")
            .filter { File(it).isDirectory }
            .map { ResolvedProotMount(it, it, "sphal") }

    override fun wrapGuestCommand(command: List<String>): List<String> {
        require(command.isNotEmpty()) { "A guest command is required" }
        return buildList {
            add("/usr/bin/env")
            vulkanLibrary?.let { add("MALI_ICD_LIB=$it") }
            if (extraVendorDirectories.isNotEmpty()) {
                add("HYBRIS_EXTRA_LIB_DIRS=${extraVendorDirectories.joinToString(":")}")
            }
            add("${SphalRuntimeInstaller.GUEST_DIRECTORY}/bin/proot-sphal-run")
            add(maliLibrary)
            addAll(command)
        }
    }
}

internal object SphalDeviceLibraries {
    private val maliCandidates =
        listOf(
            "/vendor/lib64/egl/libGLES_mali.so",
            "/vendor/lib64/libGLES_mali.so",
            "/odm/lib64/egl/libGLES_mali.so",
        )

    fun maliLibrary(): String? = maliCandidates.firstOrNull { File(it).canRead() }

    fun vulkanLibrary(): String? =
        listOf("/vendor/lib64/hw", "/odm/lib64/hw")
            .asSequence()
            .map(::File)
            .flatMap { it.listFiles().orEmpty().asSequence() }
            .filter { it.name.startsWith("vulkan.") && it.name.endsWith(".so") && it.canRead() }
            .sortedByDescending { it.name.contains("mali", ignoreCase = true) }
            .firstOrNull()
            ?.absolutePath

    fun extraVendorDirectories(): List<String> =
        listOf("/vendor/lib64", "/odm/lib64")
            .asSequence()
            .map(::File)
            .flatMap { it.listFiles().orEmpty().asSequence() }
            .filter { it.isDirectory && it.canRead() && it.listFiles()?.any { child -> child.name.endsWith(".so") } == true }
            .map(File::getAbsolutePath)
            .sorted()
            .toList()
}
