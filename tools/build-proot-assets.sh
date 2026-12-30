#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Library/Android/sdk}/ndk/28.2.13676358}"
case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo "Unsupported build host: $(uname -s)" >&2; exit 2 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$host/bin"
API=26
ASSETS_ROOT="${UDROID_RUNTIME_ASSETS_ROOT:-$ROOT/build/runtime-stage/runtime}"
JNI_ROOT="${UDROID_JNI_LIBS_ROOT:-$ROOT/build/native-jni}"

PROOT_VERSION=5.1.107.101
PROOT_REVISION=48c903d54f1842eca0d3c00267b6de92cecdd740
PROOT_SHA256=1c0fdfd978f05b75aab9f403fbf964d7fbd9272aae378fd6289332747c9da805
TALLOC_VERSION=2.4.3
TALLOC_SHA256=dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd

WORK="$(mktemp -d "${TMPDIR:-/tmp}/udroid-proot-build.XXXXXX")"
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
    local output="$2"
    local expected="$3"
    curl --fail --location --silent --show-error \
        --retry 3 --connect-timeout 10 --max-time 120 "$url" --output "$output"
    local actual
    actual="$(sha256_file "$output")"
    if [[ "$actual" != "$expected" ]]; then
        echo "Checksum mismatch for $url" >&2
        echo "expected $expected" >&2
        echo "actual   $actual" >&2
        exit 1
    fi
}

fetch_checked \
    "https://github.com/termux/proot/archive/${PROOT_REVISION}.zip" \
    "$WORK/proot.zip" \
    "$PROOT_SHA256"
fetch_checked \
    "https://mse.uk.distfiles.macports.org/talloc/talloc-${TALLOC_VERSION}.tar.gz" \
    "$WORK/talloc.tar.gz" \
    "$TALLOC_SHA256"

build_abi() {
    local abi="$1"
    local triple="$2"
    local cc="$TOOLCHAIN/${triple}${API}-clang"
    local ar="$TOOLCHAIN/llvm-ar"
    local strip="$TOOLCHAIN/llvm-strip"
    local abi_work="$WORK/$abi"
    local prefix="$abi_work/prefix"
    local wrappers="$abi_work/tool-wrappers"

    mkdir -p \
        "$abi_work/proot" \
        "$abi_work/talloc" \
        "$prefix/lib" \
        "$prefix/include" \
        "$wrappers"
    ln -s "$TOOLCHAIN/llvm-readelf" "$wrappers/readelf"
    unzip -q "$WORK/proot.zip" -d "$abi_work/proot-source"
    tar -xzf "$WORK/talloc.tar.gz" -C "$abi_work/talloc" --strip-components=1
    for patch_file in "$ROOT"/patches/proot/*.patch; do
        patch -d "$abi_work/proot-source/proot-${PROOT_REVISION}" -p1 < "$patch_file"
    done

    (
        cd "$abi_work/talloc"
        CC="$cc" AR="$ar" RANLIB="$TOOLCHAIN/llvm-ranlib" \
            ./configure \
                --prefix="$prefix" \
                --disable-rpath \
                --disable-python \
                --cross-compile \
                --cross-answers="$ROOT/tools/proot-cross-answers.txt"
        make
        "$ar" rcs "$prefix/lib/libtalloc.a" bin/default/talloc*.o
        install -m 644 talloc.h "$prefix/include/talloc.h"
    )

    local proot_source="$abi_work/proot-source/proot-${PROOT_REVISION}"
    (
        cd "$proot_source"
        PATH="$wrappers:$PATH" make \
            -C src \
            CC="$cc" \
            LD="$cc" \
            STRIP="$strip" \
            OBJCOPY="$TOOLCHAIN/llvm-objcopy" \
            OBJDUMP="$TOOLCHAIN/llvm-objdump" \
            CPPFLAGS="-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -DARG_MAX=131072 -DVERSION=\\\"${PROOT_VERSION}\\\" -I. -I$prefix/include" \
            CFLAGS="-Wall -Wextra -O2" \
            LDFLAGS="-L$prefix/lib -ltalloc -Wl,-z,noexecstack"
        "$strip" src/proot
    )

    local destination="$ASSETS_ROOT/$abi/proot"
    local loader_destination="$JNI_ROOT/$abi/libproot-loader.so"
    mkdir -p "$(dirname "$destination")" "$(dirname "$loader_destination")"
    install -m 755 "$proot_source/src/proot" "$destination"
    install -m 755 "$proot_source/src/loader/loader" "$loader_destination"
    echo "$abi: $(sha256_file "$destination")"
}

if [[ "$#" -eq 0 ]]; then
    set -- arm64-v8a armeabi-v7a x86_64
fi

for abi in "$@"; do
    case "$abi" in
        arm64-v8a) build_abi "$abi" aarch64-linux-android ;;
        armeabi-v7a) build_abi "$abi" armv7a-linux-androideabi ;;
        x86_64) build_abi "$abi" x86_64-linux-android ;;
        *)
            echo "Unsupported ABI: $abi" >&2
            exit 2
            ;;
    esac
done
