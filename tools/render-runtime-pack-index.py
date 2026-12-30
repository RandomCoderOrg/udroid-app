#!/usr/bin/env python3
"""Render the runtime pack index embedded in the APK from built pack metadata."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import sys

SHA256 = re.compile(r"^[0-9a-f]{64}$")
ABI = re.compile(r"^[a-z0-9_-]+$")
FILE_NAME = re.compile(r"^[A-Za-z0-9._-]+$")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("base_url")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    source = json.loads(args.source.read_text(encoding="utf-8"))
    if source.get("format") != 1 or not isinstance(source.get("packs"), dict):
        raise SystemExit("invalid runtime-packs.json")
    base_url = args.base_url.rstrip("/")
    if not base_url.startswith("https://"):
        raise SystemExit("runtime pack base URL must be HTTPS")
    packs = {}
    for abi, raw in sorted(source["packs"].items()):
        if not isinstance(abi, str) or not ABI.match(abi):
            raise SystemExit(f"invalid ABI key: {abi!r}")
        if not isinstance(raw, dict):
            raise SystemExit(f"invalid pack entry for {abi}")
        version = raw.get("version")
        file_name = raw.get("file")
        sha256 = raw.get("sha256")
        size = raw.get("size")
        if not isinstance(version, str) or not FILE_NAME.match(version):
            raise SystemExit(f"invalid runtime version for {abi}")
        if not isinstance(file_name, str) or not FILE_NAME.match(file_name):
            raise SystemExit(f"invalid runtime file name for {abi}")
        if not isinstance(sha256, str) or not SHA256.match(sha256):
            raise SystemExit(f"invalid runtime sha256 for {abi}")
        if not isinstance(size, int) or size <= 0:
            raise SystemExit(f"invalid runtime size for {abi}")
        packs[abi] = {
            "version": version,
            "url": f"{base_url}/{file_name}",
            "sha256": sha256,
            "size": size,
        }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(
        json.dumps({"format": 1, "packs": packs}, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    print(f"wrote {args.output} ({len(packs)} ABI packs)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
