#!/usr/bin/env python3
"""Device regression probe for the standalone zero-copy AHB Wayland presenter.

The dev Activity renders a deterministic source pattern into an
AHardwareBuffer, imports it through an EGLImage into GLES, composites it with
the requested fractional scale/output transform, and presents it through an
EGLSurface. This script checks geometry with Android screencap and verifies
that the native hot path reports zero CPU copies.
"""

from __future__ import annotations

import argparse
import math
import re
import struct
import subprocess
import sys
import time

ACTIVITY = (
    "org.randomcoder.udroid.zerocopy.ZeroCopyPresenterProbeActivity"
)
CONFIG_RE = re.compile(
    r"configured output=(\d+)x(\d+) source=(\d+)x(\d+) "
    r"logical=(\d+)x(\d+) scale=([0-9.]+) transform=(\d+) stride=(\d+)"
)
EXPECTED_CORNERS = {
    0: {
        "TL": (255, 0, 0),
        "TR": (0, 255, 0),
        "BL": (0, 0, 255),
        "BR": (255, 255, 0),
    },
    1: {
        "TL": (0, 0, 255),
        "TR": (255, 0, 0),
        "BL": (255, 255, 0),
        "BR": (0, 255, 0),
    },
    2: {
        "TL": (255, 255, 0),
        "TR": (0, 0, 255),
        "BL": (0, 255, 0),
        "BR": (255, 0, 0),
    },
    3: {
        "TL": (0, 255, 0),
        "TR": (255, 255, 0),
        "BL": (255, 0, 0),
        "BR": (0, 0, 255),
    },
}
CENTER_COLOR = (255, 0, 255)
ZERO_COPY_COUNTERS = (
    "zeroCopy=true",
    "cpuCopyBytes=0",
    "anativeWindowLocks=0",
    "glTexSubImage2DCalls=0",
    "dmaBufSyncCalls=0",
    "ahbLockCalls=0",
)


def adb(serial: str, *args: str, check: bool = True) -> bytes:
    command = ["adb"]
    if serial:
        command += ["-s", serial]
    command += list(args)
    result = subprocess.run(command, capture_output=True)
    if check and result.returncode != 0:
        raise RuntimeError(
            f"{' '.join(command)} failed ({result.returncode}): "
            f"{result.stderr.decode('utf-8', 'replace')}"
        )
    return result.stdout


def adb_text(serial: str, *args: str, check: bool = True) -> str:
    return adb(serial, *args, check=check).decode("utf-8", "replace")


def raw_screen(serial: str) -> tuple[int, int, bytes]:
    raw = adb(serial, "exec-out", "screencap")
    if len(raw) < 16:
        raise RuntimeError(f"screencap returned only {len(raw)} bytes")
    width, height, _format = struct.unpack("<III", raw[:12])
    pixel_bytes = width * height * 4
    if len(raw) < 16 + pixel_bytes:
        raise RuntimeError(
            f"screencap truncated: {width}x{height} needs {pixel_bytes} pixel bytes, "
            f"got {len(raw) - 16}"
        )
    return width, height, raw[16 : 16 + pixel_bytes]


def pixel_at(data: bytes, width: int, x: int, y: int) -> tuple[int, int, int]:
    offset = (y * width + x) * 4
    return tuple(data[offset : offset + 3])


def color_close(
    actual: tuple[int, int, int],
    expected: tuple[int, int, int],
    tolerance: int = 24,
) -> bool:
    return all(abs(a - b) <= tolerance for a, b in zip(actual, expected))


def expected_geometry(
    output_width: int, output_height: int, scale: float, transform: int
) -> tuple[int, int, int, int]:
    transposed = transform in (1, 3)
    source_width = output_height if transposed else output_width
    source_height = output_width if transposed else output_height
    logical_width = max(1, int(math.floor(source_width / scale)))
    logical_height = max(1, int(math.floor(source_height / scale)))
    return source_width, source_height, logical_width, logical_height


def log_pid(line: str) -> int | None:
    match = re.search(r"\(\s*(\d+)\):", line)
    return int(match.group(1)) if match else None


def probe_config(
    serial: str,
    package: str,
    scale: float,
    transform: int,
    timeout: float,
    external: bool = False,
) -> str:
    adb(serial, "shell", "am", "force-stop", package)
    adb(serial, "logcat", "-c")
    launch = [
        "shell",
        "am",
        "start",
        "-n",
        f"{package}/{ACTIVITY}",
        "--ef",
        "scale",
        f"{scale}",
        "--ei",
        "transform",
        str(transform),
        "--ez",
        "overlay",
        "false",
    ]
    if external:
        launch += ["--ez", "externalProducer", "true"]
    result = adb_text(serial, *launch)
    if "Error" in result or "Exception" in result:
        raise RuntimeError(f"Activity launch failed: {result.strip()}")

    deadline = time.monotonic() + timeout
    config_line = None
    frame_line = None
    reuse_line = None
    producer_line = None
    while time.monotonic() < deadline:
        logcat = adb_text(serial, "logcat", "-d", "-v", "time")
        for line in logcat.splitlines():
            if "I/uDroid-ZeroCopy(" in line:
                if "configured output=" in line:
                    config_line = line
                if "zeroCopy=true" in line and "frame=" in line:
                    frame_line = line
                if "transport reuseReady " in line:
                    reuse_line = line
            elif "I/uDroid-ZeroCopyProducer(" in line:
                if "zeroCopy=true" in line and "frame=2 " in line:
                    producer_line = line
        ready = config_line and frame_line
        if external:
            ready = ready and reuse_line and producer_line
        if ready:
            break
        time.sleep(0.2)
    if not config_line:
        raise RuntimeError("native probe did not log a configured output line")
    if not frame_line:
        raise RuntimeError("native probe did not present a zero-copy frame")
    if external and (not reuse_line or not producer_line):
        raise RuntimeError(
            "external AHB transport did not complete an acquire/release/reuse cycle"
        )

    config = CONFIG_RE.search(config_line)
    if not config:
        raise RuntimeError(f"could not parse config line: {config_line}")
    output_width, output_height = int(config.group(1)), int(config.group(2))
    source_width, source_height = int(config.group(3)), int(config.group(4))
    logical_width, logical_height = int(config.group(5)), int(config.group(6))
    reported_scale = float(config.group(7))
    reported_transform = int(config.group(8))
    expected = expected_geometry(output_width, output_height, scale, transform)
    actual = (source_width, source_height, logical_width, logical_height)
    if abs(reported_scale - scale) > 0.001:
        raise RuntimeError(f"reported scale {reported_scale} != {scale}")
    if reported_transform != transform:
        raise RuntimeError(
            f"reported transform {reported_transform} != {transform}"
        )
    if actual != expected:
        raise RuntimeError(f"geometry {actual} != expected {expected}")
    for counter in ZERO_COPY_COUNTERS:
        if counter not in frame_line:
            raise RuntimeError(f"frame line missing {counter}: {frame_line}")
    if external:
        if "transport=external" not in frame_line:
            raise RuntimeError(f"presenter did not use external transport: {frame_line}")
        grid = re.search(r"peerUid=(\d+)", frame_line)
        if not grid:
            raise RuntimeError(f"presenter frame line missing peerUid: {frame_line}")
        for counter in ZERO_COPY_COUNTERS:
            if counter not in producer_line:
                raise RuntimeError(
                    f"producer line missing {counter}: {producer_line}"
                )
        producer_uid = re.search(r"uid=(\d+)", producer_line)
        if not producer_uid or producer_uid.group(1) != grid.group(1):
            raise RuntimeError(
                f"producer uid {producer_uid.group(1) if producer_uid else None} "
                f"!= presenter peer uid {grid.group(1)}"
            )
        presenter_pid = log_pid(frame_line)
        producer_pid = log_pid(producer_line)
        if presenter_pid is None or producer_pid is None or presenter_pid == producer_pid:
            raise RuntimeError(
                f"producer is not a separate process: presenter={presenter_pid} "
                f"producer={producer_pid}"
            )

    width, height, pixels = raw_screen(serial)
    if (width, height) != (output_width, output_height):
        raise RuntimeError(
            f"screencap {width}x{height} != native output {output_width}x{output_height}"
        )
    sample_points = {
        "TL": (int(width * 0.05), int(height * 0.05)),
        "TR": (int(width * 0.95), int(height * 0.05)),
        "BL": (int(width * 0.05), int(height * 0.95)),
        "BR": (int(width * 0.95), int(height * 0.95)),
        "CENTER": (width // 2, height // 2),
    }
    colors = {
        name: pixel_at(pixels, width, x, y)
        for name, (x, y) in sample_points.items()
    }
    for corner, expected_color in EXPECTED_CORNERS[transform].items():
        if not color_close(colors[corner], expected_color):
            raise RuntimeError(
                f"scale={scale} transform={transform} {corner} "
                f"color {colors[corner]} != {expected_color}"
            )
    if not color_close(colors["CENTER"], CENTER_COLOR):
        raise RuntimeError(
            f"scale={scale} transform={transform} center "
            f"color {colors['CENTER']} != {CENTER_COLOR}"
        )
    return (
        f"scale={scale:g} transform={transform} output={width}x{height} "
        f"source={source_width}x{source_height} "
        f"logical={logical_width}x{logical_height} zero-copy=ok"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default="", help="adb device serial")
    parser.add_argument(
        "--package", default="org.randomcoder.udroid.dev", help="dev package id"
    )
    parser.add_argument(
        "--scales", default="1,1.875,2.625", help="comma-separated fractional scales"
    )
    parser.add_argument(
        "--transforms",
        default="0,1,2,3",
        help="comma-separated output transforms",
    )
    parser.add_argument("--timeout", type=float, default=6.0)
    parser.add_argument(
        "--external",
        action="store_true",
        help="run the producer in the separate app process over same-UID AHB socket transport",
    )
    args = parser.parse_args()
    scales = [float(value) for value in args.scales.split(",") if value]
    transforms = [int(value) for value in args.transforms.split(",") if value]
    failures = 0
    for scale in scales:
        for transform in transforms:
            try:
                print(
                    probe_config(
                        args.serial,
                        args.package,
                        scale,
                        transform,
                        args.timeout,
                        args.external,
                    )
                )
            except Exception as error:  # noqa: BLE001 - CLI reports probe failure
                failures += 1
                print(
                    f"FAIL scale={scale:g} transform={transform}: {error}",
                    file=sys.stderr,
                )
    if failures:
        print(f"zero-copy probe failed: {failures} configuration(s)", file=sys.stderr)
        return 1
    transport = "external same-UID AHB socket" if args.external else "in-process AHB"
    print(
        f"Wayland zero-copy presenter probe passed "
        f"({len(scales) * len(transforms)} configurations; {transport}; "
        f"zero CPU copies)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
