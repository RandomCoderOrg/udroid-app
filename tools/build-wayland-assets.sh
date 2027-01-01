#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_ROOT="${UDROID_RUNTIME_BUILD_ROOT:-$ROOT/build}"
JNI_ROOT="${UDROID_JNI_LIBS_ROOT:-$BUILD_ROOT/native-jni}"
ASSETS_ROOT="${UDROID_RUNTIME_ASSETS_ROOT:-$BUILD_ROOT/runtime-stage/runtime}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Library/Android/sdk}/ndk/28.2.13676358}"
PACKAGES="$ROOT/tools/wayland-packages.tsv"
WESTON_VERSION=14.0.2
WESTON_SHA256=633f4e0f232ad150300c95ffcbc646fedf1349487bf389dbd2045fa69013d6e2
WAYLAND_VERSION=1.26.0
WAYLAND_SHA256=56b3a985cbfe17a926e3bcf037e4d374f44eaa33f3a4b364549dddf0d324cebc

case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo "Unsupported build host: $(uname -s)" >&2; exit 2 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$host/bin"
MESON="${MESON:-$(command -v meson || true)}"
if [[ -z "$MESON" ]]; then
    echo "meson is required to build embedded Weston" >&2
    exit 2
fi
for tool in bsdtar curl ninja patch patchelf python3 cc; do
    command -v "$tool" >/dev/null 2>&1 || {
        echo "Missing required tool: $tool" >&2
        exit 2
    }
done
[[ -d "$TOOLCHAIN" ]] || { echo "NDK toolchain not found at $TOOLCHAIN" >&2; exit 2; }

WORK="${UDROID_WAYLAND_WORK_DIR:-/tmp/udroid-wayland-build}"
rm -rf "$WORK"
mkdir -p "$WORK"
trap 'rm -rf "$WORK"' EXIT

sha256_file() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | cut -d ' ' -f 1
    else
        shasum -a 256 "$1" | cut -d ' ' -f 1
    fi
}

fetch_checked() {
    local url="$1"
    local destination="$2"
    local expected="$3"
    if [[ -f "$destination" ]]; then
        [[ "$(sha256_file "$destination")" == "$expected" ]] && return
        rm -f "$destination"
    fi
    mkdir -p "$(dirname "$destination")"
    curl --fail --location --silent --show-error \
        --retry 3 --connect-timeout 10 --max-time 180 \
        "$url" --output "$destination"
    local actual
    actual="$(sha256_file "$destination")"
    if [[ "$actual" != "$expected" ]]; then
        echo "Checksum mismatch for $url" >&2
        echo "expected $expected" >&2
        echo "actual   $actual" >&2
        exit 1
    fi
}

PC_BIN="$(command -v pkg-config)"
cat > "$WORK/pkg-config-wrapper" <<EOF
#!/bin/sh
exec "$PC_BIN" --define-prefix "\$@"
EOF
chmod +x "$WORK/pkg-config-wrapper"

mkdir -p "$WORK/src" "$WORK/cache" "$WORK/host-prefix/bin" "$WORK/host-prefix/lib/pkgconfig" "$WORK/host-bin"
cat > "$WORK/host-bin/pkg-config" <<EOF
#!/bin/sh
PKG_CONFIG_PATH="$WORK/host-prefix/lib/pkgconfig" exec "$PC_BIN" --define-prefix "\$@"
EOF
chmod +x "$WORK/host-bin/pkg-config"
fetch_checked \
    "https://gitlab.freedesktop.org/wayland/wayland/-/archive/${WAYLAND_VERSION}/wayland-${WAYLAND_VERSION}.tar.gz" \
    "$WORK/src/wayland-${WAYLAND_VERSION}.tar.gz" "$WAYLAND_SHA256"
fetch_checked \
    "https://gitlab.freedesktop.org/wayland/weston/-/archive/${WESTON_VERSION}/weston-${WESTON_VERSION}.tar.gz" \
    "$WORK/src/weston-${WESTON_VERSION}.tar.gz" "$WESTON_SHA256"

# Host wayland-scanner. Xcode provides expat on macOS; CI installs libexpat1-dev.
cat > "$WORK/host-prefix/lib/pkgconfig/expat.pc" <<'EOF'
prefix=/usr
includedir=/usr/include
libdir=/usr/lib
Name: expat
Description: expat
Version: 2.5.0
Libs: -lexpat
Cflags:
EOF
tar -xzf "$WORK/src/wayland-${WAYLAND_VERSION}.tar.gz" -C "$WORK/src"
env PKG_CONFIG_PATH="$WORK/host-prefix/lib/pkgconfig" \
    "$MESON" setup "$WORK/src/wayland-host-build" "$WORK/src/wayland-${WAYLAND_VERSION}" \
    -Dlibraries=false -Dscanner=true -Dtests=false -Ddocumentation=false \
    -Ddtd_validation=false -Ddocbook_validation=false >/dev/null
"$MESON" compile -C "$WORK/src/wayland-host-build" >/dev/null
install -m 755 "$WORK/src/wayland-host-build/src/wayland-scanner" \
    "$WORK/host-prefix/bin/wayland-scanner"
cat > "$WORK/host-prefix/lib/pkgconfig/wayland-scanner.pc" <<EOF
prefix=$WORK/host-prefix
bindir=\${prefix}/bin
includedir=\${prefix}/include
datarootdir=\${prefix}/share
pkgdatadir=\${prefix}/share/wayland

Name: Wayland Scanner
Description: Wayland scanner
Version: ${WAYLAND_VERSION}
wayland_scanner=\${bindir}/wayland-scanner
EOF

tar -xzf "$WORK/src/weston-${WESTON_VERSION}.tar.gz" -C "$WORK/src"
WESTON_SRC="$WORK/src/weston-${WESTON_VERSION}"
cp -R "$ROOT/tools/wayland-embed" "$WESTON_SRC/udroid-embed"
for patch_file in "$ROOT"/patches/weston/*.patch; do
    patch -d "$WESTON_SRC" -p1 --forward --batch < "$patch_file" >/dev/null
done

termux_arch_for_abi() {
    case "$1" in
        arm64-v8a) echo aarch64 ;;
        armeabi-v7a) echo arm ;;
        x86_64) echo x86_64 ;;
        *) echo "Unsupported ABI: $1" >&2; exit 2 ;;
    esac
}
compiler_triple_for_abi() {
    case "$1" in
        arm64-v8a) echo aarch64-linux-android ;;
        armeabi-v7a) echo armv7a-linux-androideabi ;;
        x86_64) echo x86_64-linux-android ;;
    esac
}
cpu_family_for_abi() {
    case "$1" in
        arm64-v8a) echo aarch64 ;;
        armeabi-v7a) echo arm ;;
        x86_64) echo x86_64 ;;
    esac
}
cpu_for_abi() {
    case "$1" in
        arm64-v8a) echo aarch64 ;;
        armeabi-v7a) echo armv7a ;;
        x86_64) echo x86_64 ;;
    esac
}

build_abi() {
    local abi="$1"
    local termux_arch compiler_triple cpu_family cpu
    termux_arch="$(termux_arch_for_abi "$abi")"
    compiler_triple="$(compiler_triple_for_abi "$abi")"
    cpu_family="$(cpu_family_for_abi "$abi")"
    cpu="$(cpu_for_abi "$abi")"

    local abi_work="$WORK/$abi"
    local prefix="$abi_work/prefix"
    local build="$abi_work/build"
    mkdir -p "$prefix" "$build" "$abi_work/extract"

    local matched=0
    while IFS='|' read -r arch repository package version repository_path sha256; do
        [[ -z "$arch" || "$arch" == \#* ]] && continue
        [[ "$arch" == "$termux_arch" ]] || continue
        matched=$((matched + 1))
        local deb="$WORK/cache/${sha256}.deb"
        local base_url="https://packages.termux.dev/apt/termux-main"
        if [[ "$repository" == "x11" ]]; then
            base_url="https://packages.termux.dev/apt/termux-x11"
        fi
        fetch_checked "$base_url/$repository_path" "$deb" "$sha256"
        local unpacked="$abi_work/extract/$package"
        mkdir -p "$unpacked"
        bsdtar -xf "$deb" -C "$unpacked"
        local data_archive
        data_archive="$(find "$unpacked" -maxdepth 1 -type f -name 'data.tar.*' -print -quit)"
        [[ -n "$data_archive" ]] || { echo "No data archive in $package" >&2; exit 1; }
        local root="$abi_work/extract/${package}-root"
        mkdir -p "$root"
        bsdtar -xf "$data_archive" -C "$root"
        local extracted="$root/data/data/com.termux/files/usr"
        if [[ -d "$extracted" ]]; then
            cp -R "$extracted/." "$prefix/"
        fi
    done < "$PACKAGES"
    [[ "$matched" -gt 0 ]] || { echo "No Wayland packages pinned for $termux_arch" >&2; exit 1; }

    if [[ -d "$prefix/share/xkeyboard-config-2" ]]; then
        mkdir -p "$ASSETS_ROOT/$abi/xkb"
        cp -R "$prefix/share/xkeyboard-config-2/." "$ASSETS_ROOT/$abi/xkb/"
    else
        echo "xkeyboard-config data is missing after package extraction" >&2
        exit 1
    fi

    # Native dependency lookup uses the host wayland-scanner package.
    cat > "$prefix/lib/pkgconfig/wayland-scanner.pc" <<EOF
prefix=$WORK/host-prefix
bindir=\${prefix}/bin
includedir=\${prefix}/include
datarootdir=\${prefix}/share
pkgdatadir=\${prefix}/share/wayland

Name: Wayland Scanner
Description: Wayland scanner
Version: ${WAYLAND_VERSION}
wayland_scanner=$WORK/host-prefix/bin/wayland-scanner
EOF

    local wp="$prefix/share/wayland-protocols/unstable/text-input"
    "$WORK/host-prefix/bin/wayland-scanner" server-header \
        "$wp/text-input-unstable-v3.xml" \
        "$WESTON_SRC/udroid-embed/text-input-unstable-v3-server-protocol.h"
    "$WORK/host-prefix/bin/wayland-scanner" private-code \
        "$wp/text-input-unstable-v3.xml" \
        "$WESTON_SRC/udroid-embed/text-input-unstable-v3-protocol.c"
    "$WORK/host-prefix/bin/wayland-scanner" server-header \
        "$wp/text-input-unstable-v1.xml" \
        "$WESTON_SRC/udroid-embed/text-input-unstable-v1-server-protocol.h"
    local wp_root="$prefix/share/wayland-protocols"
    "$WORK/host-prefix/bin/wayland-scanner" server-header \
        "$wp_root/unstable/pointer-gestures/pointer-gestures-unstable-v1.xml" \
        "$WESTON_SRC/udroid-embed/pointer-gestures-unstable-v1-server-protocol.h"
    "$WORK/host-prefix/bin/wayland-scanner" private-code \
        "$wp_root/unstable/pointer-gestures/pointer-gestures-unstable-v1.xml" \
        "$WESTON_SRC/udroid-embed/pointer-gestures-unstable-v1-protocol.c"
    "$WORK/host-prefix/bin/wayland-scanner" server-header \
        "$wp_root/staging/cursor-shape/cursor-shape-v1.xml" \
        "$WESTON_SRC/udroid-embed/cursor-shape-v1-server-protocol.h"
    "$WORK/host-prefix/bin/wayland-scanner" private-code \
        "$wp_root/staging/cursor-shape/cursor-shape-v1.xml" \
        "$WESTON_SRC/udroid-embed/cursor-shape-v1-protocol.c"
    "$WORK/host-prefix/bin/wayland-scanner" server-header \
        "$wp_root/unstable/primary-selection/primary-selection-unstable-v1.xml" \
        "$WESTON_SRC/udroid-embed/primary-selection-unstable-v1-server-protocol.h"
    "$WORK/host-prefix/bin/wayland-scanner" private-code \
        "$wp_root/unstable/primary-selection/primary-selection-unstable-v1.xml" \
        "$WESTON_SRC/udroid-embed/primary-selection-unstable-v1-protocol.c"
    "$WORK/host-prefix/bin/wayland-scanner" server-header \
        "$wp_root/staging/fractional-scale/fractional-scale-v1.xml" \
        "$WESTON_SRC/udroid-embed/fractional-scale-v1-server-protocol.h"
    "$WORK/host-prefix/bin/wayland-scanner" private-code \
        "$wp_root/staging/fractional-scale/fractional-scale-v1.xml" \
        "$WESTON_SRC/udroid-embed/fractional-scale-v1-protocol.c"

    local cc="$TOOLCHAIN/${compiler_triple}26-clang"
    [[ -x "$cc" ]] || { echo "NDK compiler not found: $cc" >&2; exit 2; }
    cat > "$abi_work/cross.txt" <<EOF
[binaries]
c = '$cc'
ar = '$TOOLCHAIN/llvm-ar'
strip = '$TOOLCHAIN/llvm-strip'
pkg-config = '$WORK/pkg-config-wrapper'

[properties]
pkg_config_libdir = ['$prefix/lib/pkgconfig', '$prefix/share/pkgconfig']

[host_machine]
system = 'android'
cpu_family = '$cpu_family'
cpu = '$cpu'
endian = 'little'
EOF

    if ! env PATH="$WORK/host-bin:$PATH" PKG_CONFIG_PATH="$WORK/host-prefix/lib/pkgconfig" \
        "$MESON" setup "$build" "$WESTON_SRC" \
        --cross-file "$abi_work/cross.txt" \
        -Ddefault_library=static \
        -Dbackend-drm=false -Dbackend-drm-screencast-vaapi=false \
        -Dbackend-headless=true -Dbackend-pipewire=false -Dbackend-rdp=false \
        -Dbackend-vnc=false -Dbackend-wayland=false -Dbackend-x11=false \
        -Dbackend-default=headless -Drenderer-gl=false -Dxwayland=false \
        -Dsystemd=false -Dremoting=false -Dpipewire=false -Dscreenshare=false \
        -Dcolor-management-lcms=false -Dshell-desktop=false -Dshell-fullscreen=false \
        -Dshell-ivi=false -Dshell-kiosk=false -Dimage-jpeg=false -Dimage-webp=false \
        -Ddemo-clients=false -Dsimple-clients= -Dtools= -Dwcap-decode=false \
        -Dtests=false -Ddoc=false > "$abi_work/meson-setup.log" 2>&1; then
        cat "$abi_work/meson-setup.log" >&2
        exit 1
    fi
    if ! "$MESON" compile -C "$build" -j "${UDROID_BUILD_JOBS:-4}" > "$abi_work/meson-compile.log" 2>&1; then
        cat "$abi_work/meson-compile.log" >&2
        exit 1
    fi

    local output="$JNI_ROOT/$abi"
    mkdir -p "$output"
    local library
    for library in \
        libwayland-server.so \
        libwayland-client.so \
        libpixman-1.so \
        libxkbcommon.so \
        libdrm.so \
        libffi.so \
        libandroid-support.so; do
        install -m 755 "$prefix/lib/$library" "$output/$library"
        "$TOOLCHAIN/llvm-strip" --strip-unneeded "$output/$library"
    done
    install -m 755 "$build/udroid-embed/libudroid_wayland.so" "$output/libudroid_wayland.so"
    "$TOOLCHAIN/llvm-strip" --strip-unneeded "$output/libudroid_wayland.so"
    patchelf --remove-rpath "$output/libudroid_wayland.so"
    echo "$abi: $(sha256_file "$output/libudroid_wayland.so")"
}

if [[ "$#" -eq 0 ]]; then
    set -- arm64-v8a armeabi-v7a x86_64
fi

for abi in "$@"; do
    build_abi "$abi"
done
