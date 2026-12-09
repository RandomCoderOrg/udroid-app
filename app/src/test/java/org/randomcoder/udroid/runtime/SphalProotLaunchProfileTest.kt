package org.randomcoder.udroid.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SphalProotLaunchProfileTest {
    @Test
    fun `wraps every guest command through the same SPHAL runtime`() {
        val directory = Files.createTempDirectory("sphal-test").toFile()
        try {
            val profile =
                SphalProotLaunchProfile(
                    runtimeDirectory = directory,
                    maliLibrary = "/vendor/lib64/egl/libGLES_mali.so",
                    vulkanLibrary = "/vendor/lib64/hw/vulkan.mali.so",
                    extraVendorDirectories = listOf("/vendor/lib64/mt6853"),
                )
            val bindings = mutableListOf<String>()
            profile.addBindings(bindings)
            assertTrue(bindings.contains("${directory.absolutePath}:/opt/proot-sphal"))
            assertEquals(
                listOf(
                    "/usr/bin/env",
                    "MALI_ICD_LIB=/vendor/lib64/hw/vulkan.mali.so",
                    "HYBRIS_EXTRA_LIB_DIRS=/vendor/lib64/mt6853",
                    "/opt/proot-sphal/bin/proot-sphal-run",
                    "/vendor/lib64/egl/libGLES_mali.so",
                    "glxgears",
                    "-fullscreen",
                ),
                profile.wrapGuestCommand(listOf("glxgears", "-fullscreen")),
            )
        } finally {
            directory.delete()
        }
    }

    @Test
    fun `rejects unsafe packaged asset entries`() {
        assertEquals(
            listOf("bin/proot-sphal-run", "lib/zenfox/libGL.so.1"),
            SphalRuntimeInstaller.parseEntries("bin/proot-sphal-run,lib/zenfox/libGL.so.1"),
        )
        for (unsafe in listOf("../lib.so", "/system/lib.so", "lib//lib.so", "lib.so,lib.so")) {
            try {
                SphalRuntimeInstaller.parseEntries(unsafe)
                throw AssertionError("Accepted $unsafe")
            } catch (_: IllegalStateException) {
                // Expected.
            }
        }
    }
}
