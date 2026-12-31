package org.randomcoder.udroid.runtime

import org.junit.Assert.assertEquals
import org.randomcoder.udroid.install.RootfsInstallationPipeline
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ImportedRootfsDiscoveryTest {
    @Test
    fun `manual rootfs with os-release and guest shell is discovered`() {
        val parent = Files.createTempDirectory("udroid-imported-rootfs").toFile()
        try {
            val rootfs = parent.resolve("proot-debian-trixie").apply { mkdirs() }
            rootfs.resolve("etc").mkdirs()
            rootfs.resolve("etc/os-release").writeText("PRETTY_NAME=\"Debian GNU/Linux 13\"\n")
            rootfs.resolve("bin").mkdirs()
            rootfs.resolve("bin/sh").writeText("#!/bin/sh\n")

            val discovered = InstalledRootfsDiscovery.scan(parent)

            assertEquals(1, discovered.size)
            assertEquals("proot-debian-trixie", discovered.single().name)
            assertTrue(RootfsInstallationPipeline.isReady(rootfs))
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test
    fun `directory without guest shell or during install is ignored`() {
        val parent = Files.createTempDirectory("udroid-incomplete-rootfs").toFile()
        try {
            val rootfs = parent.resolve("partial").apply { mkdirs() }
            rootfs.resolve("etc").mkdirs()
            rootfs.resolve("etc/os-release").writeText("NAME=partial\n")
            assertFalse(RootfsInstallationPipeline.isImportedRootfs(rootfs))
            assertTrue(InstalledRootfsDiscovery.scan(parent).isEmpty())

            rootfs.resolve("bin").mkdirs()
            rootfs.resolve("bin/sh").writeText("#!/bin/sh\n")
            rootfs.resolve(".udroid-installing").writeText("format=1\n")
            assertFalse(RootfsInstallationPipeline.isImportedRootfs(rootfs))
            assertTrue(InstalledRootfsDiscovery.scan(parent).isEmpty())
        } finally {
            parent.deleteRecursively()
        }
    }
}
