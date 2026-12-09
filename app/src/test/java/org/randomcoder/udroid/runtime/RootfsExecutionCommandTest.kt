package org.randomcoder.udroid.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RootfsExecutionCommandTest {
    @Test
    fun launchOptionsAreBackendSpecificAndStayBeforeTheRootfs() {
        val options = RootfsLaunchOptions(
            prootLink2Symlink = false,
            prootKillOnExit = false,
            prootRootId = false,
            chrootFakeId = false,
            chrootLink2Symlink = false,
            chrootRewrite = true,
            prootArguments = "--verbose\n--bind=/host/with space:/guest/with space",
            chrootArguments = "--shared-proc\n--no-ptrace",
        )
        val proot = RootfsExecutionCommand.build(
            RootfsExecutionBackend.PROOT, "/proot", null, "/rootfs", "/",
            emptyList(), null, ProotCompatibilityConfiguration(), emptyList(),
            emptyList(), listOf("/bin/sh"), options,
        )
        assertFalse(proot.contains("--link2symlink"))
        assertFalse(proot.contains("--kill-on-exit"))
        assertFalse(proot.contains("--root-id"))
        assertEquals("--bind=/host/with space:/guest/with space", proot[proot.indexOf("--verbose") + 1])
        assertFalse(proot.contains("--shared-proc"))

        val chroot = RootfsExecutionCommand.build(
            RootfsExecutionBackend.CHROOT_NG, "/proot", "/chroot-ng", "/rootfs", "/",
            emptyList(), null, ProotCompatibilityConfiguration(), emptyList(),
            emptyList(), listOf("/bin/sh"), options,
        )
        assertFalse(chroot.contains("-u"))
        assertFalse(chroot.contains("-l"))
        assertEquals(listOf("-R", "-w"), chroot.subList(1, 3))
        assertEquals(listOf("--shared-proc", "--no-ptrace", "/rootfs"),
            chroot.subList(chroot.indexOf("--shared-proc"), chroot.indexOf("/rootfs") + 1))
        assertFalse(chroot.contains("--verbose"))
    }

    @Test
    fun invalidLaunchArgumentsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            RootfsLaunchOptions(prootArguments = "--bind=/host:\u0000guest").validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            RootfsLaunchOptions(chrootArguments = "--flag\n".repeat(129)).validated()
        }
    }

    @Test
    fun chrootNgPreservesMountsEnvironmentAndGuestCommand() {
        val command =
            RootfsExecutionCommand.build(
                backend = RootfsExecutionBackend.CHROOT_NG,
                prootPath = "/host/proot",
                chrootNgPath = "/host/chroot-ng",
                rootfsPath = "/host/rootfs",
                guestWorkingDirectory = "/root",
                mounts = listOf(
                    ResolvedProotMount("/system", "/system", "test"),
                    ResolvedProotMount("/host/x11", "/tmp/.X11-unix", "test"),
                ),
                launchProfile = null,
                compatibility = ProotCompatibilityConfiguration(sysvipcEnabled = true),
                additionalProotArguments = listOf("--unknown-proot-flag"),
                guestEnvironment = listOf("HOME=/root", "DISPLAY=:0"),
                guestCommand = listOf("/bin/bash", "--login"),
            )
        assertEquals("/host/chroot-ng", command.first())
        assertEquals(
            listOf(
                "/host/chroot-ng", "-u", "-l", "-w", "/root", "-b", "/system:/system",
                "-b", "/host/x11:/tmp/.X11-unix", "/host/rootfs",
            ),
            command.take(10),
        )
        assertEquals(listOf("/usr/bin/env", "-i", "HOME=/root", "DISPLAY=:0", "/bin/bash", "--login"), command.takeLast(6))
        assertFalse(command.contains("--sysvipc"))
        assertFalse(command.contains("--unknown-proot-flag"))
    }

    @Test
    fun chrootNgRequiresInstalledExecutable() {
        assertThrows(IllegalArgumentException::class.java) {
            RootfsExecutionCommand.build(
                RootfsExecutionBackend.CHROOT_NG, "/host/proot", null, "/host/rootfs", "/",
                emptyList(), null, ProotCompatibilityConfiguration(), emptyList(), emptyList(), listOf("/bin/sh"),
            )
        }
    }

    @Test
    fun prootStillUsesItsCompatibilityFlags() {
        val command =
            RootfsExecutionCommand.build(
                RootfsExecutionBackend.PROOT, "/host/proot", null, "/host/rootfs", "/root",
                emptyList(), null, ProotCompatibilityConfiguration(sysvipcEnabled = true),
                listOf("--verbose"), listOf("HOME=/root"), listOf("/bin/sh"),
            )
        assertEquals("/host/proot", command.first())
        assertTrue(command.contains("--sysvipc"))
        assertTrue(command.contains("--verbose"))
        assertTrue(command.contains("--rootfs=/host/rootfs"))
    }
}
