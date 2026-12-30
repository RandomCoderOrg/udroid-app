#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
termux_root="$repo_root/third_party/termux-x11"
cpp_root="$termux_root/lorie/src/main/cpp"

if [[ ! -f "$cpp_root/CMakeLists.txt" ]]; then
    echo "Termux:X11 source is missing. Run: git submodule update --init --recursive" >&2
    exit 1
fi

apply_once() {
    local patch_file="$1"
    local marker="$2"

    if grep -R -F -q -- "$marker" "$cpp_root"; then
        return
    fi

    if patch -p1 -f -R --dry-run -d "$termux_root" -i "$patch_file" >/dev/null 2>&1; then
        return
    fi

    if ! patch -p1 -f -N --dry-run -d "$termux_root" -i "$patch_file" >/dev/null; then
        echo "Termux:X11 patch does not apply cleanly: $patch_file" >&2
        exit 1
    fi

    patch -p1 -f -N -V none -d "$termux_root" -i "$patch_file"
}

apply_once \
    "$repo_root/patches/termux-x11/0001-udroid-embedding-and-input.patch" \
    'org/randomcoder/udroid/x11/X11NativeBridge'
apply_once \
    "$repo_root/patches/termux-x11/0002-udroid-buffer-transport.patch" \
    'LorieBuffer_cpuAccessBegin'
apply_once \
    "$repo_root/patches/termux-x11/0003-udroid-renderer.patch" \
    'uDroid/Lorie draw'
echo "Termux:X11 native source is ready."
