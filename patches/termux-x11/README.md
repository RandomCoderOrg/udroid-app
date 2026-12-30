# Embedded Termux:X11 patch stack

`tools/prepare-termux-x11-source.sh` applies the uDroid patches to pinned
Termux:X11 commit `13d796d` (`v1.03.06`). The patches are repo-relative and
apply directly at `third_party/termux-x11`; upstream's CMake build applies its
own submodule patches afterwards.

The stack was reduced from 21 patches to 3 component patches after checking
upstream v1.03.06:

- GPU Present copy offload was removed upstream (`a3c9c20`), so uDroid no
  longer carries GPU-copy, detached-renderer, damage-ordering, ownership, or
  incoherence-probe patches.
- DRI3 AHB content semantics, logical pixmap size, undersized-AHB rejection,
  and AHB release-on-failure are upstream (`11f98a5`, `4f706f3`, `67753a7`,
  `ccc6218`).
- Upstream now samples importable DMA-BUFs directly and probes/caches the
  import route, so the capture-side route probe is no longer needed.
- The xserver patch idempotence and Android `Xlocale.h` patches were tied to
  the old source tree and are no longer required.

## Production patches

| Patch | Purpose |
| --- | --- |
| `0001-udroid-embedding-and-input.patch` | Registers uDroid JNI entry points on `X11NativeBridge`/`X11DisplayView`, starts the X server without Termux's Java host or TCP knock listener, forwards picture and cursor surfaces to the server process, and batches multi-contact touch frames into one ordered event. |
| `0002-udroid-buffer-transport.patch` | Synchronizes DMA-BUF CPU reads/writes (`DMA_BUF_IOCTL_SYNC`) for GL upload and EXA access, exposes the external-OES sampling texture, publishes `_UDROID_X11_BUFFER_TRANSPORT` and DRI3 modifiers, bounds the AHB socket handshake, and implements standard DRI3 pixmap export. |
| `0003-udroid-renderer.patch` | Adds external-OES sampling programs to the C++ renderer and ATrace slices around draw, fence, and swap. |

## Validation

Run source preparation twice to check idempotence:

```sh
./tools/prepare-termux-x11-source.sh
./tools/prepare-termux-x11-source.sh
```

A fresh checkout must also build `tools/build-runtime-pack.sh` (which generates
the Termux:X11 AIDL native headers and passes the loader/application id to
CMake) and the APK build.
