#!/usr/bin/env python3
"""Package staged per-ABI runtime files into deterministic downloadable zips."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import sys
import zipfile

ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
ZIP_DATE = (2020, 1, 1, 0, 0, 0)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def is_executable(relative: str, abi: str) -> bool:
    prefix = f"runtime/{abi}/"
    if not relative.startswith(prefix):
        return False
    rest = relative[len(prefix):]
    if rest in ("proot", "tar", "runtime_probe"):
        return True
    if rest.startswith("jni/") and rest.endswith(".so"):
        return True
    parts = rest.split("/")
    return len(parts) > 1 and parts[-2] in ("bin", "libexec")


def verify_nested_manifests(root: Path) -> None:
    for manifest_file in sorted(root.glob("*/MANIFEST.properties")):
        bundle_root = manifest_file.parent
        for line in manifest_file.read_text(encoding="utf-8").splitlines():
            if "=" not in line:
                continue
            key, value = line.split("=", 1)
            if not key.endswith(".sha256"):
                continue
            relative = key[: -len(".sha256")]
            if not relative or relative.startswith("/") or ".." in relative.split("/"):
                raise SystemExit(f"unsafe entry in {manifest_file}: {relative!r}")
            artifact = bundle_root / relative
            if not artifact.is_file():
                raise SystemExit(f"{manifest_file} references missing {relative}")
            actual = sha256_file(artifact)
            if actual != value:
                raise SystemExit(
                    f"{manifest_file} digest mismatch for {relative}: "
                    f"expected {value}, got {actual}"
                )


def require_files(stage: Path, abi: str) -> None:
    root = stage / "runtime" / abi
    required = [
        "proot",
        "tar",
        "runtime_probe",
        "pulseaudio-runtime.zip",
        "jni/libXlorie.so",
        "xkb/rules/evdev",
    ]
    if abi == "arm64-v8a":
        required.extend(
            [
                "proot-sphal/MANIFEST.properties",
                "venus-mesa/MANIFEST.properties",
                "virgl-host/MANIFEST.properties",
                "virgl-angle-vulkan/MANIFEST.properties",
            ]
        )
    missing = [rel for rel in required if not (root / rel).is_file()]
    if missing:
        raise SystemExit(f"runtime stage {abi} is missing: {', '.join(missing)}")
    verify_nested_manifests(root)


def collect_entries(stage: Path, abi: str) -> list[dict[str, object]]:
    root = stage / "runtime" / abi
    files = sorted(
        (path for path in root.rglob("*") if path.is_file()),
        key=lambda path: path.relative_to(stage).as_posix(),
    )
    entries = []
    for path in files:
        relative = path.relative_to(stage).as_posix()
        entries.append(
            {
                "path": relative,
                "sha256": sha256_file(path),
                "size": path.stat().st_size,
                "executable": is_executable(relative, abi),
            }
        )
    notice = stage / "THIRD_PARTY_NOTICES.md"
    if notice.is_file():
        relative = notice.relative_to(stage).as_posix()
        entries.append(
            {
                "path": relative,
                "sha256": sha256_file(notice),
                "size": notice.stat().st_size,
                "executable": False,
            }
        )
    entries.sort(key=lambda entry: str(entry["path"]))
    return entries


def build_abi(stage: Path, output: Path, abi: str) -> dict[str, object]:
    require_files(stage, abi)
    entries = collect_entries(stage, abi)
    version_input = json.dumps(
        {"format": 1, "abi": abi, "entries": entries},
        sort_keys=True,
        separators=(",", ":"),
    ).encode("utf-8")
    version = sha256_bytes(version_input)[:16]
    manifest = {
        "format": 1,
        "abi": abi,
        "version": version,
        "entries": entries,
    }
    manifest_bytes = (
        json.dumps(manifest, sort_keys=True, separators=(",", ":")) + "\n"
    ).encode("utf-8")
    destination = output / f"udroid-runtime-{version}-{abi}.zip"
    staging = destination.with_suffix(destination.suffix + ".tmp")
    if staging.exists():
        staging.unlink()
    with zipfile.ZipFile(staging, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        info = zipfile.ZipInfo("PACK_MANIFEST.json", date_time=ZIP_DATE)
        info.compress_type = zipfile.ZIP_DEFLATED
        info.create_system = 3
        info.external_attr = 0o100644 << 16
        archive.writestr(info, manifest_bytes, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
        for entry in entries:
            path = stage / str(entry["path"])
            info = zipfile.ZipInfo(str(entry["path"]), date_time=ZIP_DATE)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.create_system = 3
            mode = 0o100755 if entry["executable"] else 0o100644
            info.external_attr = mode << 16
            with path.open("rb") as source:
                with archive.open(info, "w") as target:
                    while True:
                        chunk = source.read(1024 * 1024)
                        if not chunk:
                            break
                        target.write(chunk)
    os.replace(staging, destination)
    return {
        "version": version,
        "file": destination.name,
        "sha256": sha256_file(destination),
        "size": destination.stat().st_size,
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--stage", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    stage: Path = args.stage.resolve()
    output: Path = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    packs = {}
    for abi in ABIS:
        if not (stage / "runtime" / abi).is_dir():
            raise SystemExit(f"missing runtime stage directory for {abi}")
        packs[abi] = build_abi(stage, output, abi)
        print(
            f"{abi}: runtime {packs[abi]['version']} "
            f"({packs[abi]['size']} bytes, sha256 {packs[abi]['sha256']})"
        )
    index = {"format": 1, "packs": packs}
    (output / "runtime-packs.json").write_text(
        json.dumps(index, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
