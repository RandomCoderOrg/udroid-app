# Wayland runtime plan

Status: proposal with embedded Weston checkpoint, 2026-12-12; updated 2026-12-31

## Purpose

uDroid's embedded display is an X11 server (Lorie) presented through an Android
`Surface`. The next display protocol is Wayland: a Linux Wayland compositor in
the PRoot guest, with uDroid owning the Android surface, input, and buffer
transport the same way it does for X11.

This document records the verified baseline, the gaps that make the current
Mali WSI unreliable under a real compositor, and the staged work. It does not
commit to a compositor yet. Phase 0-2 produce the evidence needed for that
decision.

Companion documents:

- [Graphics documentation map](README.md)
- [Wayland-to-Android bridge inventory and decisions](WAYLAND_ANDROID_BRIDGE.md)
- [Embedded X11 runtime architecture](../X11_RUNTIME_ARCHITECTURE.md)
- [Mali SPHAL in uDroid](MALI_SPHAL.md)
- [Android-aware display presenter plan](../ANDROID_AWARE_DISPLAY_PRESENTER_PLAN.md)

## Verified baseline

Nothing here is greenfield. At the time of writing:

| Component | Revision | Wayland state |
| --- | --- | --- |
| `zenFox3/Mali_Termux-WSI` | `87b13eb2af7ca170ba6f392dfc3974149fa76a12` | EGL and Vulkan Wayland WSI exist |
| `SaicharanKandukuri/proot-sphal` | `d0a6bc9ddcba21747b136a7e1d0c9d2ac5c1c1dd` | GLIBC build compiles Wayland WSI and links libwayland |
| `lfdevs/anland-termux` | `d792a738e2464d3c4a090ac2f0cc547fd21fe451` | Patched KWin/Mutter/Weston plus an Android consumer |

The ZenFox Wayland paths are:

- `API/EGL/Scripts/wsi_wayland.c` and `API/EGL/Include/shim_wayland.inc`:
  private `wl_event_queue`, `zwp_linux_dmabuf_v1`, `wl_surface.frame` vsync,
  `wl_egl_window` interop.
- `API/Vulkan/Include/vulkan_wsi_x11.h` (`WSI_WAYLAND`):
  `VK_KHR_wayland_surface`, swapchain, `linux-dmabuf` zero copy, `wl_shm`
  CPU fallback, frame-callback throttle.
- `makefile`: generates the linux-dmabuf protocol with `wayland-scanner` and
  links `-lwayland-client -lwayland-server`.

proot-sphal already builds `vulkan gbm gles gles1 egl gl glu glut glfw cl vg`
with `GLIBC=1` and `SCANNER=/usr/bin/wayland-scanner`. `proot-sphal-run`
exports the ZenFox library path and the libhybris preload but no Wayland
environment.

## Gaps

### EGL Wayland

1. **No `wl_shm` fallback.** `wl_wsi_create` fails without `linux-dmabuf`, and
   `wl_wsi_add_buffer` refuses when `w->dmabuf` is null. A compositor that does
   not advertise dmabuf leaves the application with no EGL window at all.
2. **Blocking roundtrip per buffer.** `wl_wsi_add_buffer` calls
   `wl_display_roundtrip_queue` while creating each buffer. It can deadlock or
   stall when the optional event thread is active.
3. **Single plane, offset zero, one modifier.** The buffer params call hardcodes
   plane 0, offset 0, and a single linear/implicit modifier per format.
4. **No surface scale or transform.** `buffer_scale`, `buffer_transform`,
   `wl_output` scale, and fractional scaling are not read, so HiDPI and rotated
   panels produce wrong geometry or blurry output.
5. **Synchronous presentation.** Each present waits on the previous frame
   callback (up to 100 ms). There is no async present queue as on the XCB path.

### Vulkan Wayland

6. **Legacy dmabuf negotiation.** `dmabuf_ver` is capped at 3, so
   `zwp_linux_dmabuf_v1` v4 dmabuf feedback is never used and the compositor
   cannot tell the client which format/modifier combinations actually work.
7. **One modifier for the whole surface.** `mod_hi`, `mod_lo`, and `have_linear`
   are global, and `create_immed` assumes one plane at offset 0.
8. **AFBC versus linear.** AHardwareBuffer optimal tiling can be compressed
   while the compositor reads it as linear. The upstream README documents this
   corruption and points at `VULKAN_DMABUF=1` or CPU copy as workarounds.
9. **No explicit sync.** Present waits on a GPU fence on the submitting thread,
   there is no `linux-drm-syncobj-v1` timeline, no `wp_presentation` feedback,
   and one thread per surface.

### proot-sphal

- `scripts/proot-sphal-run` does not set `XDG_RUNTIME_DIR` or `WAYLAND_DISPLAY`.
- `scripts/launch-kde.sh` is an X11/KWin-X11 launcher.
- No Wayland socket bind mount or per-session runtime directory.
- Guest Wayland dependencies are absent from the qualification set.
- `libgbm.so.1` (over AHardwareBuffer) and a kernel-less `libdrm.so.2` are now
  packaged. `proot-wayland-run` preloads the DRM interposer by default, so
  `/dev/dri/card*` and `renderD*` open as fake AHardwareBuffer-backed devices.

## Phase 0: nested-Weston spike

Goal: exercise the ZenFox Wayland paths against a real compositor without
changing uDroid. Weston runs nested in the existing X11 desktop. Weston's own
output uses the proven X11 path; every client inside it uses the Wayland path
under test, and Weston's GL renderer imports client dmabufs through EGL.

Harness: `tools/wayland-spike/run-nested-weston.sh`, run **inside the PRoot
guest** (not on Android).

```sh
apt install weston wayland-utils vulkan-tools glmark2-wayland \
  mesa-utils-extra mpv
export DISPLAY=:0
/opt/proot-sphal/bin/proot-sphal-run /vendor/lib64/egl/libGLES_mali.so \
  bash tools/wayland-spike/run-nested-weston.sh
```

The script starts `weston --backend=x11-backend.so`, exports
`WAYLAND_DISPLAY`, then runs, with per-test logs:

| Test | Proves |
| --- | --- |
| `wayland-info` | registry and dmabuf feedback surface |
| `weston-simple-egl` | EGL window creation, swap, frame callbacks |
| `weston-simple-dmabuf-egl` | zero-copy dmabuf import and release |
| `vkcube --wsi wayland` | Vulkan swapchain, acquire/present, resize |
| `glmark2-es2-wayland` | sustained EGL present and buffer reuse |
| `mpv --vo=gpu --gpu-context=wayland` | real dmabuf consumer, format negotiation |

Exit criteria:

- no protocol errors under `WAYLAND_DEBUG=1`;
- correct pixels, no AFBC/linear corruption at 1080p and 720p;
- resize, rotation, and compositor restart survive;
- a 15-minute soak without fd leaks or a stalled frame callback.

The harness result decides which gap is addressed first.

### Phase 0 evidence (2026-12-12)

Weston 14.0.2 on the X11 backend, Mali-G57 MC3, Ubuntu guest under PRoot:

- `wayland-info`, `weston-simple-egl`, `vkcube --wsi wayland`,
  `glmark2-es2-wayland`, and `gtk4-demo` passed.
- EGL advertised 29 dmabuf formats; presentation used `XRGB8888` with
  `modifier=0` (linear) and zero-copy.
- Vulkan ran `ZERO-COPY sync (AHB + linux-dmabuf)`.
- `weston-simple-dmabuf-egl` needed the fake render node; it is a client-side
  `/dev/dri/renderD128` open, not an import-path failure.
- `mpv` was blocked by the packaged `libOpenCL.so.1` exporting only the 1.0
  symbol version while Ubuntu's `libavfilter` requires `OPENCL_1.2`.
- Every client logged one buffer still held at teardown; the fix attaches NULL
  and commits before the bounded release wait.

## Phase 1: harden Mali WSI Wayland

Upstream work in ZenFox's MIT repository, in this order. Each item is small
enough for one pull request.

1. Add a `wl_shm` fallback to the EGL Wayland surface so a compositor without
   dmabuf still yields a working window.
2. Replace the blocking roundtrip in `wl_wsi_add_buffer` with the params
   listener plus a pending slot state.
3. Track a modifier list per format and per plane, with offsets and plane
   count, in both the EGL and Vulkan paths.
4. Bind `zwp_linux_dmabuf_v1` at version 4 and consume dmabuf feedback; select
   the compositor's preferred modifier before allocating.
5. Read `wl_output` scale and transform, and support `buffer_scale`,
   `buffer_transform`, and fractional-scale where advertised.
6. Add an async present worker to the Wayland path, matching the XCB design,
   and move the fence wait off `vkQueuePresentKHR`/`eglSwapBuffers`.
7. Evaluate `linux-drm-syncobj-v1` for explicit acquire/release fences. Keep
   implicit dma-buf sync as the fallback.
8. When the compositor rejects the allocated modifier, fall back to linear
   allocation, then to CPU copy, and log which route was taken.

Acceptance: the Phase 0 matrix passes on Mali-G52, G57, and G78, plus an
Adreno/Turnip device and llvmpipe for the software contract. `WAYLAND_DEBUG=1`
traffic contains no protocol errors.

## Phase 2: proot-sphal Wayland runtime

1. Verify the packaged `libEGL`, `libGLESv2`, and `libvulkan` link libwayland,
   and fail the build if they do not.
2. Add Wayland client, server, EGL, protocols, xkbcommon, and libffi/expat to
   `setup-guest.sh` and to the runtime dependency set.
3. Add `proot-wayland-run`, which creates a private `XDG_RUNTIME_DIR`, exports
   `WAYLAND_DISPLAY`, keeps `DISPLAY` only when Xwayland is expected, and
   validates the socket before exec.
4. Bind the session runtime directory into the guest and document the socket
   path in the launch profile.
5. Add a probe that passes a real dmabuf fd over the Wayland socket through
   PRoot, to establish `SCM_RIGHTS` behavior beyond X11 DRI3.
6. Qualify the packaged fake render node beyond dmabuf clients. It makes
   `weston-simple-dmabuf-egl` and GBM/EGL clients work; a full KMS compositor
   still needs a display backend.
7. Extend `probes/` with a Wayland present probe, and record results in
   `docs/QUALIFICATION.md`.

Acceptance: `wayland-info`, `vkcube --wsi wayland`, and
`weston-simple-dmabuf-egl` pass through `proot-sphal-run`; the XCB and Wayland
present rates are recorded side by side on the same device.

## Phase 3: deferred decision

Do not choose before Phase 0-2 data exists. The candidates:

| Candidate | Strength | Cost |
| --- | --- | --- |
| Anland-compatible host | Full Plasma/GNOME quickly, proven protocol | GPL-3, patched compositor binaries per distro, daemon replacement |
| Embedded Weston with a uDroid backend | MIT, Xwayland, moderate scope | No KDE/GNOME, Weston-specific backend |
| In-app Wayland compositor | Best UX, per-window `ASurfaceControl`, symmetric with Lorie | Largest implementation and correctness surface |

DroidDeck is not a candidate component. It is a GPL-3 product whose own notes
show KWin Wayland, gamescope, MaliBridge, and a render node bound from
`/dev/mali0`. It is evidence that the model works on Mali, not a reusable
Wayland stack.

Decision criteria, in order: correct pixels on all devices, input/IME and
clipboard parity with the X11 session, fd and buffer lifetime under PRoot,
then maintenance cost, then desktop-environment coverage.

## Embedded Weston host-backend checkpoint (2026-12-31)

The first Wayland checkpoint chooses embedded Weston 14.0.2 with a minimal
uDroid Android output backend, keeping X11/Lorie as the default and fallback.
The compositor is compiled statically into `libudroid_wayland.so` with the
Pixman renderer and kiosk shell; Wayland dependencies are pinned in
`tools/wayland-packages.tsv` and xkeyboard-config is staged in each runtime
pack under `runtime/<abi>/xkb`.

The app runs embedded Weston in a dedicated `:wayland` service. The
experimental `WaylandSessionActivity` presents its Android `Surface` and
forwards pointer, touch, and key input over Binder. Guest clients connect to
the session runtime directory bind-mounted at `/tmp/udroid-wayland` with
`WAYLAND_DISPLAY=wayland-0`; the preview test client is
`/usr/bin/weston-simple-shm`.

Verified on a connected Samsung SM-M326B (Android 13, arm64):

- the kiosk-shell background renders on the Android `Surface`;
- the `wayland-0` socket appears and `weston-simple-shm` renders through
  PRoot;
- pointer clicks/motion and XKB keyboard events reach a guest Wayland client;
- stopping the activity (finish/Back) removes the socket cleanly; later
  checkpoints preserve the compositor/guest processes across backgrounding
  and reattach the Android surface on return.

This checkpoint is CPU-shared-memory only and originally forced a repaint
tick (later removed by damage-driven frame scheduling); it is not yet a general
desktop session or a replacement for the X11 path. GPU/DMA-BUF presentation,
native input parity, and Xwayland remain follow-up work.

## Non-goals

- Replacing the X11 session. Both protocols must coexist.
- Device-specific bypasses outside the existing graphics profile mechanism.
- Promising Wayland desktop coverage before Phase 0 evidence exists.

## Risks

- **AFBC versus linear modifiers.** The dominant corruption source. Must be
  solved by negotiation, not by a global environment variable.
- **Render node and GBM expectations.** KWin and Weston expect a DRM device.
  The packaged fake `libdrm.so.2` and GBM-over-AHardwareBuffer cover client
  allocation, but compositor backend startup on that pair is not qualified.
- **fd passing through PRoot.** Wayland commits carry fds continuously. X11
  DRI3 proves the mechanism works, but it needs a dedicated soak test.
- **Loader mixing.** ZenFox's EGL shim must not be loaded with the guest Mesa
  `libGLESv2` in the same process.
- **License coupling.** Adopting Anland's consumer protocol pulls in GPL-3
  compositor binaries and their release cadence.
