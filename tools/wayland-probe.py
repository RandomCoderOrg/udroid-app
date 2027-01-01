#!/usr/bin/env python3
"""Run focused Wayland device regression probes against a dev build."""

import argparse
import os
import re
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

GEOMETRY_RE = re.compile(
    r"update_surface window=(?:0x0|null|\(nil\)) size=\d+x\d+ \(geometry\)"
)
OUTPUT_CONFIG_RE = re.compile(
    r"(?:android output|output config): scale=(\d+) densityDpi=(\d+) "
    r"mode=(\d+)x(\d+) logical=(\d+)x(\d+) head=(\d+)x(\d+)mm"
    r"(?: fractional=([0-9.]+))?"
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


def expected_fractional_scale(mode, density_dpi):
    if mode != "mobile":
        return 1.0
    normalized = max(1, int(density_dpi))
    return max(1.0, min(4.0, normalized / 160.0))


def expected_logical_size(mode, pixels, density_dpi):
    if mode != "mobile":
        return pixels
    normalized = max(1, int(density_dpi))
    return max(1, (pixels * 160) // normalized)


def parse_output_configs(text):
    configs = []
    for match in OUTPUT_CONFIG_RE.finditer(text):
        values = tuple(match.groups())
        fractional = float(values[8]) if values[8] is not None else None
        configs.append(
            {
                "scale": int(values[0]),
                "density": int(values[1]),
                "mode_width": int(values[2]),
                "mode_height": int(values[3]),
                "logical_width": int(values[4]),
                "logical_height": int(values[5]),
                "head_width_mm": int(values[6]),
                "head_height_mm": int(values[7]),
                "fractional": fractional,
            }
        )
    return configs


def validate_output_config(config, density_dpi, mode="mobile"):
    violations = []
    expected_scale, expected_density = expected_output_profile(mode, density_dpi)
    expected_fractional = expected_fractional_scale(mode, density_dpi)
    if config["density"] != expected_density:
        violations.append(
            f"densityDpi {config['density']} != {expected_density}"
        )
    if config["scale"] != expected_scale:
        violations.append(
            f"scale {config['scale']} != {expected_scale}"
        )
    if config.get("fractional") is None:
        violations.append("missing fractional scale")
    elif abs(config["fractional"] - expected_fractional) > 0.001:
        violations.append(
            f"fractional {config['fractional']} != {expected_fractional}"
        )
    for axis in ("width", "height"):
        mode_pixels = config[f"mode_{axis}"]
        logical = config[f"logical_{axis}"]
        expected_logical = expected_logical_size(mode, mode_pixels, density_dpi)
        if logical != expected_logical:
            violations.append(
                f"logical {axis} {logical} != {expected_logical}"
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


import re
import shlex

PROBE_ACTION = "org.randomcoder.udroid.action.WAYLAND_PROBE"
PROBE_LOG_REMOTE = "files/runtime/wayland/wayland-probe.log"
PROBE_STOP_REMOTE = "files/runtime/wayland/wayland-probe.stop"
PROBE_RUNNER_REMOTE = "cache/wayland-probe-run.sh"
PROBE_CLIENT_GUEST = "/root/udroid-wayland-probe"
PROBE_CLIPBOARD_REMOTE = "cache/wayland-probe-clipboard.txt"
PROBE_UI_REMOTE = "/sdcard/udroid-wayland-probe-ui.xml"
PROBE_GUEST_CLIPBOARD_TEXT = "udroid-guest-clipboard"
PROBE_HOST_CLIPBOARD_TEXT = "probe-host-clipboard"
PROBE_HOST_DRAG_TEXT = "probe-host-drag"
PROBE_IME_TEXT = "probe-ime-text"
COORD_TOLERANCE = 3.0
SWIPE_TOLERANCE = 15.0
CLIENT_LOG_RE = re.compile(r"logical=(\d+)x(\d+) scale=(\d+) buffer=(\d+)x(\d+)")
OUTPUT_GEOMETRY_RE = re.compile(r"width_mm=(\d+) height_mm=(\d+)")
OUTPUT_TRANSFORM_RE = re.compile(r"output_geometry .*transform=(\d+)")
OUTPUT_SCALE_RE = re.compile(r"output_scale factor=(\d+)")
FRACTIONAL_PREFERRED_RE = re.compile(r"fractional_preferred scale=(\d+)")
CLIENT_OUTPUT_MODE_RE = re.compile(r"output_mode flags=(\d+) width=(\d+) height=(\d+)")
POINTER_POS_RE = re.compile(r"pointer_(?:enter|motion)\b.*?x=(-?[\d.]+) y=(-?[\d.]+)")
TOUCH_DOWN_RE = re.compile(r"touch_down\b.*?id=(-?\d+) x=(-?[\d.]+) y=(-?[\d.]+)")
TOUCH_MOTION_RE = re.compile(r"touch_motion\b.*?id=(-?\d+) x=(-?[\d.]+) y=(-?[\d.]+)")
DRAG_ENTER_RE = re.compile(r"drag_enter\b.*?x=(-?[\d.]+) y=(-?[\d.]+)")
DRAG_MOTION_RE = re.compile(r"drag_motion\b.*?x=(-?[\d.]+) y=(-?[\d.]+)")
VALUE_RE_CACHE = {}


def value_re(key):
    if key not in VALUE_RE_CACHE:
        VALUE_RE_CACHE[key] = re.compile(rf"\b{re.escape(key)}=([^\n]*)")
    return VALUE_RE_CACHE[key]


def adb_raw(args, *, serial=None, input_bytes=None):
    command = [os.environ.get("ADB", "adb")]
    if serial:
        command += ["-s", serial]
    result = subprocess.run(command + args, input=input_bytes, capture_output=True)
    if result.returncode:
        raise RuntimeError(
            (result.stderr or result.stdout or b"").decode("utf-8", errors="replace").strip()
        )
    return result


def adb_error_tolerant(args, *, serial=None, input_bytes=None):
    command = [os.environ.get("ADB", "adb")]
    if serial:
        command += ["-s", serial]
    return subprocess.run(command + args, input=input_bytes, capture_output=True)


def run_as_script(package, serial, script, *, input_bytes=None, check=True):
    cmd = ["shell", f"run-as {package} sh -c {shlex.quote(script)}"]
    if check:
        result = adb_raw(cmd, serial=serial, input_bytes=input_bytes)
        return result.stdout.decode("utf-8", errors="replace")
    result = adb_error_tolerant(cmd, serial=serial, input_bytes=input_bytes)
    return result.stdout.decode("utf-8", errors="replace")


def run_as_write(package, serial, remote_path, data):
    run_as_script(package, serial, f"cat > {shlex.quote(remote_path)}", input_bytes=data)


def probe_broadcast(package, serial, op, **extras):
    parts = [
        "am",
        "broadcast",
        "-a",
        shlex.quote(PROBE_ACTION),
        "-p",
        shlex.quote(package),
        "--es",
        "op",
        shlex.quote(op),
    ]
    for key, value in extras.items():
        parts += ["--es", shlex.quote(key), shlex.quote(str(value))]
    result = adb(["shell", " ".join(parts)], serial=serial, check=False)
    combined = (result.stdout or "") + (result.stderr or "")
    if "Broadcast completed" not in combined:
        raise RuntimeError(f"probe broadcast {op} failed: {combined.strip()}")


def read_prefs_xml(package, serial, name):
    return adb(
        ["shell", f"run-as {package} sh -c {shlex.quote('cat shared_prefs/' + name + '.xml')}"],
        serial=serial,
        check=False,
    ).stdout


def parse_active_rootfs(xml_text):
    match = re.search(r'<string name="rootfs-name">([^<]+)</string>', xml_text or "")
    return match.group(1) if match else None


def parse_output_metadata(text):
    meta = {}
    geometry = OUTPUT_GEOMETRY_RE.search(text)
    scale = OUTPUT_SCALE_RE.search(text)
    transform = None
    for match in OUTPUT_TRANSFORM_RE.finditer(text):
        transform = match
    mode = None
    for match in CLIENT_OUTPUT_MODE_RE.finditer(text):
        if int(match.group(1)) & 1:  # WL_OUTPUT_MODE_CURRENT
            mode = match
    render = None
    for match in CLIENT_LOG_RE.finditer(text):
        render = match
    fractional = None
    for match in FRACTIONAL_PREFERRED_RE.finditer(text):
        fractional = match
    if geometry:
        meta["head_width_mm"] = int(geometry.group(1))
        meta["head_height_mm"] = int(geometry.group(2))
    if scale:
        meta["scale"] = int(scale.group(1))
    if mode:
        meta["mode_width"] = int(mode.group(2))
        meta["mode_height"] = int(mode.group(3))
    if render:
        meta["logical_width"] = int(render.group(1))
        meta["logical_height"] = int(render.group(2))
        meta["render_scale"] = int(render.group(3))
        meta["buffer_width"] = int(render.group(4))
        meta["buffer_height"] = int(render.group(5))
    if fractional:
        meta["fractional_preferred"] = int(fractional.group(1))
    if transform:
        meta["transform"] = int(transform.group(1))
    return meta


def validate_client_output(meta, mode, density_dpi, expected_transform=0):
    violations = []
    expected_scale, _ = expected_output_profile(mode, density_dpi)
    expected_fractional = expected_fractional_scale(mode, density_dpi)
    required = (
        "scale",
        "head_width_mm",
        "head_height_mm",
        "mode_width",
        "mode_height",
        "logical_width",
        "logical_height",
        "render_scale",
        "buffer_width",
        "buffer_height",
        "fractional_preferred",
        "transform",
    )
    missing = [key for key in required if key not in meta]
    if missing:
        return [f"missing client output metadata: {', '.join(missing)}"]
    if meta["scale"] != expected_scale:
        violations.append(f"wl_output.scale {meta['scale']} != {expected_scale}")
    if meta["render_scale"] != expected_scale:
        violations.append(f"render scale {meta['render_scale']} != {expected_scale}")
    if meta["transform"] != expected_transform:
        violations.append(
            f"wl_output.transform {meta['transform']} != {expected_transform}"
        )
    expected_preferred = int(expected_fractional * 120.0 + 0.5)
    if abs(meta["fractional_preferred"] - expected_preferred) > 1:
        violations.append(
            f"fractional preferred {meta['fractional_preferred']} != {expected_preferred}"
        )
    scale = max(1, meta["scale"])
    transposed = meta["transform"] in (1, 3)
    logical_axes = {
        "width": "mode_height" if transposed else "mode_width",
        "height": "mode_width" if transposed else "mode_height",
    }
    for axis in ("width", "height"):
        mode_pixels = meta[f"mode_{axis}"]
        source_pixels = meta[logical_axes[axis]]
        logical = meta[f"logical_{axis}"]
        expected_logical = expected_logical_size(mode, source_pixels, density_dpi)
        if logical != expected_logical:
            violations.append(
                f"client logical {axis} {logical} != {expected_logical}"
            )
        if meta[f"buffer_{axis}"] != logical * scale:
            violations.append(
                f"client buffer {axis} {meta[f'buffer_{axis}']} != {logical}*{scale}"
            )
        expected_mm = (
            0
            if mode == "desktop"
            else expected_mm_for_pixels(source_pixels, density_dpi)
        )
        actual_mm = meta[f"head_{axis}_mm"]
        if actual_mm != expected_mm:
            violations.append(
                f"client head {axis} {actual_mm}mm != {expected_mm}mm"
            )
    return violations


def current_display_rotation(serial):
    output = adb(
        ["shell", "dumpsys", "input"],
        serial=serial,
        check=False,
    ).stdout
    match = re.search(r"Viewport INTERNAL:.*?orientation=(\d+)", output or "")
    return int(match.group(1)) if match else 0


def pointer_positions(text):
    return [(float(m.group(1)), float(m.group(2))) for m in POINTER_POS_RE.finditer(text)]


def touch_events(text):
    events = []
    for kind, regex in (("down", TOUCH_DOWN_RE), ("motion", TOUCH_MOTION_RE)):
        for match in regex.finditer(text):
            events.append(
                (
                    match.start(),
                    kind,
                    int(match.group(1)),
                    float(match.group(2)),
                    float(match.group(3)),
                )
            )
    events.sort(key=lambda item: item[0])
    return events


def drag_enter_position(text):
    match = DRAG_ENTER_RE.search(text)
    return (float(match.group(1)), float(match.group(2))) if match else None


def last_drag_motion(text):
    matches = list(DRAG_MOTION_RE.finditer(text))
    if not matches:
        return None
    match = matches[-1]
    return (float(match.group(1)), float(match.group(2)))


def parse_android_clipboard_output(text):
    values = {"plain": "", "html": "", "uri": ""}
    for line in (text or "").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            if key in values:
                values[key] = value
    return values


def read_android_clipboard(package, serial):
    run_as_script(package, serial, f"rm -f {PROBE_CLIPBOARD_REMOTE}", check=False)
    probe_broadcast(package, serial, "clipboard_get")
    deadline = time.monotonic() + 1.5
    while time.monotonic() < deadline:
        result = adb(
            ["exec-out", "run-as", package, "cat", PROBE_CLIPBOARD_REMOTE],
            serial=serial,
            check=False,
        )
        if result.returncode == 0:
            return parse_android_clipboard_output(result.stdout)
        time.sleep(0.1)
    raise RuntimeError("could not read Android clipboard probe file")


def read_probe_log(package, serial):
    result = adb(
        ["exec-out", "run-as", package, "cat", PROBE_LOG_REMOTE],
        serial=serial,
        check=False,
    )
    return result.stdout if result.returncode == 0 else ""


def wait_for_probe_log(package, serial, predicate, timeout, start=0, detail=""):
    deadline = time.monotonic() + timeout
    text = ""
    while time.monotonic() < deadline:
        text = read_probe_log(package, serial)
        segment = text[start:]
        if predicate(segment):
            return text
        time.sleep(0.15)
    segment = text[start:]
    raise RuntimeError(
        f"timed out waiting for {detail or 'probe client log'}: {segment[-500:]}"
    )


def dump_ui(package, serial):
    adb(
        ["shell", f"uiautomator dump {PROBE_UI_REMOTE} >/dev/null 2>&1"],
        serial=serial,
        check=False,
    )
    result = adb(["exec-out", "cat", PROBE_UI_REMOTE], serial=serial, check=False)
    return result.stdout or ""


def find_text_center(xml_text, texts):
    try:
        root = ET.fromstring(xml_text)
    except ET.ParseError:
        return None
    for node in root.iter("node"):
        if node.attrib.get("text") in texts:
            match = re.fullmatch(
                r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",
                node.attrib.get("bounds", ""),
            )
            if match:
                left, top, right, bottom = map(int, match.groups())
                return ((left + right) // 2, (top + bottom) // 2, node.attrib.get("text"))
    return None


def click_ui_text(package, serial, texts, timeout=3.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        center = find_text_center(dump_ui(package, serial), texts)
        if center:
            x, y, _ = center
            adb(["shell", "input", "tap", str(x), str(y)], serial=serial)
            time.sleep(0.35)
            return True
        time.sleep(0.2)
    raise RuntimeError(f"UI text not found: {texts}")


def ensure_touch_mode(package, serial, target):
    modes = ("Touch", "Trackpad", "Screen")
    for _ in range(4):
        center = find_text_center(dump_ui(package, serial), modes)
        if not center:
            raise RuntimeError("Wayland preview touch mode button not found")
        if center[2] == target:
            return
        adb(
            ["shell", "input", "tap", str(center[0]), str(center[1])],
            serial=serial,
        )
        time.sleep(0.4)
    raise RuntimeError(f"could not switch Wayland touch mode to {target}")


def ensure_probe_runner(package, serial, rootfs):
    if not re.fullmatch(r"[A-Za-z0-9._-]+", rootfs or ""):
        raise RuntimeError(f"invalid rootfs name: {rootfs}")
    script = f"""#!/system/bin/sh
set -e
PKG={package}
DATA=/data/user/0/$PKG
ROOTFS=$DATA/files/rootfs/{rootfs}
PROOT=$DATA/files/runtime/proot-5.1.107.101-4-arm64-v8a/proot
APK=$(pm path $PKG 2>/dev/null | head -1 | sed 's/^package://')
PROOT_LOADER=${{APK%/base.apk}}/lib/arm64/libproot-loader.so
export PROOT_LOADER
export PROOT_TMP_DIR=$DATA/cache/proot
export PROOT_SHM_HELPER_LAUNCHER=/system/bin/linker64
export PROOT_SHM_HELPER_EXECUTABLE=$PROOT
export TMPDIR=$DATA/cache/proot
mkdir -p "$PROOT_TMP_DIR"
exec /system/bin/linker64 "$PROOT" \\
  --link2symlink --kill-on-exit --root-id \\
  --rootfs="$ROOTFS" \\
  -b /system -b /apex -b /dev -b /proc -b /sys -b /linkerconfig/ld.config.txt \\
  -b "$DATA/files/audio/transport:/tmp/.udroid-pulse" \\
  -b "$DATA/files/runtime/wayland:/tmp/udroid-wayland" \\
  --cwd=/root \\
  /usr/bin/env -i HOME=/root USER=root LOGNAME=root SHELL=/bin/sh LANG=C.UTF-8 \\
  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \\
  TERM=xterm-256color COLORTERM=truecolor \\
  XDG_RUNTIME_DIR=/tmp/udroid-wayland WAYLAND_DISPLAY=wayland-0 \\
  XDG_SESSION_TYPE=wayland GDK_BACKEND=wayland QT_QPA_PLATFORM=wayland \\
  ELECTRON_OZONE_PLATFORM_HINT=wayland XDG_CURRENT_DESKTOP=UDROID \\
  PULSE_SERVER=tcp:127.0.0.1:4713 PULSE_COOKIE=/tmp/.udroid-pulse/cookie \\
  "$@"
"""
    run_as_write(
        package,
        serial,
        PROBE_RUNNER_REMOTE,
        script.encode("utf-8"),
    )
    run_as_script(package, serial, f"chmod +x {PROBE_RUNNER_REMOTE}")


def deploy_probe_client(package, serial, rootfs, client_path):
    if not os.path.isfile(client_path):
        raise RuntimeError(
            f"guest probe client not found at {client_path}; "
            "build it with tools/build-wayland-probe-client.sh"
        )
    ensure_probe_runner(package, serial, rootfs)
    guest_path = f"files/rootfs/{rootfs}{PROBE_CLIENT_GUEST}"
    with open(client_path, "rb") as handle:
        binary = handle.read()
    run_as_write(package, serial, guest_path, binary)
    run_as_script(package, serial, f"chmod +x {shlex.quote(guest_path)}")


def launch_probe_client(package, serial, extra_args=()):
    run_as_script(
        package,
        serial,
        f"rm -f {PROBE_LOG_REMOTE} {PROBE_STOP_REMOTE}",
    )
    guest_cmd = " ".join(shlex.quote(arg) for arg in (PROBE_CLIENT_GUEST, *extra_args))
    script = (
        f"exec {PROBE_RUNNER_REMOTE} {guest_cmd}"
    )
    proc = subprocess.Popen(
        [
            os.environ.get("ADB", "adb"),
            *(["-s", serial] if serial else []),
            "shell",
            f"run-as {package} sh -c {shlex.quote(script)}",
        ],
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    try:
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "ready protocol_probe=1" in text,
            timeout=10.0,
            detail="guest probe client ready",
        )
    except Exception:
        run_as_script(package, serial, f"touch {PROBE_STOP_REMOTE}", check=False)
        try:
            proc.wait(timeout=2)
        except Exception:
            proc.kill()
        raise
    return proc, log


def stop_probe_client(package, serial, proc, timeout=4.0):
    run_as_script(package, serial, f"touch {PROBE_STOP_REMOTE}", check=False)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            break
        time.sleep(0.1)
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=2)
        except Exception:
            proc.kill()
    run_as_script(package, serial, f"rm -f {PROBE_STOP_REMOTE}", check=False)


def read_probe_logcat(serial):
    return adb(["logcat", "-d", "-v", "time"], serial=serial, check=False).stdout


def assert_close(label, actual, expected, tolerance=COORD_TOLERANCE):
    dx = abs(actual[0] - expected[0])
    dy = abs(actual[1] - expected[1])
    if dx > tolerance or dy > tolerance:
        raise RuntimeError(
            f"{label}: expected near ({expected[0]:.1f}, {expected[1]:.1f}), "
            f"got ({actual[0]:.1f}, {actual[1]:.1f})"
        )


def probe_protocol(package, serial, timeout, rootfs, client_path):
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
            "Wayland preview must be the foreground activity before running the protocol probe."
        )
    if not rootfs:
        rootfs = parse_active_rootfs(
            read_prefs_xml(package, serial, "runtime-supervisor-state")
        )
    if not rootfs:
        raise RuntimeError("could not determine active rootfs; pass --rootfs")
    rootfs_dir_check = run_as_script(
        package,
        serial,
        f"test -d files/rootfs/{shlex.quote(rootfs)} && echo ok || true",
        check=False,
    )
    if "ok" not in rootfs_dir_check:
        raise RuntimeError(f"guest rootfs not found: {rootfs}")
    mode = read_output_mode(package, serial)
    wm_density = adb(["shell", "wm", "density"], serial=serial).stdout
    physical_density = parse_physical_density(wm_density)
    if not physical_density:
        raise RuntimeError(f"Could not parse wm density output: {wm_density.strip()}")
    density = parse_override_density(wm_density) or physical_density
    fractional_scale = expected_fractional_scale(mode, density)
    expected_transform = current_display_rotation(serial)
    deploy_probe_client(package, serial, rootfs, client_path)
    probe_broadcast(package, serial, "hide_keyboard")
    time.sleep(0.5)
    original_clipboard = read_android_clipboard(package, serial)
    probe_broadcast(package, serial, "clipboard_set", text="probe-sentinel-clipboard")
    adb(["logcat", "-c"], serial=serial, check=False)
    proc = None
    try:
        proc, log = launch_probe_client(package, serial, ("--lifetime", "30"))
        probe_broadcast(package, serial, "hide_keyboard")
        time.sleep(0.8)
        log = read_probe_log(package, serial)
        meta = parse_output_metadata(log)
        violations = validate_client_output(
            meta, mode, density, expected_transform
        )
        if violations:
            raise RuntimeError("output metadata failed: " + "; ".join(violations))

        ensure_touch_mode(package, serial, "Touch")
        pointer_tap1 = (140, 180)
        pointer_tap2 = (420, 420)
        base = len(read_probe_log(package, serial))
        adb(["shell", "input", "tap", str(pointer_tap1[0]), str(pointer_tap1[1])], serial=serial)
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "pointer_button" in text and "state=0" in text,
            timeout,
            start=base,
            detail="pointer click 1",
        )
        positions = pointer_positions(log)
        if not positions:
            raise RuntimeError("pointer click 1 produced no pointer coordinates")
        pos1 = positions[-1]
        base = len(log)
        adb(["shell", "input", "tap", str(pointer_tap2[0]), str(pointer_tap2[1])], serial=serial)
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "pointer_button" in text and "state=0" in text,
            timeout,
            start=base,
            detail="pointer click 2",
        )
        positions = pointer_positions(log)
        if len(positions) < 2 and pos1 == positions[-1]:
            raise RuntimeError("pointer click 2 produced no pointer coordinates")
        pos2 = positions[-1]
        assert_close(
            "pointer delta",
            (pos2[0] - pos1[0], pos2[1] - pos1[1]),
            (
                (pointer_tap2[0] - pointer_tap1[0]) / fractional_scale,
                (pointer_tap2[1] - pointer_tap1[1]) / fractional_scale,
            ),
        )

        ensure_touch_mode(package, serial, "Screen")
        touch_tap1 = (140, 220)
        touch_tap2 = (400, 420)
        base = len(read_probe_log(package, serial))
        adb(["shell", "input", "tap", str(touch_tap1[0]), str(touch_tap1[1])], serial=serial)
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "touch_up" in text,
            timeout,
            start=base,
            detail="touch tap 1",
        )
        events = [e for e in touch_events(log[base:]) if e[1] == "down"]
        if not events:
            raise RuntimeError("touch tap 1 produced no touch_down")
        t1 = events[-1][3:5]
        base = len(log)
        adb(["shell", "input", "tap", str(touch_tap2[0]), str(touch_tap2[1])], serial=serial)
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "touch_up" in text,
            timeout,
            start=base,
            detail="touch tap 2",
        )
        events = [e for e in touch_events(log[base:]) if e[1] == "down"]
        if not events:
            raise RuntimeError("touch tap 2 produced no touch_down")
        t2 = events[-1][3:5]
        assert_close(
            "touch delta",
            (t2[0] - t1[0], t2[1] - t1[1]),
            (
                (touch_tap2[0] - touch_tap1[0]) / fractional_scale,
                (touch_tap2[1] - touch_tap1[1]) / fractional_scale,
            ),
        )
        base = len(log)
        swipe_start = (140, 240)
        swipe_end = (400, 420)
        adb(
            [
                "shell",
                "input",
                "swipe",
                str(swipe_start[0]),
                str(swipe_start[1]),
                str(swipe_end[0]),
                str(swipe_end[1]),
                "300",
            ],
            serial=serial,
        )
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "touch_up" in text,
            timeout,
            start=base,
            detail="touch swipe",
        )
        swipe_events = touch_events(log[base:])
        downs = [e for e in swipe_events if e[1] == "down"]
        motions = [e for e in swipe_events if e[1] == "motion"]
        if not downs or len(motions) < 2 or "touch_up" not in log[base:]:
            raise RuntimeError("touch swipe did not produce down/motion/up sequence")
        assert_close(
            "touch swipe delta",
            (motions[-1][3] - downs[-1][3], motions[-1][4] - downs[-1][4]),
            (
                (swipe_end[0] - swipe_start[0]) / fractional_scale,
                (swipe_end[1] - swipe_start[1]) / fractional_scale,
            ),
            tolerance=SWIPE_TOLERANCE,
        )
        ensure_touch_mode(package, serial, "Touch")

        base = len(read_probe_log(package, serial))
        adb(["shell", "input", "keyevent", "KEYCODE_A"], serial=serial)
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "key code=30" in text and "state=0" in text,
            timeout,
            start=base,
            detail="keyboard key",
        )

        base = len(read_probe_log(package, serial))
        probe_broadcast(package, serial, "ime_commit", text=PROBE_IME_TEXT)
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: f"text_input_commit={PROBE_IME_TEXT}" in text,
            timeout,
            start=base,
            detail="IME commit",
        )

        deadline = time.monotonic() + timeout
        android_clipboard = {"plain": "", "html": "", "uri": ""}
        while time.monotonic() < deadline:
            android_clipboard = read_android_clipboard(package, serial)
            if PROBE_GUEST_CLIPBOARD_TEXT in android_clipboard["plain"]:
                break
            time.sleep(0.2)
        if PROBE_GUEST_CLIPBOARD_TEXT not in android_clipboard["plain"]:
            raise RuntimeError(
                "guest clipboard was not synced to Android: "
                f"{android_clipboard}"
            )
        if PROBE_GUEST_CLIPBOARD_TEXT not in android_clipboard["html"]:
            raise RuntimeError(
                "guest HTML clipboard was not synced to Android: "
                f"{android_clipboard}"
            )
        base = len(read_probe_log(package, serial))
        probe_broadcast(package, serial, "clipboard_set", text=PROBE_HOST_CLIPBOARD_TEXT)
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: f"clipboard_text={PROBE_HOST_CLIPBOARD_TEXT}" in text,
            timeout,
            start=base,
            detail="Android clipboard delivery to guest",
        )
        logcat = read_probe_logcat(serial)
        if "cursor_visible=true" not in logcat or "cursor_shape=9" not in logcat:
            raise RuntimeError("cursor visibility/shape events were not bridged to Android")

        drag1 = (180, 220)
        drag2 = (420, 420)
        base = len(read_probe_log(package, serial))
        probe_broadcast(
            package,
            serial,
            "drag_begin",
            mime_types="text/plain;charset=utf-8",
            x=drag1[0],
            y=drag1[1],
        )
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "drag_enter" in text,
            timeout,
            start=base,
            detail="host drag enter",
        )
        enter_pos = drag_enter_position(log[base:])
        if not enter_pos:
            raise RuntimeError("host drag enter had no coordinates")
        assert_close(
            "host drag enter",
            enter_pos,
            (drag1[0] / fractional_scale, drag1[1] / fractional_scale),
        )
        base = len(log)
        probe_broadcast(package, serial, "drag_move", x=drag2[0], y=drag2[1])
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "drag_motion" in text,
            timeout,
            start=base,
            detail="host drag motion",
        )
        motion_pos = last_drag_motion(log[base:])
        if not motion_pos:
            raise RuntimeError("host drag motion had no coordinates")
        assert_close(
            "host drag motion",
            motion_pos,
            (drag2[0] / fractional_scale, drag2[1] / fractional_scale),
        )
        base = len(log)
        probe_broadcast(
            package,
            serial,
            "drag_drop",
            x=drag2[0],
            y=drag2[1],
            text=PROBE_HOST_DRAG_TEXT,
        )
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: f"drag_text={PROBE_HOST_DRAG_TEXT}" in text,
            timeout,
            start=base,
            detail="host drag drop payload",
        )
        final_log = stop_probe_client(package, serial, proc, timeout=timeout)
        proc = None
        logcat = read_probe_logcat(serial)
        if "cursor_visible=false" not in logcat:
            raise RuntimeError("cursor hidden event was not bridged after client exit")

        proc, log = launch_probe_client(package, serial, ("--lifetime", "30", "--drag-source"))
        probe_broadcast(package, serial, "hide_keyboard")
        time.sleep(1.0)
        base = len(read_probe_log(package, serial))
        adb(
            [
                "shell",
                "input",
                "swipe",
                "220",
                "450",
                "420",
                "650",
                "400",
            ],
            serial=serial,
        )
        log = wait_for_probe_log(
            package,
            serial,
            lambda text: "drag_text=udroid-guest-drag" in text,
            timeout,
            start=base,
            detail="guest drag roundtrip",
        )
        logcat = read_probe_logcat(serial)
        if "guest_drag started=true" not in logcat:
            raise RuntimeError("guest-to-Android drag was not started")
        stop_probe_client(package, serial, proc)
        proc = None
    finally:
        if proc is not None:
            try:
                stop_probe_client(package, serial, proc, timeout=2.0)
            except Exception:
                pass
        if original_clipboard.get("plain"):
            try:
                probe_broadcast(package, serial, "clipboard_set", text=original_clipboard["plain"])
            except Exception:
                pass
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
            f"compositor restarted during protocol probe: {pids_before} -> {pids_final}"
        )
    print(
        f"Wayland protocol probe passed ({mode} scaling {fractional_scale:.3f}x): "
        "output/touch/pointer/keyboard/IME/clipboard/cursor/host-drag/guest-drag; "
        f"compositor PID {pids_final[0]} unchanged"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB device serial")
    parser.add_argument("--package", default="org.randomcoder.udroid.dev")
    parser.add_argument("--timeout", type=float, default=10.0)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("resize", help="Exercise same-surface Wayland resize and restore")
    sub.add_parser("density", help="Exercise Android density -> Wayland output scale changes")
    protocol_parser = sub.add_parser(
        "protocol",
        help="Run the guest Wayland protocol probe client",
    )
    protocol_parser.add_argument("--rootfs", help="Guest rootfs directory name")
    protocol_parser.add_argument(
        "--client",
        default=str(
            Path(__file__).resolve().parent.parent
            / "build/wayland-probe-client/udroid-wayland-probe"
        ),
        help="Path to the cross-built guest probe client",
    )
    args = parser.parse_args()
    try:
        if args.command == "resize":
            probe_resize(args.package, args.serial, args.timeout)
        elif args.command == "density":
            probe_density(args.package, args.serial, args.timeout)
        elif args.command == "protocol":
            probe_protocol(
                args.package,
                args.serial,
                args.timeout,
                args.rootfs,
                args.client,
            )
    except Exception as error:
        print(f"Wayland probe failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
