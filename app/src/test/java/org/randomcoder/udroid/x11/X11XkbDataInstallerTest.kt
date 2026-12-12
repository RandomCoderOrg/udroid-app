package org.randomcoder.udroid.x11

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class X11XkbDataInstallerTest {
    @Test
    fun completeTreeIsUsable() {
        val root = Files.createTempDirectory("xkb").toFile()
        try {
            listOf(
                "rules/evdev",
                "symbols/us",
                "keycodes/evdev",
                "types/complete",
                "compat/complete",
            ).forEach { relative ->
                val file = root.resolve(relative)
                file.parentFile.mkdirs()
                file.writeText("test")
            }

            assertTrue(X11XkbDataInstaller.isUsable(root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingOrIncompleteTreeIsNotUsable() {
        val root = Files.createTempDirectory("xkb").toFile()
        try {
            assertFalse(X11XkbDataInstaller.isUsable(root))

            val partial = root.resolve("symbols/us")
            partial.parentFile.mkdirs()
            partial.writeText("test")
            assertFalse(X11XkbDataInstaller.isUsable(root))
        } finally {
            root.deleteRecursively()
        }
    }
}
