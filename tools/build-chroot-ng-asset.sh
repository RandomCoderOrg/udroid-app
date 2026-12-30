#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JNI_ROOT="${1:-${UDROID_JNI_LIBS_ROOT:-$ROOT/build/native-jni}}"
REVISION=869c42b705e889a487a9503e219fedfab71f4d88
REPOSITORY=https://github.com/sylirre/fake-chroot-ng.git

SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
NDK="${ANDROID_NDK_HOME:-$SDK_ROOT/ndk/28.2.13676358}"
case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo "Unsupported build host: $(uname -s)" >&2; exit 2 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$host/bin"
CC="$TOOLCHAIN/aarch64-linux-android26-clang"
OBJCOPY="$TOOLCHAIN/llvm-objcopy"
STRIP="$TOOLCHAIN/llvm-strip"

for tool in "$CC" "$OBJCOPY" "$STRIP"; do
    [[ -x "$tool" ]] || { echo "Missing NDK tool: $tool" >&2; exit 2; }
done

WORK="$(mktemp -d "${TMPDIR:-/tmp}/udroid-chroot-ng.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

git init -q "$WORK/source"
git -C "$WORK/source" remote add origin "$REPOSITORY"
git -C "$WORK/source" fetch -q --depth=1 origin "$REVISION"
git -C "$WORK/source" checkout -q --detach FETCH_HEAD
[[ "$(git -C "$WORK/source" rev-parse HEAD)" == "$REVISION" ]] || {
    echo "fake-chroot-ng revision mismatch" >&2
    exit 3
}
make -C "$WORK/source" CC="$CC" OBJCOPY="$OBJCOPY" \
    -j"${UDROID_BUILD_JOBS:-4}"

mkdir -p "$JNI_ROOT/arm64-v8a"
install -m 755 "$WORK/source/build/chroot-ng" "$JNI_ROOT/arm64-v8a/libchroot-ng.so"
"$STRIP" --strip-unneeded "$JNI_ROOT/arm64-v8a/libchroot-ng.so"
echo "built $JNI_ROOT/arm64-v8a/libchroot-ng.so"
