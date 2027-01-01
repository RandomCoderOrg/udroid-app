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
    result = subprocess.run(command + args, capture_output=True, text=True)
    if check and result.returncode:
        raise RuntimeError((result.stderr or result.stdout).strip())
    return result


def parse_physical_size(text):
    match = re.search(r"Physical size:\s*(\d+)x(\d+)", text)
    return (int(match.group(1)), int(match.group(2))) if match else None


def parse_override_size(text):
    match = re.search(r"Override size:\s*(\d+)x(\d+)", text)
    return (int(match.group(1)), int(match.group(2))) if match else None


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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB device serial")
    parser.add_argument("--package", default="org.randomcoder.udroid.dev")
    parser.add_argument("--timeout", type=float, default=10.0)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("resize", help="Exercise same-surface Wayland resize and restore")
    args = parser.parse_args()
    try:
        if args.command == "resize":
            probe_resize(args.package, args.serial, args.timeout)
    except Exception as error:
        print(f"Wayland probe failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
