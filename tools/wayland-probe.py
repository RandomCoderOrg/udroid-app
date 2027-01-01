#!/usr/bin/env python3
"""Run focused Wayland device regression probes against a dev build."""

import argparse
import os
import re
import subprocess
import sys
import time

GEOMETRY_RE = re.compile(
    r"update_surface window=(?:0x0|null|\(nil\)) size=\d+x\d+ \(geometry\)"
)
OUTPUT_CONFIG_RE = re.compile(
    r"(?:android output|output config): scale=(\d+) densityDpi=(\d+) "
    r"mode=(\d+)x(\d+) logical=(\d+)x(\d+) head=(\d+)x(\d+)mm"
)
OUTPUT_MODE_RE = re.compile(r'<string name="mode">([^<]+)</string>')
DENSITY_PROBE_TARGETS = (160, 240, 300, 420)
DESKTOP_SETTLE_SECONDS = 1.0
FORBIDDEN_LOG_PATTERNS = (
    "ANativeWindow present failed",
    "connect: already connected",
    "dequeueBuffer failed",
    "Fatal signal",
)


def adb(args, *, serial=None, check=True):
    command = [os.environ.get("ADB", "adb")]
    if serial:
        command += ["-s", serial]
    result = subprocess.run(
        command + args,
        capture_output=True,
        text=True,
        errors="replace",
    )
    if check and result.returncode:
        raise RuntimeError((result.stderr or result.stdout).strip())
    return result


def parse_physical_size(text):
    match = re.search(r"Physical size:\s*(\d+)x(\d+)", text)
    return (int(match.group(1)), int(match.group(2))) if match else None


def parse_override_size(text):
    match = re.search(r"Override size:\s*(\d+)x(\d+)", text)
    return (int(match.group(1)), int(match.group(2))) if match else None


def parse_physical_density(text):
    match = re.search(r"Physical density:\s*(\d+)", text)
    return int(match.group(1)) if match else None


def parse_override_density(text):
    match = re.search(r"Override density:\s*(\d+)", text)
    return int(match.group(1)) if match else None


def expected_scale_for_density(density_dpi):
    normalized = max(1, int(density_dpi))
    return max(1, min(4, (normalized + 80) // 160))


def expected_mm_for_pixels(pixels, density_dpi):
    if pixels <= 0 or density_dpi <= 0:
        return 0
    return int(pixels * 25.4 / int(density_dpi) + 0.5)


def parse_output_mode(xml_text):
    match = OUTPUT_MODE_RE.search(xml_text or "")
    value = match.group(1) if match else None
    if value in ("desktop", "mobile"):
        return value
    return "desktop"


def read_output_mode(package, serial):
    result = adb(
        ["shell", f"run-as {package} cat shared_prefs/wayland-output-mode.xml"],
        serial=serial,
        check=False,
    )
    return parse_output_mode(result.stdout)


def expected_output_profile(mode, density_dpi):
    if mode == "mobile":
        normalized = max(1, int(density_dpi))
        return expected_scale_for_density(normalized), normalized
    return 1, 0


def parse_output_configs(text):
    configs = []
    for match in OUTPUT_CONFIG_RE.finditer(text):
        values = tuple(int(value) for value in match.groups())
        configs.append(
            {
                "scale": values[0],
                "density": values[1],
                "mode_width": values[2],
                "mode_height": values[3],
                "logical_width": values[4],
                "logical_height": values[5],
                "head_width_mm": values[6],
                "head_height_mm": values[7],
            }
        )
    return configs


def validate_output_config(config, density_dpi, mode="mobile"):
    violations = []
    expected_scale, expected_density = expected_output_profile(mode, density_dpi)
    if config["density"] != expected_density:
        violations.append(
            f"densityDpi {config['density']} != {expected_density}"
        )
    if config["scale"] != expected_scale:
        violations.append(
            f"scale {config['scale']} != {expected_scale}"
        )
    scale = max(1, config["scale"])
    for axis in ("width", "height"):
        mode_pixels = config[f"mode_{axis}"]
        logical = config[f"logical_{axis}"]
        if logical != mode_pixels // scale:
            violations.append(
                f"logical {axis} {logical} != {mode_pixels}//{scale}"
            )
        expected_mm = (
            0
            if mode == "desktop"
            else expected_mm_for_pixels(mode_pixels, density_dpi)
        )
        actual_mm = config[f"head_{axis}_mm"]
        if actual_mm != expected_mm:
            violations.append(
                f"head {axis} {actual_mm}mm != {expected_mm}mm"
            )
    return violations


def choose_resize_size(width, height):
    target_height = max(320, (height * 3) // 4)
    if target_height == height:
        target_height = max(1, height - 1)
    return width, target_height


def compositor_pids(ps_text, package):
    marker = f"{package}:wayland"
    pids = []
    for line in ps_text.splitlines():
        tokens = line.split()
        if marker in tokens and len(tokens) > 1 and tokens[1].isdigit():
            pids.append(int(tokens[1]))
    return sorted(pids)


def preview_in_foreground(dumpsys_text, package):
    marker = f"{package}/org.randomcoder.udroid.ui.WaylandSessionActivity"
    for line in dumpsys_text.splitlines():
        if "topResumedActivity=" not in line and "ResumedActivity:" not in line:
            continue
        if marker in line:
            return True
    return False


def analyze_resize_logs(log_text, *, minimum_geometry=1):
    violations = []
    geometry_count = len(GEOMETRY_RE.findall(log_text))
    if geometry_count < minimum_geometry:
        violations.append(
            f"expected at least {minimum_geometry} geometry-only resize event(s), found {geometry_count}"
        )
    for pattern in FORBIDDEN_LOG_PATTERNS:
        if pattern in log_text:
            violations.append(f"unexpected log: {pattern}")
    return violations


def read_logcat(serial):
    return adb(["logcat", "-d", "-v", "time"], serial=serial, check=False).stdout


def wait_for_logs(predicate, serial, timeout):
    deadline = time.monotonic() + timeout
    logs = ""
    while time.monotonic() < deadline:
        logs = read_logcat(serial)
        if predicate(logs):
            return logs
        time.sleep(0.25)
    return logs


def probe_resize(package, serial, timeout):
    ps_before = adb(
        ["shell", f"run-as {package} ps -A"],
        serial=serial,
        check=False,
    ).stdout
    pids_before = compositor_pids(ps_before, package)
    if not pids_before:
        raise RuntimeError(
            "Wayland preview is not running. Open the preview in the dev app first."
        )
    activity_state = adb(
        ["shell", "dumpsys", "activity", "activities"],
        serial=serial,
        check=False,
    ).stdout
    if not preview_in_foreground(activity_state, package):
        raise RuntimeError(
            "Wayland preview must be the foreground activity before running the resize probe."
        )

    wm_size = adb(["shell", "wm", "size"], serial=serial).stdout
    physical = parse_physical_size(wm_size)
    if not physical:
        raise RuntimeError(f"Could not parse wm size output: {wm_size.strip()}")
    previous_override = parse_override_size(wm_size)
    current = previous_override or physical
    target = choose_resize_size(*current)
    adb(["logcat", "-c"], serial=serial, check=False)
    try:
        adb(["shell", "wm", "size", f"{target[0]}x{target[1]}"], serial=serial)
        logs = wait_for_logs(
            lambda text: len(GEOMETRY_RE.findall(text)) >= 1,
            serial,
            timeout,
        )
        violations = analyze_resize_logs(logs, minimum_geometry=1)
        if violations:
            raise RuntimeError("resize probe failed: " + "; ".join(violations))
        pids_after = compositor_pids(
            adb(
                ["shell", f"run-as {package} ps -A"],
                serial=serial,
                check=False,
            ).stdout,
            package,
        )
        if pids_after != pids_before:
            raise RuntimeError(
                f"compositor restarted during resize: {pids_before} -> {pids_after}"
            )
    finally:
        if previous_override:
            adb(
                ["shell", "wm", "size", f"{previous_override[0]}x{previous_override[1]}"],
                serial=serial,
            )
        else:
            adb(["shell", "wm", "size", "reset"], serial=serial)

    restore_logs = wait_for_logs(
        lambda text: len(GEOMETRY_RE.findall(text)) >= 2,
        serial,
        timeout,
    )
    restore_violations = analyze_resize_logs(restore_logs, minimum_geometry=2)
    if restore_violations:
        raise RuntimeError(
            "resize restore probe failed: " + "; ".join(restore_violations)
        )
    pids_final = compositor_pids(
        adb(
            ["shell", f"run-as {package} ps -A"],
            serial=serial,
            check=False,
        ).stdout,
        package,
    )
    if pids_final != pids_before:
        raise RuntimeError(
            f"compositor restarted during restore: {pids_before} -> {pids_final}"
        )
    print(
        "Wayland resize probe passed: "
        f"{current[0]}x{current[1]} -> {target[0]}x{target[1]} -> restored; "
        f"compositor PID {pids_final[0]} unchanged"
    )


def probe_density(package, serial, timeout):
    ps_before = adb(
        ["shell", f"run-as {package} ps -A"],
        serial=serial,
        check=False,
    ).stdout
    pids_before = compositor_pids(ps_before, package)
    if not pids_before:
        raise RuntimeError(
            "Wayland preview is not running. Open the preview in the dev app first."
        )
    activity_state = adb(
        ["shell", "dumpsys", "activity", "activities"],
        serial=serial,
        check=False,
    ).stdout
    if not preview_in_foreground(activity_state, package):
        raise RuntimeError(
            "Wayland preview must be the foreground activity before running the density probe."
        )

    mode = read_output_mode(package, serial)
    wm_density = adb(["shell", "wm", "density"], serial=serial).stdout
    physical_density = parse_physical_density(wm_density)
    if not physical_density:
        raise RuntimeError(f"Could not parse wm density output: {wm_density.strip()}")
    previous_override = parse_override_density(wm_density)
    current = previous_override or physical_density
    baseline_configs = parse_output_configs(read_logcat(serial))
    if baseline_configs:
        baseline_violations = validate_output_config(
            baseline_configs[-1], current, mode
        )
        if baseline_violations:
            raise RuntimeError(
                f"{mode} scaling baseline failed: "
                + "; ".join(baseline_violations)
            )
    active_density = current
    checked = []
    try:
        for target in DENSITY_PROBE_TARGETS:
            if target == active_density:
                continue
            adb(["logcat", "-c"], serial=serial, check=False)
            adb(["shell", "wm", "density", str(target)], serial=serial)
            if mode == "mobile":
                logs = wait_for_logs(
                    lambda text, wanted=target: any(
                        config["density"] == wanted
                        for config in parse_output_configs(text)
                    ),
                    serial,
                    timeout,
                )
                configs = [
                    config
                    for config in parse_output_configs(logs)
                    if config["density"] == target
                ]
                if not configs:
                    raise RuntimeError(
                        f"no mobile output config applied for density {target}"
                    )
                violations = validate_output_config(configs[-1], target, mode)
            else:
                time.sleep(min(DESKTOP_SETTLE_SECONDS, max(0.1, timeout)))
                logs = read_logcat(serial)
                violations = []
                for config in parse_output_configs(logs):
                    violations.extend(validate_output_config(config, target, mode))
            for pattern in FORBIDDEN_LOG_PATTERNS:
                if pattern in logs:
                    violations.append(f"unexpected log: {pattern}")
            if violations:
                raise RuntimeError(
                    f"density {target} probe failed: " + "; ".join(violations)
                )
            active_density = target
            checked.append(target)
            pids_now = compositor_pids(
                adb(
                    ["shell", f"run-as {package} ps -A"],
                    serial=serial,
                    check=False,
                ).stdout,
                package,
            )
            if pids_now != pids_before:
                raise RuntimeError(
                    f"compositor restarted during density change: "
                    f"{pids_before} -> {pids_now}"
                )
    finally:
        restore_density = previous_override or physical_density
        if restore_density != active_density:
            adb(["logcat", "-c"], serial=serial, check=False)
        if previous_override:
            adb(
                ["shell", "wm", "density", str(previous_override)],
                serial=serial,
            )
        else:
            adb(["shell", "wm", "density", "reset"], serial=serial)

    restore_density = previous_override or physical_density
    if restore_density != active_density:
        if mode == "mobile":
            restore_logs = wait_for_logs(
                lambda text: any(
                    config["density"] == restore_density
                    for config in parse_output_configs(text)
                ),
                serial,
                timeout,
            )
            restore_configs = [
                config
                for config in parse_output_configs(restore_logs)
                if config["density"] == restore_density
            ]
            if not restore_configs:
                raise RuntimeError(
                    f"no mobile output config restored for density {restore_density}"
                )
            restore_violations = validate_output_config(
                restore_configs[-1], restore_density, mode
            )
        else:
            time.sleep(min(DESKTOP_SETTLE_SECONDS, max(0.1, timeout)))
            restore_logs = read_logcat(serial)
            restore_violations = []
            for config in parse_output_configs(restore_logs):
                restore_violations.extend(
                    validate_output_config(config, restore_density, mode)
                )
        for pattern in FORBIDDEN_LOG_PATTERNS:
            if pattern in restore_logs:
                restore_violations.append(f"unexpected log: {pattern}")
        if restore_violations:
            raise RuntimeError(
                "density restore probe failed: " + "; ".join(restore_violations)
            )
    restored_wm = adb(["shell", "wm", "density"], serial=serial).stdout
    restored_override = parse_override_density(restored_wm)
    restored_physical = parse_physical_density(restored_wm)
    if previous_override:
        if restored_override != previous_override:
            raise RuntimeError(
                f"density restore mismatch: expected override {previous_override}, "
                f"got {restored_override}"
            )
    elif restored_override is not None:
        raise RuntimeError(
            f"density restore left override {restored_override} instead of reset"
        )
    if restored_physical != physical_density:
        raise RuntimeError(
            f"physical density changed: {physical_density} -> {restored_physical}"
        )
    pids_final = compositor_pids(
        adb(
            ["shell", f"run-as {package} ps -A"],
            serial=serial,
            check=False,
        ).stdout,
        package,
    )
    if pids_final != pids_before:
        raise RuntimeError(
            f"compositor restarted during density restore: "
            f"{pids_before} -> {pids_final}"
        )
    print(
        f"Wayland density probe passed ({mode} scaling): "
        f"{current} -> {', '.join(str(value) for value in checked) or 'unchanged'} "
        f"-> {restore_density}; compositor PID {pids_final[0]} unchanged"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB device serial")
    parser.add_argument("--package", default="org.randomcoder.udroid.dev")
    parser.add_argument("--timeout", type=float, default=10.0)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("resize", help="Exercise same-surface Wayland resize and restore")
    sub.add_parser("density", help="Exercise Android density -> Wayland output scale changes")
    args = parser.parse_args()
    try:
        if args.command == "resize":
            probe_resize(args.package, args.serial, args.timeout)
        elif args.command == "density":
            probe_density(args.package, args.serial, args.timeout)
    except Exception as error:
        print(f"Wayland probe failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
