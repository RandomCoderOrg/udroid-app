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
            "logical=720x1519 head=0x0mm\n"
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
            "logical=240x506 head=44x92mm\n"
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
