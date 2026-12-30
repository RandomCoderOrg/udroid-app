# Development

## CI builds and releases

Git tags matching `v*` are built by GitHub Actions. Each prerelease contains:

- one universal, optimized APK for `arm64-v8a`, `armeabi-v7a`, and `x86_64`,
  signed with the project update key;
- per-ABI Linux runtime pack zips and their `runtime-packs.json` index;
- `SHA256SUMS` for the APK and runtime zips;
- GitHub source archives with vendored Termux components and third-party
  notices.

Pull requests and non-tag workflow runs publish an optimized `uDroid Dev` APK
for 30 days. It uses the `org.randomcoder.udroid.dev` application ID and the
Android debug key, so it can be installed beside the update-signed app. PR
artifacts include the pull request number and head commit, for example
`udroid-pr-24-cf9c1ed-dev.apk`. These artifacts cannot update the official app
or a debug build signed on another machine. Non-tag runs also upload their
runtime packs as `udroid-runtime-packs`, and same-repository PR/branch runs
publish them under the rolling `runtime-dev` GitHub prerelease so the dev APK
can download them on first launch.

The published `v0.0.2` APK predates stable update signing and retains its
original debug asset name:

```sh
adb install -r udroid-v0.0.2-debug.apk
```

Tagged releases require these GitHub Actions secrets:

- `UDROID_SIGNING_STORE_BASE64`
- `UDROID_SIGNING_STORE_PASSWORD`
- `UDROID_SIGNING_KEY_ALIAS`
- `UDROID_SIGNING_KEY_PASSWORD`

The first stable-signed build cannot replace an older ephemeral-debug-signed
APK. Testers must reinstall once; later builds signed with the same key can use
the in-app updater.

## Runtime packs

The APK does not embed PRoot, GNU tar, PulseAudio, Termux:X11's `libXlorie.so`,
or the optional graphics runtimes. GitHub Actions builds and verifies those
components, packages per-ABI runtime zips, and uploads them as workflow
artifacts. The same zips are attached to release assets for tags; development
builds publish them under the rolling `runtime-dev` prerelease so the dev APK
can download and verify its matching pack on first launch.

The small executable/JNI pieces that Android requires in the APK itself
(`libproot-loader.so`, `libchroot-ng.so`, `libtermux.so`, and
`libudroid_ahb_presenter.so`) are also built by the native Actions job and
injected before the Gradle build. The APK embeds only a generated
`runtime-pack.json` index with the pack URL, digest, and size for each ABI.

`tools/build-runtime-pack.sh` currently builds PRoot and its loader, GNU tar,
the runtime probe, PulseAudio (repacked from checksum-pinned Termux packages),
`libtermux.so`, `libudroid_ahb_presenter.so`, and Termux:X11's `libXlorie.so`
from pinned source. The externally maintained graphics bundles
(`proot-sphal`, `venus-mesa`, `virgl-host`, `virgl-angle-vulkan`, and the
gfxstream pair) are staged from `runtime-prebuilt/` into the same pack until
their separate source builds are moved into this workflow.

A fork pull request cannot write the shared `runtime-dev` prerelease, so its
runtime zips remain workflow artifacts and its dev APK carries an empty runtime
index.

## Build locally

Requirements:

- JDK 17 or newer
- Android SDK platform 36
- Android NDK 28.2 and 26.1 for local native builds
- CMake, Ninja, Bison, Flex, and Python 3 for local runtime packing

```sh
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
export UDROID_TAR_NDK_HOME="$ANDROID_HOME/ndk/26.1.10909125"
tools/build-runtime-pack.sh
tools/build-chroot-ng-asset.sh
```

The runtime packs are written to `build/runtime-dist/`, the native libraries to
`build/native-jni/`, and the staged payload to `build/runtime-stage/`. Copy the
JNI files from `build/native-jni/<abi>/` into `app/src/main/jniLibs/<abi>/`
(and `libchroot-ng.so` into `app/src/dev/jniLibs/arm64-v8a/`) and run
`tools/prepare-termux-x11-gradle.sh` before a local assemble. A local Gradle
build without `app/src/main/assets/runtime-pack.json` or a downloaded runtime
pack shows the bootstrap screen instead of starting Linux.

The app targets API 36. On Android 10 and newer it launches packaged Android
ELFs through `/system/bin/linker(64)`. PRoot's static guest loader is installed
as an extracted APK native library so Android can execute its second hop.

UI performance is measured from optimized builds with device Macrobenchmarks,
Perfetto traces, and generated Baseline Profiles. See
[Performance](PERFORMANCE.md) for commands and current results.

## Licensing and redistribution

The uDroid-owned Android shell is MIT-licensed, matching `fs-manager-udroid`.
Packaged PRoot is GPL-2.0 and statically links LGPL-3.0-or-later talloc. The
rootfs installer packages GNU tar and Termux's BSD-licensed libandroid-glob.
The vendored Termux terminal components use Apache-2.0 under Termux's upstream
license exception. The embedded Termux:X11 module is GPLv3, so APKs containing
it are distributed as GPLv3 combined works.

Exact source versions, checksums, patches, and build commands are recorded in
`tools/` and `third_party/`. Binary releases must provide the applicable source
and license texts. See the repository [license](../LICENSE) and
[third-party notices](../THIRD_PARTY_NOTICES.md).
