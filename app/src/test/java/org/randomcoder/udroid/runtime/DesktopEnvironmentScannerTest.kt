package org.randomcoder.udroid.runtime

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopEnvironmentScannerTest {
    @Test
    fun `discovers and classifies xsession desktop files`() {
        val rootfs = Files.createTempDirectory("udroid-desktops").toFile()
        val sessions = rootfs.resolve("usr/share/xsessions").apply { mkdirs() }
        sessions.resolve("xfce.desktop").writeText(
            """
            [Desktop Entry]
            Name=Xfce Session
            Exec=startxfce4
            Type=Application
            DesktopNames=XFCE
            """.trimIndent(),
        )
        sessions.resolve("hidden.desktop").writeText(
            """
            [Desktop Entry]
            Name=Hidden
            Exec=hidden-session
            Type=Application
            Hidden=true
            """.trimIndent(),
        )

        val result = DesktopEnvironmentScanner().scan(rootfs)

        assertEquals(1, result.size)
        assertEquals("xfce", result.single().id)
        assertEquals("Xfce Session", result.single().name)
        assertEquals(listOf("startxfce4"), result.single().command)
        assertEquals(DesktopEnvironmentKind.XFCE, result.single().kind)
    }

    @Test
    fun `discovers display manager XSession entries`() {
        val rootfs = Files.createTempDirectory("udroid-plasma").toFile()
        val sessions = rootfs.resolve("usr/share/xsessions").apply { mkdirs() }
        sessions.resolve("plasmax11.desktop").writeText(
            """
            [Desktop Entry]
            Type=XSession
            Exec=/usr/bin/startplasma-x11
            DesktopNames=KDE
            Name=Plasma (X11)
            """.trimIndent(),
        )

        val result = DesktopEnvironmentScanner().scan(rootfs)

        assertEquals(1, result.size)
        assertEquals("plasmax11", result.single().id)
        assertEquals(listOf("/usr/bin/startplasma-x11"), result.single().command)
        assertEquals(DesktopEnvironmentKind.PLASMA, result.single().kind)
    }

    @Test
    fun `ignores malformed session commands`() {
        val rootfs = Files.createTempDirectory("udroid-desktops").toFile()
        val sessions = rootfs.resolve("usr/share/xsessions").apply { mkdirs() }
        sessions.resolve("broken.desktop").writeText(
            """
            [Desktop Entry]
            Name=Broken
            Exec="unterminated
            Type=Application
            """.trimIndent(),
        )

        assertTrue(DesktopEnvironmentScanner().scan(rootfs).isEmpty())
    }

    @Test
    fun `desktop launch passes session arguments without interpolating them into shell`() {
        val desktop =
            DesktopEnvironment(
                id = "xfce",
                name = "Xfce",
                command = listOf("startxfce4", "--demo=one;touch /tmp/no"),
                desktopFilePath = "/usr/share/xsessions/xfce.desktop",
                kind = DesktopEnvironmentKind.XFCE,
            )
        val arguments =
            ProotDesktopLaunchBuilder.buildArguments(
                prootPath = "/data/proot",
                rootfsPath = "/data/rootfs",
                x11SocketDirectory = "/data/x11/.X11-unix",
                guestHome = "/root",
                environment = desktop,
                configuration =
                    DesktopConfiguration(
                        environmentId = desktop.id,
                        compositingEnabled = false,
                        touchScaleEnabled = true,
                    ),
                hasDbusRunSession = true,
                audioAuthDirectory = "/data/audio/transport",
            )

        assertTrue(arguments.contains("/usr/bin/dbus-run-session"))
        assertTrue(arguments.contains("/data/audio/transport:/tmp/.udroid-pulse"))
        assertTrue(arguments.contains("PULSE_SERVER=tcp:127.0.0.1:4713"))
        assertTrue(arguments.contains("PULSE_COOKIE=/tmp/.udroid-pulse/cookie"))
        assertTrue(arguments.contains("GDK_SCALE=2"))
        val script = arguments[arguments.indexOf("-lc") + 1]
        assertTrue(script.contains("-s false"))
        assertTrue(script.endsWith("exec \"\$@\""))
        assertEquals(desktop.command, arguments.takeLast(desktop.command.size))
        assertFalse(script.contains(desktop.command.last()))
    }

    @Test
    fun `wayland desktop launch uses embedded runtime environment and mount`() {
        val desktop =
            DesktopEnvironment(
                id = "demo",
                name = "Demo Wayland",
                command = listOf("/usr/bin/demo-desktop"),
                desktopFilePath = "/usr/share/waylandsessions/demo.desktop",
                kind = DesktopEnvironmentKind.OTHER,
            )
        val arguments =
            ProotDesktopLaunchBuilder.buildArguments(
                prootPath = "/data/proot",
                rootfsPath = "/data/rootfs",
                x11SocketDirectory = null,
                waylandRuntimeDirectory = "/data/wayland",
                guestHome = "/root",
                environment = desktop,
                configuration =
                    DesktopConfiguration(
                        environmentId = desktop.id,
                        compositingEnabled = false,
                        touchScaleEnabled = false,
                    ),
                hasDbusRunSession = false,
            )

        assertTrue("/data/wayland:/tmp/udroid-wayland" in arguments)
        assertTrue("XDG_RUNTIME_DIR=/tmp/udroid-wayland" in arguments)
        assertTrue("WAYLAND_DISPLAY=wayland-0" in arguments)
        assertTrue("XDG_SESSION_TYPE=wayland" in arguments)
        assertTrue("GDK_BACKEND=wayland" in arguments)
        assertTrue("QT_QPA_PLATFORM=wayland" in arguments)
        assertFalse("DISPLAY=:0" in arguments)
        assertFalse("GDK_BACKEND=x11" in arguments)
    }

    @Test
    fun `desktop launch applies an optional graphics profile to the session command`() {
        val desktop =
            DesktopEnvironment(
                id = "xfce",
                name = "Xfce",
                command = listOf("startxfce4"),
                desktopFilePath = "/usr/share/xsessions/xfce.desktop",
                kind = DesktopEnvironmentKind.XFCE,
            )
        val profile =
            object : ProotLaunchProfile {
                override fun bindings() =
                    listOf(ResolvedProotMount("/data/gfxstream", "/opt/udroid/gfxstream", "test"))

                override fun wrapGuestCommand(command: List<String>): List<String> =
                    listOf("/opt/udroid/gfxstream/bin/udroid-gfxstream-run") + command
            }

        val arguments =
            ProotDesktopLaunchBuilder.buildArguments(
                prootPath = "/data/proot",
                rootfsPath = "/data/rootfs",
                x11SocketDirectory = "/data/x11/.X11-unix",
                guestHome = "/root",
                environment = desktop,
                configuration =
                    DesktopConfiguration(
                        environmentId = desktop.id,
                        compositingEnabled = false,
                        touchScaleEnabled = false,
                        graphicsProfile = DesktopGraphicsProfile.GFXSTREAM_EXPERIMENTAL,
                    ),
                hasDbusRunSession = true,
                launchProfile = profile,
            )

        assertTrue(arguments.contains("/data/gfxstream:/opt/udroid/gfxstream"))
        assertEquals(
            listOf(
                "/opt/udroid/gfxstream/bin/udroid-gfxstream-run",
                "/usr/bin/dbus-run-session",
                "--",
                "/bin/sh",
            ),
            arguments.subList(
                arguments.indexOf("/opt/udroid/gfxstream/bin/udroid-gfxstream-run"),
                arguments.indexOf("/opt/udroid/gfxstream/bin/udroid-gfxstream-run") + 4,
            ),
        )
        assertEquals("startxfce4", arguments.last())
    }

    @Test
    fun `desktop launch wraps the session with the selected graphics environment`() {
        val desktop =
            DesktopEnvironment(
                id = "xfce",
                name = "Xfce",
                command = listOf("startxfce4"),
                desktopFilePath = "/usr/share/xsessions/xfce.desktop",
                kind = DesktopEnvironmentKind.XFCE,
            )
        val arguments =
            ProotDesktopLaunchBuilder.buildArguments(
                prootPath = "/data/proot",
                rootfsPath = "/data/rootfs",
                x11SocketDirectory = "/data/x11/.X11-unix",
                guestHome = "/root",
                environment = desktop,
                configuration = DesktopConfiguration(desktop.id, false, false),
                hasDbusRunSession = false,
                launchProfile =
                    EnvironmentProotLaunchProfile.from(DesktopGraphicsProfile.SOFTWARE),
            )

        assertEquals(
            listOf(
                "/usr/bin/env",
                "LIBGL_ALWAYS_SOFTWARE=1",
                "GALLIUM_DRIVER=llvmpipe",
                "/bin/sh",
            ),
            arguments.subList(
                arguments.lastIndexOf("/usr/bin/env"),
                arguments.lastIndexOf("/usr/bin/env") + 4,
            ),
        )
        assertEquals("startxfce4", arguments.last())
    }

    @Test
    fun `desktop receives saved guest variables before locked desktop variables`() {
        val desktop =
            DesktopEnvironment(
                id = "xfce",
                name = "Xfce",
                command = listOf("startxfce4"),
                desktopFilePath = "/usr/share/xsessions/xfce.desktop",
                kind = DesktopEnvironmentKind.XFCE,
            )
        val arguments =
            ProotDesktopLaunchBuilder.buildArguments(
                prootPath = "/data/proot",
                rootfsPath = "/data/rootfs",
                x11SocketDirectory = "/data/x11/.X11-unix",
                guestHome = "/root",
                environment = desktop,
                configuration = DesktopConfiguration(desktop.id, false, false),
                hasDbusRunSession = false,
                guestEnvironment =
                    ProotEnvironmentResolver.resolve(
                        ProotEnvironmentProfile(
                            customVariables =
                                listOf(ProotCustomEnvironmentVariable("custom", "GTK_THEME", "Adwaita dark")),
                        ),
                    ),
            )

        assertTrue(arguments.indexOf("GTK_THEME=Adwaita dark") < arguments.indexOf("DISPLAY=:0"))
        assertTrue(
            arguments.indexOf("GTK_THEME=Adwaita dark") <
                arguments.indexOf("XDG_CURRENT_DESKTOP=XFCE"),
        )
    }

    @Test
    fun `unknown stored graphics profile safely falls back to standard`() {
        assertEquals(
            DesktopGraphicsProfile.STANDARD,
            DesktopGraphicsProfile.fromStorage("future-driver"),
        )
    }

    @Test
    fun `environment graphics profiles survive storage`() {
        assertEquals(
            DesktopGraphicsProfile.SOFTWARE,
            DesktopGraphicsProfile.fromStorage(DesktopGraphicsProfile.SOFTWARE.storageValue),
        )
        assertEquals(
            DesktopGraphicsProfile.ZINK,
            DesktopGraphicsProfile.fromStorage(DesktopGraphicsProfile.ZINK.storageValue),
        )
        assertEquals(
            DesktopGraphicsProfile.VIRGL,
            DesktopGraphicsProfile.fromStorage(DesktopGraphicsProfile.VIRGL.storageValue),
        )
        assertEquals(
            DesktopGraphicsProfile.VIRGL_ANGLE,
            DesktopGraphicsProfile.fromStorage(DesktopGraphicsProfile.VIRGL_ANGLE.storageValue),
        )
        assertEquals(
            DesktopGraphicsProfile.VENUS_EXPERIMENTAL,
            DesktopGraphicsProfile.fromStorage(
                DesktopGraphicsProfile.VENUS_EXPERIMENTAL.storageValue,
            ),
        )
    }

    @Test
    fun `VirGL server modes survive storage and unknown values stay automatic`() {
        VirglServerMode.entries.forEach { mode ->
            assertEquals(mode, VirglServerMode.fromStorage(mode.storageValue))
        }
        assertEquals(VirglServerMode.AUTOMATIC, VirglServerMode.fromStorage("future-mode"))
    }

    @Test
    fun `VirGL compatibility mode disables desktop compositing`() {
        val compatible =
            DesktopConfiguration(
                environmentId = "xfce",
                compositingEnabled = true,
                touchScaleEnabled = false,
                graphicsProfile = DesktopGraphicsProfile.VIRGL_ANGLE,
            )
        assertFalse(compatible.effectiveCompositingEnabled)
        assertTrue(
            compatible.copy(virglServerMode = VirglServerMode.MULTI_CLIENT)
                .effectiveCompositingEnabled,
        )
        assertTrue(
            compatible.copy(graphicsProfile = DesktopGraphicsProfile.VENUS_EXPERIMENTAL)
                .effectiveCompositingEnabled,
        )
    }

    @Test
    fun `inactive gfxstream profile safely falls back to standard`() {
        assertEquals(
            DesktopGraphicsProfile.STANDARD,
            DesktopGraphicsProfile.fromStorage(
                DesktopGraphicsProfile.GFXSTREAM_EXPERIMENTAL.storageValue,
            ),
        )
    }
}
