#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GRADLE_FILE="$ROOT/third_party/termux-x11/lorie/build.gradle"

if [[ ! -f "$GRADLE_FILE" ]]; then
    echo "Termux:X11 source is missing. Run: git submodule update --init --recursive" >&2
    exit 1
fi

# libXlorie.so is built by tools/build-runtime-pack.sh and downloaded in the
# runtime pack. Keep the Gradle module Java-only so the APK build does not
# invoke CMake or require the NDK.
temporary="$GRADLE_FILE.tmp"
grep -vE "externalNativeBuild\.cmake\.(path|arguments)" "$GRADLE_FILE" > "$temporary"
mv "$temporary" "$GRADLE_FILE"
