# Third-party notices

The repository includes reproducible Android builds of the following
third-party components.

## PRoot

- Project: <https://github.com/termux/proot>
- Version: `5.1.107.101` plus upstream revision
  [`48c903d`](https://github.com/termux/proot/commit/48c903d54f1842eca0d3c00267b6de92cecdd740)
- Source archive SHA-256:
  `1c0fdfd978f05b75aab9f403fbf964d7fbd9272aae378fd6289332747c9da805`
- License: GNU General Public License version 2
- Local patch set: `patches/proot`

## talloc

- Project: <https://talloc.samba.org/>
- Version: `2.4.3`
- Source archive SHA-256:
  `dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd`
- License: GNU Lesser General Public License version 3 or later

`tools/build-proot-assets.sh` downloads the pinned source archives, verifies
the hashes, applies the recorded patches, and builds the checked-in binaries.
Release packaging must provide the applicable full license texts and complete
corresponding source alongside binary downloads.

## GNU tar and libandroid-glob

- GNU tar project: <https://www.gnu.org/software/tar/>
- GNU tar version: `1.35`
- GNU tar source archive SHA-256:
  `4d62ff37342ec7aed748535323930c7cf94acf71c3591882b26a7ea50f3edc16`
- GNU tar license: GNU General Public License version 3 or later
- libandroid-glob project:
  <https://github.com/termux/termux-packages/tree/fea50ba4649e6fddd1861741402c0aafa63411f2/packages/libandroid-glob>
- libandroid-glob version: `0.6`, revision `3`
- libandroid-glob license: BSD 3-Clause

`tools/build-gnu-tar-assets.sh` reproduces the checked-in Android helpers from
the pinned sources. The helper is intentionally private to uDroid; it does not
assume Termux's application id or prefix. It provides the
`--delay-directory-restore` behavior required by PRoot-Distro archives such as
Arch Linux, whose read-only directory modes must be applied after their
contents have been extracted.

## Termux terminal emulator and view

- Project: <https://github.com/termux/termux-app>
- Version: `v0.118.3`
- Imported paths: `terminal-emulator` and `terminal-view`
- License: Apache License 2.0, as identified by the exception in Termux's
  upstream `LICENSE.md`
- Upstream license record: `third_party/termux/LICENSE.md`
- Local change record: `third_party/termux/README.udroid.md`

Only the reusable terminal emulator and view modules are included. Other
Termux application code is not part of this checkpoint. The source is built
inside this Gradle project so the APK and its native PTY bridge are
reproducible from the checked-in tree.

## Terminal color profiles

- Project: <https://github.com/termux/termux-styling>
- Source commit: `79338cb19f4b86cae4d2e81e6de60ba7f613bb9b`
- Imported profiles: Catppuccin Mocha, Gruvbox Dark, Nord, Tokyo Night,
  Rosé Pine, and Ubuntu
- License: GNU General Public License version 3

The built-in values follow the corresponding Termux:Styling color profile
files. Theme names may identify their respective upstream projects.

## Termux:X11

- Project: <https://github.com/termux/termux-x11>
- Version: `13d796df32cb83b35921b6263f724ced82d7a03c` (`v1.03.06`)
- Imported module: `lorie`, including its pinned native Xorg dependencies
- License: GNU General Public License version 3
- Upstream license record: `third_party/termux-x11/LICENSE`
- Integration design: `docs/X11_RUNTIME_ARCHITECTURE.md`
- Local patch set: `patches/termux-x11`

The Termux:X11 module is linked into the uDroid APK, and its native
`libXlorie.so` is distributed in the uDroid runtime pack. Consequently,
distributed APKs containing this module are GPLv3 combined works. uDroid-authored
files retain their existing MIT grants and may also be distributed under GPLv3
as part of the combined application. Complete corresponding source includes
this repository and all recursively pinned Termux:X11 submodules.

## Embedded Weston and Wayland runtime

- Weston project: <https://gitlab.freedesktop.org/wayland/weston>
- Weston version: `14.0.2`
- Weston source archive SHA-256:
  `633f4e0f232ad150300c95ffcbc646fedf1349487bf389dbd2045fa69013d6e2`
- Weston license: MIT
- Local patch set: `patches/weston`
- Local Android backend and embedding sources: `tools/wayland-embed`
- Reproducible build script: `tools/build-wayland-assets.sh`

Weston is compiled statically into the `libudroid_wayland.so` JNI library for
each runtime-pack ABI, with Pixman rendering and a minimal uDroid Android
output backend. The `libudroid_wayland.so` binary is distributed in the uDroid
runtime pack and APK. It also embeds the upstream kiosk shell.

The host `wayland-scanner` used during that build comes from:

- Wayland project: <https://wayland.freedesktop.org/>
- Wayland version: `1.26.0`
- Wayland source archive SHA-256:
  `56b3a985cbfe17a926e3bcf037e4d374f44eaa33f3a4b364549dddf0d324cebc`
- Wayland license: MIT

The Android runtime builds of Wayland client/server libraries, XKB, Pixman,
libdrm, libffi, libandroid-support, and xkeyboard-config data are repackaged
from pinned Termux packages:

- Binary package repository: <https://packages.termux.dev/apt/termux-main/>
  and <https://packages.termux.dev/apt/termux-x11/>
- Package versions and SHA-256 values: `tools/wayland-packages.tsv`
- Repackaging script: `tools/build-wayland-assets.sh`
- Included packages and versions:
  `libwayland 1.26.0`, `libwayland-protocols 1.49`,
  `libpixman 0.46.4-1`, `libdrm 2.4.134`, `libffi 3.8.3`,
  `libandroid-support 29-1`, `libxkbcommon 1.13.3`,
  `xkeyboard-config 2.49`
- Licenses as recorded by the Termux package metadata: MIT, except
  `libandroid-support` (Apache-2.0, MIT) and `xkeyboard-config`
  (HPND, MIT)

The pinned manifest records every input package, repository path, and archive
checksum used for all supported ABIs. Individual packages retain their
upstream licenses.

## PulseAudio and Termux runtime libraries

- PulseAudio project: <https://www.freedesktop.org/wiki/Software/PulseAudio/>
- PulseAudio version: `17.0`, Termux package revision `3`
- Binary package repository: <https://packages.termux.dev/apt/termux-main/>
- Package versions and SHA-256 values: `tools/pulseaudio-packages.tsv`
- Repackaging script: `tools/build-pulseaudio-assets.sh`
- PulseAudio license: GNU Lesser General Public License version 2.1 or later

The uDroid runtime pack contains a compact relocation of the official Termux
PulseAudio runtime. It includes only the daemon, native TCP protocol, OpenSL ES
sink/source modules, and their required shared libraries. uDroid does not
expose PulseAudio beyond authenticated device-local loopback. The pinned
manifest records every input package, version, repository path, and archive
checksum used for all supported ABIs.
The individual dependency packages retain their upstream licenses.

## PRoot-Distro rootfs recipes

- Project: <https://github.com/termux/proot-distro>
- Recipe release: `v4.34.2`
- Recipe commit: `deb3abd32f233605b51baf6726ba70ad9ca57c57`
- License: GNU General Public License version 3
- Local catalogue:
  `app/src/main/java/org/randomcoder/udroid/catalog/ProotDistroArchiveCatalog.kt`

uDroid does not bundle these distribution archives in the APK. It packages
their pinned upstream URLs and SHA-256 values and downloads a selected archive
at runtime. Current PRoot-Distro has moved to arbitrary OCI image installation;
the pinned archive recipes remain intentionally separate from future registry
search support.

## XZ for Java

- Project: <https://tukaani.org/xz/java.html>
- Version: `1.12`
- License: BSD Zero Clause License

XZ for Java streams pinned PRoot-Distro `.tar.xz` root filesystems into the
existing PRoot-aware tar extraction path.

## Distribution marks

- Project: <https://github.com/simple-icons/simple-icons>
- Version: `16.21.0`
- Project license: CC0 1.0
- Included marks: Ubuntu, Debian, Arch Linux, Alpine Linux, and Void Linux

The vector paths and brand colors identify their respective distributions.
Distribution names and marks may be trademarks of their respective owners;
Simple Icons' legal disclaimer applies.
