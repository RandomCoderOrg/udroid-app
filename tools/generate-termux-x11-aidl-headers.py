#!/usr/bin/env python3
"""Generate the AIDL headers consumed by Termux:X11's native loader/binder code."""

from __future__ import annotations

import argparse
from pathlib import Path
import re
import sys

PACKAGE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.MULTILINE)
INTERFACE = re.compile(r"\binterface\s+(\w+)\s*\{")
METHOD = re.compile(r"^\s*(?:oneway\s+)?[\w.<>\[\]]+\s+(\w+)\s*\(", re.MULTILINE)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("aidl_dir", type=Path)
    parser.add_argument("output_dir", type=Path)
    args = parser.parse_args()

    args.output_dir.mkdir(parents=True, exist_ok=True)
    for aidl in sorted(args.aidl_dir.glob("*.aidl")):
        text = aidl.read_text(encoding="utf-8")
        package = PACKAGE.search(text)
        interface = INTERFACE.search(text)
        if not package or not interface:
            continue
        name = interface.group(1)
        descriptor = f"{package.group(1)}.{name}"
        methods = METHOD.findall(text[interface.end():])
        codes = [
            f"    {name}_{method} = {1 + index},"
            for index, method in enumerate(methods)
        ]
        header = (
            "#pragma once\n"
            f'#define {name}_DESCRIPTOR "{descriptor}"\n'
            "enum {\n"
            + "\n".join(codes)
            + "\n};\n"
        )
        (args.output_dir / f"{name}.h").write_text(header, encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
