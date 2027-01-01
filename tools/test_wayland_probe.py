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
