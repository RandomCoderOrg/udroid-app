#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_ROOT="${UDROID_RUNTIME_BUILD_ROOT:-$ROOT/build}"
STAGE="$BUILD_ROOT/runtime-stage"
JNI_STAGE="$BUILD_ROOT/native-jni"
DIST="$BUILD_ROOT/runtime-dist"
ABIS=(arm64-v8a armeabi-v7a x86_64)

SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
NDK="${ANDROID_NDK_HOME:-$SDK_ROOT/ndk/28.2.13676358}"
TAR_NDK="${UDROID_TAR_NDK_HOME:-$SDK_ROOT/ndk/26.1.10909125}"
case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo "Unsupported build host: $(uname -s)" >&2; exit 2 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$host/bin"

for tool in python3 cmake ninja bison flex; do
    command -v "$tool" >/dev/null 2>&1 || {
        echo "Missing required build tool: $tool" >&2
        exit 2
    }
done
[[ -d "$NDK" ]] || { echo "NDK not found at $NDK" >&2; exit 2; }
[[ -d "$TAR_NDK" ]] || { echo "Tar NDK not found at $TAR_NDK" >&2; exit 2; }

export ANDROID_NDK_HOME="$NDK"
export UDROID_TAR_NDK_HOME="$TAR_NDK"
export UDROID_RUNTIME_ASSETS_ROOT="$STAGE/runtime"
export UDROID_JNI_LIBS_ROOT="$JNI_STAGE"

rm -rf "$STAGE" "$JNI_STAGE" "$DIST"
mkdir -p "$UDROID_RUNTIME_ASSETS_ROOT" "$JNI_STAGE" "$DIST"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/udroid-runtime-pack.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

cmake_android() {
    local abi="$1"
    local source_dir="$2"
    local build_dir="$3"
    local output_dir="$4"
    shift 4
    cmake -S "$source_dir" -B "$build_dir" -G Ninja \
        -DCMAKE_SYSTEM_NAME=Android \
        -DCMAKE_SYSTEM_VERSION=26 \
        -DANDROID_PLATFORM=android-26 \
        -DANDROID_ABI="$abi" \
        -DCMAKE_ANDROID_ARCH_ABI="$abi" \
        -DANDROID_NDK="$NDK" \
        -DCMAKE_ANDROID_NDK="$NDK" \
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
        -DCMAKE_MAKE_PROGRAM="$(command -v ninja)" \
        -DCMAKE_LIBRARY_OUTPUT_DIRECTORY="$output_dir" \
        -DCMAKE_RUNTIME_OUTPUT_DIRECTORY="$output_dir" \
        -DCMAKE_BUILD_TYPE=RelWithDebInfo \
        "$@"
}

echo "==> Building PRoot and its loader"
bash "$ROOT/tools/build-proot-assets.sh" "${ABIS[@]}"

echo "==> Building GNU tar"
bash "$ROOT/tools/build-gnu-tar-assets.sh" "${ABIS[@]}"

echo "==> Building PulseAudio runtime archives"
bash "$ROOT/tools/build-pulseaudio-assets.sh" "${ABIS[@]}"

echo "==> Building runtime probe"
bash "$ROOT/app/src/main/cpp/build-runtime-probe.sh" "${ABIS[@]}"

echo "==> Building Termux terminal JNI"
for abi in "${ABIS[@]}"; do
    obj="$WORK/termux/$abi/obj"
    lib="$WORK/termux/$abi/lib"
    mkdir -p "$obj" "$lib"
    "$NDK/ndk-build" \
        NDK_PROJECT_PATH=null \
        APP_BUILD_SCRIPT="$ROOT/third_party/termux/terminal-emulator/src/main/jni/Android.mk" \
        APP_ABI="$abi" \
        NDK_ALL_ABIS="$abi" \
        NDK_DEBUG=0 \
        APP_PLATFORM=android-26 \
        NDK_OUT="$obj" \
        NDK_LIBS_OUT="$lib" \
        APP_CFLAGS+=-std=c11 \
        APP_CFLAGS+=-Wall \
        APP_CFLAGS+=-Wextra \
        APP_CFLAGS+=-Werror \
        APP_CFLAGS+=-Os \
        APP_CFLAGS+=-fno-stack-protector \
        termux
    mkdir -p "$JNI_STAGE/$abi"
    install -m 755 "$obj/local/$abi/libtermux.so" "$JNI_STAGE/$abi/libtermux.so"
    "$TOOLCHAIN/llvm-strip" --strip-unneeded "$JNI_STAGE/$abi/libtermux.so"
done

echo "==> Building AHB surface presenter JNI"
for abi in "${ABIS[@]}"; do
    cmake_android "$abi" "$ROOT/app/src/main/cpp" "$WORK/ahb/$abi" "$WORK/ahb-out/$abi" \
        "-DCMAKE_CXX_FLAGS=-std=c++17 -Wall -Wextra -Werror"
    cmake --build "$WORK/ahb/$abi" --target udroid_ahb_presenter \
        --parallel "${UDROID_BUILD_JOBS:-4}"
    mkdir -p "$JNI_STAGE/$abi"
    install -m 755 "$WORK/ahb-out/$abi/libudroid_ahb_presenter.so" \
        "$JNI_STAGE/$abi/libudroid_ahb_presenter.so"
    "$TOOLCHAIN/llvm-strip" --strip-unneeded "$JNI_STAGE/$abi/libudroid_ahb_presenter.so"
done

echo "==> Building embedded Weston Wayland compositor"
bash "$ROOT/tools/build-wayland-assets.sh" "${ABIS[@]}"

echo "==> Preparing Termux:X11 native source"
bash "$ROOT/tools/prepare-termux-x11-source.sh"

echo "==> Building Termux:X11 native library"
AIDL_HEADERS="$WORK/aidl-headers"
python3 "$ROOT/tools/generate-termux-x11-aidl-headers.py" \
    "$ROOT/third_party/termux-x11/lorie/src/main/aidl/com/termux/x11" \
    "$AIDL_HEADERS"
TERMUX_X11_LOADER="$ROOT/third_party/termux-x11/shell-loader/src/main/c/loader.cpp"
for abi in "${ABIS[@]}"; do
    cmake_android "$abi" "$ROOT/third_party/termux-x11/lorie/src/main/cpp" \
        "$WORK/xlorie/$abi" "$WORK/xlorie-out/$abi" \
        "-DLOADER=$TERMUX_X11_LOADER" \
        "-DAIDL_HEADERS=$AIDL_HEADERS" \
        "-DAPPLICATION_ID=org.randomcoder.udroid"
    cmake --build "$WORK/xlorie/$abi" --target Xlorie \
        --parallel "${UDROID_BUILD_JOBS:-4}"
    mkdir -p "$STAGE/runtime/$abi/jni"
    install -m 755 "$WORK/xlorie-out/$abi/libXlorie.so" "$STAGE/runtime/$abi/jni/libXlorie.so"
    "$TOOLCHAIN/llvm-strip" --strip-unneeded "$STAGE/runtime/$abi/jni/libXlorie.so"
    xlorie_symbols="$("$TOOLCHAIN/llvm-nm" -D --defined-only "$STAGE/runtime/$abi/jni/libXlorie.so")"
    grep -q ' JNI_OnLoad$' <<<"$xlorie_symbols"
    grep -q ' lorieMain$' <<<"$xlorie_symbols"
done

echo "==> Staging external runtime bundles"
if [[ -d "$ROOT/runtime-prebuilt/arm64-v8a" ]]; then
    mkdir -p "$STAGE/runtime/arm64-v8a"
    cp -RL "$ROOT/runtime-prebuilt/arm64-v8a/." "$STAGE/runtime/arm64-v8a/"
fi
install -m 644 "$ROOT/THIRD_PARTY_NOTICES.md" "$STAGE/THIRD_PARTY_NOTICES.md"

echo "==> Packaging runtime packs"
python3 "$ROOT/tools/package-runtime-packs.py" --stage "$STAGE" --output "$DIST"
