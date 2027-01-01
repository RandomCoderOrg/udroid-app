#!/usr/bin/env bash
set -euo pipefail

# Cross-build the guest Wayland protocol probe for the Debian/aarch64 test rootfs.
# Output: build/wayland-probe-client/udroid-wayland-probe

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_ROOT="${UDROID_WAYLAND_PROBE_BUILD_DIR:-$ROOT/build/wayland-probe-client}"
CACHE="$OUT_ROOT/cache"
GEN="$OUT_ROOT/generated"
CROSS_CC="${CROSS_CC:-aarch64-linux-gnu-gcc}"
WAYLAND_VERSION=1.26.0
WAYLAND_SHA256=56b3a985cbfe17a926e3bcf037e4d374f44eaa33f3a4b364549dddf0d324cebc
PROTOCOLS_URL="https://packages.termux.dev/apt/termux-main/pool/main/libw/libwayland-protocols/libwayland-protocols_1.49_all.deb"
PROTOCOLS_SHA256=1d7da0eb53035445ab6074bcf718e1059b1b4ee7d9e39640cba9d6f34d8e404e

if ! command -v "$CROSS_CC" >/dev/null 2>&1; then
    echo "Missing cross compiler: $CROSS_CC" >&2
    echo "Install aarch64-linux-gnu-gcc or set CROSS_CC." >&2
    exit 2
fi
for tool in curl bsdtar; do
    command -v "$tool" >/dev/null 2>&1 || {
        echo "Missing required tool: $tool" >&2
        exit 2
    }
done
if ! command -v sha256sum >/dev/null 2>&1 && ! command -v shasum >/dev/null 2>&1; then
    echo "Missing sha256sum/shasum" >&2
    exit 2
fi

sha256_file() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | cut -d ' ' -f 1
    else
        shasum -a 256 "$1" | cut -d ' ' -f 1
    fi
}

fetch_checked() {
    local url="$1" destination="$2" expected="$3"
    if [[ -f "$destination" ]] && [[ "$(sha256_file "$destination")" == "$expected" ]]; then
        return
    fi
    mkdir -p "$(dirname "$destination")"
    curl --fail --location --silent --show-error --retry 3 --connect-timeout 10 --max-time 180 \
        "$url" --output "$destination"
    local actual
    actual="$(sha256_file "$destination")"
    if [[ "$actual" != "$expected" ]]; then
        echo "Checksum mismatch for $url" >&2
        exit 1
    fi
}

mkdir -p "$CACHE" "$GEN" "$OUT_ROOT"

WAYLAND_SRC="${WAYLAND_SRC:-$CACHE/wayland-${WAYLAND_VERSION}}"
if [[ ! -f "$WAYLAND_SRC/src/wayland-client.h" ]]; then
    tarball="$CACHE/wayland-${WAYLAND_VERSION}.tar.gz"
    fetch_checked \
        "https://gitlab.freedesktop.org/wayland/wayland/-/archive/${WAYLAND_VERSION}/wayland-${WAYLAND_VERSION}.tar.gz" \
        "$tarball" "$WAYLAND_SHA256"
    tar -xzf "$tarball" -C "$CACHE"
fi

if [[ -n "${WAYLAND_PROTOCOLS_DIR:-}" ]]; then
    PROTOCOLS_DIR="$WAYLAND_PROTOCOLS_DIR"
else
    PROTOCOLS_DIR="$CACHE/wayland-protocols"
    if [[ ! -f "$PROTOCOLS_DIR/stable/xdg-shell/xdg-shell.xml" ]]; then
        deb="$CACHE/libwayland-protocols.deb"
        fetch_checked "$PROTOCOLS_URL" "$deb" "$PROTOCOLS_SHA256"
        extract="$CACHE/wayland-protocols-extract"
        rm -rf "$extract"
        mkdir -p "$extract"
        bsdtar -xf "$deb" -C "$extract"
        data_archive="$(find "$extract" -maxdepth 1 -type f -name 'data.tar.*' -print -quit)"
        [[ -n "$data_archive" ]] || { echo "No data archive in wayland-protocols package" >&2; exit 1; }
        data_root="$CACHE/wayland-protocols-root"
        rm -rf "$data_root"
        mkdir -p "$data_root"
        bsdtar -xf "$data_archive" -C "$data_root"
        src_protocols="$data_root/data/data/com.termux/files/usr/share/wayland-protocols"
        [[ -d "$src_protocols" ]] || { echo "wayland-protocols XMLs missing" >&2; exit 1; }
        rm -rf "$PROTOCOLS_DIR"
        cp -R "$src_protocols" "$PROTOCOLS_DIR"
    fi
fi

SCANNER="${WAYLAND_SCANNER:-}"
if [[ -z "$SCANNER" ]]; then
    SCANNER="$CACHE/wayland-scanner"
    if [[ ! -x "$SCANNER" ]]; then
        MESON_BIN="${MESON:-$(command -v meson || true)}"
        [[ -n "$MESON_BIN" ]] || { echo "meson is required to build host wayland-scanner" >&2; exit 2; }
        host_build="$CACHE/wayland-host-build"
        host_prefix="$CACHE/host-prefix"
        rm -rf "$host_build" "$host_prefix"
        mkdir -p "$host_prefix/lib/pkgconfig"
        cat > "$host_prefix/lib/pkgconfig/expat.pc" <<'PC_EOF'
prefix=/usr
includedir=/usr/include
libdir=/usr/lib
Name: expat
Description: expat
Version: 2.5.0
Libs: -lexpat
Cflags:
PC_EOF
        env PKG_CONFIG_PATH="$host_prefix/lib/pkgconfig" \
            "$MESON_BIN" setup "$host_build" "$WAYLAND_SRC" \
            -Dlibraries=false -Dscanner=true -Dtests=false -Ddocumentation=false \
            -Ddtd_validation=false -Ddocbook_validation=false >/dev/null
        "$MESON_BIN" compile -C "$host_build" >/dev/null
        cp "$host_build/src/wayland-scanner" "$SCANNER"
        chmod +x "$SCANNER"
    fi
fi

sed -e 's/@WAYLAND_VERSION_MAJOR@/1/' \
    -e 's/@WAYLAND_VERSION_MINOR@/26/' \
    -e 's/@WAYLAND_VERSION_MICRO@/0/' \
    -e 's/@WAYLAND_VERSION@/1.26.0/' \
    "$WAYLAND_SRC/src/wayland-version.h.in" > "$GEN/wayland-version.h"

$SCANNER client-header "$WAYLAND_SRC/protocol/wayland.xml" "$GEN/wayland-client-protocol.h"
$SCANNER private-code "$WAYLAND_SRC/protocol/wayland.xml" "$GEN/wayland-protocol.c"
$SCANNER client-header "$PROTOCOLS_DIR/stable/xdg-shell/xdg-shell.xml" "$GEN/xdg-shell-client-protocol.h"
$SCANNER private-code "$PROTOCOLS_DIR/stable/xdg-shell/xdg-shell.xml" "$GEN/xdg-shell-protocol.c"
$SCANNER client-header "$PROTOCOLS_DIR/unstable/text-input/text-input-unstable-v3.xml" "$GEN/text-input-unstable-v3-client-protocol.h"
$SCANNER private-code "$PROTOCOLS_DIR/unstable/text-input/text-input-unstable-v3.xml" "$GEN/text-input-unstable-v3-protocol.c"
$SCANNER client-header "$PROTOCOLS_DIR/staging/cursor-shape/cursor-shape-v1.xml" "$GEN/cursor-shape-v1-client-protocol.h"
$SCANNER private-code "$PROTOCOLS_DIR/staging/cursor-shape/cursor-shape-v1.xml" "$GEN/cursor-shape-v1-protocol.c"
$SCANNER client-header "$PROTOCOLS_DIR/staging/fractional-scale/fractional-scale-v1.xml" "$GEN/fractional-scale-v1-client-protocol.h"
$SCANNER private-code "$PROTOCOLS_DIR/staging/fractional-scale/fractional-scale-v1.xml" "$GEN/fractional-scale-v1-protocol.c"

cat > "$GEN/libwayland-client-stub.c" <<'STUB_EOF'
#include <stdint.h>
struct wl_display;
struct wl_proxy;
struct wl_interface;

struct wl_display *wl_display_connect(const char *name) { (void) name; return 0; }
void wl_display_disconnect(struct wl_display *display) { (void) display; }
int wl_display_dispatch(struct wl_display *display) { (void) display; return -1; }
int wl_display_dispatch_pending(struct wl_display *display) { (void) display; return -1; }
int wl_display_flush(struct wl_display *display) { (void) display; return -1; }
int wl_display_roundtrip(struct wl_display *display) { (void) display; return -1; }
int wl_display_get_fd(struct wl_display *display) { (void) display; return -1; }
int wl_display_prepare_read(struct wl_display *display) { (void) display; return -1; }
int wl_display_read_events(struct wl_display *display) { (void) display; return -1; }
void wl_display_cancel_read(struct wl_display *display) { (void) display; }
int wl_display_get_error(struct wl_display *display) { (void) display; return -1; }
uint32_t wl_display_get_protocol_error(struct wl_display *display,
				       const struct wl_interface **interface,
				       uint32_t *id)
{
	(void) display;
	(void) interface;
	(void) id;
	return 0;
}
struct wl_proxy *wl_proxy_marshal_flags(struct wl_proxy *proxy, uint32_t opcode,
					const struct wl_interface *interface,
					uint32_t version, uint32_t flags, ...)
{
	(void) opcode;
	(void) interface;
	(void) version;
	(void) flags;
	return proxy;
}
struct wl_proxy *wl_proxy_marshal_constructor(struct wl_proxy *proxy,
					      uint32_t opcode,
					      const struct wl_interface *interface,
					      ...)
{
	(void) opcode;
	(void) interface;
	return proxy;
}
int wl_proxy_add_listener(struct wl_proxy *proxy, void (**implementation)(void),
			  void *data)
{
	(void) proxy;
	(void) implementation;
	(void) data;
	return 0;
}
void wl_proxy_destroy(struct wl_proxy *proxy) { (void) proxy; }
uint32_t wl_proxy_get_version(struct wl_proxy *proxy) { (void) proxy; return 1; }
void *wl_proxy_get_user_data(struct wl_proxy *proxy) { (void) proxy; return 0; }
void wl_proxy_set_user_data(struct wl_proxy *proxy, void *data) { (void) proxy; (void) data; }
STUB_EOF

"$CROSS_CC" -shared -fPIC -Wl,-soname,libwayland-client.so.0 \
    -I"$WAYLAND_SRC/src" -I"$GEN" \
    "$GEN/libwayland-client-stub.c" "$GEN/wayland-protocol.c" \
    -o "$GEN/libwayland-client.so.0"

"$CROSS_CC" -O2 -Wall -Wextra \
    -I"$WAYLAND_SRC/src" -I"$GEN" \
    "$ROOT/tools/wayland-probe-client/udroid-wayland-probe.c" \
    "$GEN/wayland-protocol.c" \
    "$GEN/xdg-shell-protocol.c" \
    "$GEN/text-input-unstable-v3-protocol.c" \
    "$GEN/cursor-shape-v1-protocol.c" \
    "$GEN/fractional-scale-v1-protocol.c" \
    "$GEN/libwayland-client.so.0" \
    -o "$OUT_ROOT/udroid-wayland-probe"

echo "Built $OUT_ROOT/udroid-wayland-probe"
