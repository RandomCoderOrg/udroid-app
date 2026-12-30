#!/bin/sh
set -eu

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    echo "ANDROID_NDK_HOME must point to an installed Android NDK" >&2
    exit 2
fi

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
repo_root=$(CDPATH= cd -- "$script_dir/../../.." && pwd)
case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo "Unsupported build host: $(uname -s)" >&2; exit 2 ;;
esac
toolchain="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$host/bin"
assets_root="${UDROID_RUNTIME_ASSETS_ROOT:-$repo_root/build/runtime-stage/runtime}"

build_probe() {
    abi=$1
    compiler=$2
    output_dir="$assets_root/$abi"
    mkdir -p "$output_dir"

    "$toolchain/$compiler" \
        -std=c11 -O2 -fPIE -pie -Wall -Wextra -Werror \
        "$script_dir/runtime_probe.c" \
        -o "$output_dir/runtime_probe"

    "$toolchain/llvm-strip" "$output_dir/runtime_probe"
    echo "built $output_dir/runtime_probe"
}

if [ "$#" -eq 0 ]; then
    set -- arm64-v8a armeabi-v7a x86_64
fi

for abi in "$@"; do
    case "$abi" in
        arm64-v8a) build_probe arm64-v8a aarch64-linux-android26-clang ;;
        armeabi-v7a) build_probe armeabi-v7a armv7a-linux-androideabi26-clang ;;
        x86_64) build_probe x86_64 x86_64-linux-android26-clang ;;
        *) echo "Unsupported ABI: $abi" >&2; exit 2 ;;
    esac
done
