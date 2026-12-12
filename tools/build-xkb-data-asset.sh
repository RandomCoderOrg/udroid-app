#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PACKAGE_VERSION="2.42-1"
PACKAGE_URL="https://deb.debian.org/debian/pool/main/x/xkeyboard-config/xkb-data_${PACKAGE_VERSION}_all.deb"
PACKAGE_SHA256="196ff18533382f64e057ea49df2bb486bd4275a4cc0917361edb560b8756dada"
OUTPUT="$ROOT/app/src/main/assets/runtime/xkb/xkb-data.zip"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/udroid-xkb.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

require_tool() {
    command -v "$1" >/dev/null 2>&1 || {
        echo "Missing required tool: $1" >&2
        exit 1
    }
}

require_tool curl
require_tool python3

echo "Downloading xkb-data $PACKAGE_VERSION"
curl --fail --location --silent --show-error "$PACKAGE_URL" --output "$WORK/xkb-data.deb"

python3 - "$WORK/xkb-data.deb" "$PACKAGE_SHA256" "$WORK/root" <<'PY'
import hashlib
import io
import os
import sys
import tarfile

package, expected_sha256 = sys.argv[1], sys.argv[2]
output = sys.argv[3]

with open(package, "rb") as handle:
    payload = handle.read()
actual_sha256 = hashlib.sha256(payload).hexdigest()
if actual_sha256 != expected_sha256:
    raise SystemExit(
        f"Checksum mismatch for xkb-data\n"
        f"expected {expected_sha256}\nactual   {actual_sha256}"
    )

# A Debian package is an `ar` archive; find the data member and extract the
# installed X11 XKB tree from it.
position = 8
data_member = None
while position < len(payload):
    header = payload[position : position + 60]
    name = header[:16].decode().strip()
    size = int(header[48:58].decode().strip())
    position += 60
    body = payload[position : position + size]
    position += size + (size % 2)
    if name.startswith("data.tar"):
        data_member = body
        break
if data_member is None:
    raise SystemExit("xkb-data package does not contain a data archive")

wanted = [
    "usr/share/X11/xkb/rules",
    "usr/share/X11/xkb/symbols",
    "usr/share/X11/xkb/keycodes",
    "usr/share/X11/xkb/types",
    "usr/share/X11/xkb/compat",
    "usr/share/X11/xkb/geometry",
]
os.makedirs(output, exist_ok=True)
with tarfile.open(fileobj=io.BytesIO(data_member)) as archive:
    for member in archive.getmembers():
        name = member.name.removeprefix("./")
        if not any(name == path or name.startswith(path + "/") for path in wanted):
            continue
        target = os.path.join(output, name)
        normalized_output = os.path.abspath(output)
        if not os.path.abspath(target).startswith(normalized_output + os.sep):
            raise SystemExit(f"Unsafe xkb-data entry: {name}")
        if not member.isfile():
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        extracted = archive.extractfile(member)
        if extracted is None:
            raise SystemExit(f"Could not read xkb-data entry: {name}")
        with open(target, "wb") as destination:
            destination.write(extracted.read())

# The Debian copyright file documents the licenses of the exact bundled data.
with tarfile.open(fileobj=io.BytesIO(data_member)) as archive:
    copyright_member = archive.getmember("./usr/share/doc/xkb-data/copyright")
    extracted = archive.extractfile(copyright_member)
    if extracted is None:
        raise SystemExit("Could not read the xkb-data copyright file")
    with open(os.path.join(output, "usr/share/X11/xkb/COPYING"), "wb") as destination:
        destination.write(extracted.read())

print("Extracted the installed XKB data tree")
PY

mkdir -p "$(dirname "$OUTPUT")"
python3 - "$WORK/root/usr/share/X11/xkb" "$OUTPUT" <<'PY'
import os
import sys
import zipfile

source, output = sys.argv[1], sys.argv[2]
directories = ["rules", "symbols", "keycodes", "types", "compat", "geometry"]
files = ["COPYING"]
for directory in directories:
    for root, _, names in os.walk(os.path.join(source, directory)):
        for name in names:
            files.append(os.path.relpath(os.path.join(root, name), source))
files.sort()

with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
    for relative in files:
        info = zipfile.ZipInfo(relative, date_time=(2024, 1, 1, 0, 0, 0))
        info.external_attr = (0o644 & 0xFFFF) << 16
        info.compress_type = zipfile.ZIP_DEFLATED
        with open(os.path.join(source, relative), "rb") as handle:
            archive.writestr(info, handle.read())
print(f"Packed {len(files)} XKB data files")
PY

python3 - "$OUTPUT" <<'PY'
import sys
import zipfile

required = [
    "COPYING",
    "rules/evdev",
    "rules/evdev.lst",
    "rules/evdev.xml",
    "symbols/us",
    "keycodes/evdev",
    "types/complete",
    "compat/complete",
]
with zipfile.ZipFile(sys.argv[1]) as archive:
    names = set(archive.namelist())
    missing = [name for name in required if name not in names]
    if missing:
        raise SystemExit(f"XKB archive is missing {missing}")
    corrupt = archive.testzip()
    if corrupt is not None:
        raise SystemExit(f"Corrupt XKB archive entry: {corrupt}")
print(f"Verified {len(names)} XKB data entries")
PY

echo "Wrote $OUTPUT"
