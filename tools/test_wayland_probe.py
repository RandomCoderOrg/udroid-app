#!/usr/bin/env python3

import importlib.util
from pathlib import Path
import unittest


SPEC = importlib.util.spec_from_file_location(
    "wayland_probe",
    Path(__file__).with_name("wayland-probe.py"),
)
WAYLAND_PROBE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(WAYLAND_PROBE)


class WaylandProbeTest(unittest.TestCase):
    def test_parses_physical_and_override_sizes(self):
        text = "Physical size: 720x1600\nOverride size: 720x1200\n"
        self.assertEqual((720, 1600), WAYLAND_PROBE.parse_physical_size(text))
        self.assertEqual((720, 1200), WAYLAND_PROBE.parse_override_size(text))
        self.assertIsNone(WAYLAND_PROBE.parse_override_size("Physical size: 720x1600"))

    def test_choose_resize_size_changes_height(self):
        self.assertEqual((720, 1200), WAYLAND_PROBE.choose_resize_size(720, 1600))
        self.assertNotEqual((720, 600), WAYLAND_PROBE.choose_resize_size(720, 600))

    def test_parses_compositor_pid_from_ps_output(self):
        ps_text = (
            "u0_a318 14504 901 6008496 135800 SyS_epoll_wait 0 S "
            "org.randomcoder.udroid.dev:wayland\n"
            "u0_a318 14532 14530 205367696 137412 do_sys_poll 0 S "
            "obsidian --no-sandbox\n"
        )
        self.assertEqual(
            [14504],
            WAYLAND_PROBE.compositor_pids(ps_text, "org.randomcoder.udroid.dev"),
        )
        self.assertEqual([], WAYLAND_PROBE.compositor_pids(ps_text, "org.randomcoder.udroid"))

    def test_parses_physical_and_override_densities(self):
        text = "Physical density: 300\nOverride density: 420\n"
        self.assertEqual(300, WAYLAND_PROBE.parse_physical_density(text))
        self.assertEqual(420, WAYLAND_PROBE.parse_override_density(text))
        self.assertIsNone(WAYLAND_PROBE.parse_override_density("Physical density: 300"))

    def test_density_scale_and_physical_size_mapping(self):
        self.assertEqual(1, WAYLAND_PROBE.expected_scale_for_density(160))
        self.assertEqual(2, WAYLAND_PROBE.expected_scale_for_density(240))
        self.assertEqual(2, WAYLAND_PROBE.expected_scale_for_density(300))
        self.assertEqual(3, WAYLAND_PROBE.expected_scale_for_density(420))
        self.assertEqual(61, WAYLAND_PROBE.expected_mm_for_pixels(720, 300))
        self.assertEqual(129, WAYLAND_PROBE.expected_mm_for_pixels(1519, 300))
        self.assertEqual(0, WAYLAND_PROBE.expected_mm_for_pixels(720, 0))

    def test_parses_output_scaling_mode_with_desktop_default(self):
        self.assertEqual("desktop", WAYLAND_PROBE.parse_output_mode(""))
        self.assertEqual("desktop", WAYLAND_PROBE.parse_output_mode("<map/>"))
        self.assertEqual(
            "mobile",
            WAYLAND_PROBE.parse_output_mode(
                '<string name="mode">mobile</string>'
            ),
        )
        self.assertEqual(
            "desktop",
            WAYLAND_PROBE.parse_output_mode(
                '<string name="mode">desktop</string>'
            ),
        )
        self.assertEqual(
            (1, 0), WAYLAND_PROBE.expected_output_profile("desktop", 300)
        )
        self.assertEqual(
            (2, 300), WAYLAND_PROBE.expected_output_profile("mobile", 300)
        )

    def test_desktop_output_config_validation(self):
        line = (
            "01-01 12:51:38.657 I/uDroid-Wayland(18792): "
            "android output: scale=1 densityDpi=0 mode=720x1519 "
            "logical=720x1519 head=0x0mm fractional=1.0000\n"
        )
        configs = WAYLAND_PROBE.parse_output_configs(line)
        self.assertEqual(1, len(configs))
        self.assertEqual(
            [], WAYLAND_PROBE.validate_output_config(configs[0], 300, "desktop")
        )
        wrong_scale = line.replace("scale=1", "scale=2")
        wrong_head = line.replace("head=0x0mm", "head=61x129mm")
        for bad in (wrong_scale, wrong_head):
            config = WAYLAND_PROBE.parse_output_configs(bad)[0]
            self.assertTrue(
                WAYLAND_PROBE.validate_output_config(config, 300, "desktop")
            )

    def test_output_config_line_validates_scale_logical_and_physical_size(self):
        line = (
            "01-01 12:51:38.657 I/uDroid-Wayland(18792): "
            "output config: scale=3 densityDpi=420 mode=720x1519 "
            "logical=274x578 head=44x92mm fractional=2.6250\n"
        )
        configs = WAYLAND_PROBE.parse_output_configs(line)
        self.assertEqual(1, len(configs))
        self.assertEqual([], WAYLAND_PROBE.validate_output_config(configs[0], 420))
        bad = line.replace("scale=3", "scale=2").replace("head=44x92mm", "head=61x129mm")
        self.assertEqual(1, len(WAYLAND_PROBE.parse_output_configs(bad)))
        self.assertTrue(
            WAYLAND_PROBE.validate_output_config(
                WAYLAND_PROBE.parse_output_configs(bad)[0], 420
            )
        )


    def test_parses_active_rootfs_and_android_clipboard(self):
        prefs = '<string name="rootfs-name">proot-debian-trixie</string>'
        self.assertEqual(
            "proot-debian-trixie", WAYLAND_PROBE.parse_active_rootfs(prefs)
        )
        self.assertIsNone(WAYLAND_PROBE.parse_active_rootfs(""))
        clipboard = WAYLAND_PROBE.parse_android_clipboard_output(
            "plain=hello\nhtml=<b>hello</b>\nuri=\n"
        )
        self.assertEqual("hello", clipboard["plain"])
        self.assertEqual("<b>hello</b>", clipboard["html"])
        self.assertEqual("", clipboard["uri"])

    def test_parses_and_validates_guest_client_output_metadata(self):
        log = "\n".join(
            [
                "output_geometry x=0 y=0 width_mm=61 height_mm=129 make=uDroid model=Android transform=0",
                "output_scale factor=2",
                "output_mode flags=3 width=720 height=1519 refresh=60000",
                "fractional_preferred scale=225",
                "render logical=384x810 scale=2 buffer=768x1620",
            ]
        )
        meta = WAYLAND_PROBE.parse_output_metadata(log)
        self.assertEqual(2, meta["scale"])
        self.assertEqual(61, meta["head_width_mm"])
        self.assertEqual(384, meta["logical_width"])
        self.assertEqual(225, meta["fractional_preferred"])
        self.assertEqual(
            [], WAYLAND_PROBE.validate_client_output(meta, "mobile", 300)
        )
        self.assertTrue(
            WAYLAND_PROBE.validate_client_output(meta, "desktop", 300)
        )
        desktop_log = log.replace("factor=2", "factor=1").replace(
            "width_mm=61 height_mm=129", "width_mm=0 height_mm=0"
        ).replace("fractional_preferred scale=225", "fractional_preferred scale=120").replace(
            "render logical=384x810 scale=2 buffer=768x1620",
            "render logical=720x1519 scale=1 buffer=720x1519",
        )
        desktop_meta = WAYLAND_PROBE.parse_output_metadata(desktop_log)
        self.assertEqual(
            [],
            WAYLAND_PROBE.validate_client_output(desktop_meta, "desktop", 300),
        )
        rotated_log = "\n".join(
            [
                "output_geometry x=0 y=0 width_mm=131 height_mm=55 make=uDroid model=Android transform=1",
                "output_scale factor=2",
                "output_mode flags=3 width=647 height=1547 refresh=60000",
                "fractional_preferred scale=225",
                "render logical=825x345 scale=2 buffer=1650x690",
            ]
        )
        rotated_meta = WAYLAND_PROBE.parse_output_metadata(rotated_log)
        self.assertEqual(
            [],
            WAYLAND_PROBE.validate_client_output(
                rotated_meta, "mobile", 300, expected_transform=1
            ),
        )
        self.assertTrue(
            WAYLAND_PROBE.validate_client_output(
                rotated_meta, "mobile", 300, expected_transform=0
            )
        )

    def test_parses_pointer_touch_and_drag_event_coordinates(self):
        text = "\n".join(
            [
                "pointer_enter serial=1 x=10.0 y=20.0",
                "pointer_motion x=42.5 y=84.5",
                "touch_down serial=2 id=0 x=5.0 y=6.0",
                "touch_motion id=0 x=15.0 y=16.0",
                "touch_up id=0",
                "drag_enter serial=3 x=220.0 y=450.0",
                "drag_motion x=520.0 y=850.0",
                "drag_drop",
            ]
        )
        self.assertEqual(
            [(10.0, 20.0), (42.5, 84.5)],
            WAYLAND_PROBE.pointer_positions(text),
        )
        events = WAYLAND_PROBE.touch_events(text)
        self.assertEqual(["down", "motion"], [event[1] for event in events])
        self.assertEqual(15.0, events[1][3])
        self.assertEqual((220.0, 450.0), WAYLAND_PROBE.drag_enter_position(text))
        self.assertEqual((520.0, 850.0), WAYLAND_PROBE.last_drag_motion(text))

    def test_detects_foreground_wayland_preview(self):
        foreground = (
            "  topResumedActivity=ActivityRecord{481f7ad u0 "
            "org.randomcoder.udroid.dev/org.randomcoder.udroid.ui.WaylandSessionActivity} t503\n"
        )
        background = (
            "  topResumedActivity=ActivityRecord{481f7ad u0 "
            "org.randomcoder.udroid.dev/org.randomcoder.udroid.MainActivity} t503\n"
        )
        self.assertTrue(
            WAYLAND_PROBE.preview_in_foreground(foreground, "org.randomcoder.udroid.dev")
        )
        self.assertFalse(
            WAYLAND_PROBE.preview_in_foreground(background, "org.randomcoder.udroid.dev")
        )

    def test_resize_log_requires_geometry_path_and_clean_surface_logs(self):
        good = (
            "01-01 11:54:11.164 D/uDroid-Wayland(14504): "
            "update_surface window=0x0 size=720x1119 (geometry)\n"
        )
        self.assertEqual([], WAYLAND_PROBE.analyze_resize_logs(good, minimum_geometry=1))
        self.assertTrue(
            WAYLAND_PROBE.analyze_resize_logs(good, minimum_geometry=2)
        )
        for forbidden in WAYLAND_PROBE.FORBIDDEN_LOG_PATTERNS:
            self.assertTrue(
                WAYLAND_PROBE.analyze_resize_logs(good + forbidden + "\n")
            )


if __name__ == "__main__":
    unittest.main()
