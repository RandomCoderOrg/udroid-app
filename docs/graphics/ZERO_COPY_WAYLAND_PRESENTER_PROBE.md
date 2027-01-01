# Zero-copy Wayland presenter probe

Status: Phase 1 app-side probe and Phase 2 same-UID external AHB transport verified, 2027-01-01

## Goal

Prove the Android-side zero-copy boundary before wiring guest DMA-BUF or
changing the compositor:

```text
AHardwareBuffer source
  -> EGLImage (EGL_ANDROID_image_native_buffer)
  -> GLES producer draw + GPU sampler
  -> output transform / fractional scale viewport
  -> EGLSurface -> SurfaceFlinger
```

The path must keep **zero CPU pixel copies** and produce correct geometry at
Desktop `1×`, Mobile fractional scales `1.875×`/`2.625×`, and output transforms
`0/1/2/3`.

This probe is intentionally independent of the existing gfxstream presenter
(`AhbSurfacePresenterView`) and its presentation/scaling path. It reuses only
Android public EGL/AHardwareBuffer/native-fence APIs and the same-UID transport
design will be added in a later phase.

## Implementation

- `app/src/main/cpp/zero_copy_probe.cpp`
  - allocates one linear `AHardwareBuffer` (`R8G8B8A8_UNORM`,
    `GPU_COLOR_OUTPUT | GPU_SAMPLED_IMAGE`),
  - imports it as an `EGLImage` into a GLES2 texture/FBO,
  - renders a deterministic corner/checker pattern on GPU,
  - exports and waits on `EGL_ANDROID_native_fence_sync` acquire/release fences
    with `EGL_KHR_wait_sync`,
  - samples the same AHB texture into the Android `EGLSurface` with explicit
    shader transform mapping (normal/90/180/270),
  - reports `zeroCopy=true` and explicit zero counters for CPU copies,
    `ANativeWindow_lock`, `glTexSubImage2D`, `DMA_BUF_IOCTL_SYNC`, and
    `AHardwareBuffer_lock`.
- `app/src/main/java/org/randomcoder/udroid/zerocopy/ZeroCopyProbeGeometry.kt`
  defines the source/logical/output geometry and expected corner mapping.
- `app/src/dev/java/org/randomcoder/udroid/zerocopy/`
  contains the dev-only Activity/SurfaceView (`ZeroCopyPresenterProbeActivity`),
  exported only in the dev manifest.
- `tools/zerocopy-probe.py` launches the dev probe matrix, validates native
  geometry/counter logs, captures raw Android screencaps, and checks the
  expected corner/center colors.

The probe accepts `scale` and `transform` intent extras and an `overlay` flag.
The output Surface is fullscreen so the probe pattern covers the same physical
surface that a Wayland output would occupy.

## Phase 2: same-UID external AHB transport

The presenter now also supports a separate producer process with the same
Android UID:

```text
:zerocopy_producer (separate process, same UID)
  EGL/GLES render into AHardwareBuffer
    -> unix SOCK_SEQPACKET: REGISTER_BUFFER + AHardwareBuffer_sendHandleToUnixSocket
    -> ACQUIRE_FENCE + sync_file fd
  main process presenter
    -> AHardwareBuffer_recvHandleFromUnixSocket -> EGLImage/GLES sample
    -> RELEASE_FENCE + sync_file fd
  producer
    -> waits release fence on GPU, sends REUSE_READY, renders next frame
```

- The listener uses an app-private Unix socket with mode `0600`; accepted and
  connecting peers are checked with `SO_PEERCRED` and must match the app UID.
- `UDROID_AHB_REGISTER_BUFFER`, `ACQUIRE_FENCE`, `RELEASE_FENCE`, and
  `REUSE_READY` from `app/src/main/cpp/ahb_transport_protocol.h` carry fixed
  resource/generation/frame identities. The presenter rejects malformed,
  stale, duplicate, or out-of-order packets.
- Both producer and presenter export/import `EGL_ANDROID_native_fence_sync`
  descriptors and use `EGL_KHR_wait_sync`; the producer waits on the returned
  release fence before writing into the AHB again.
- The producer is a dev-only Android service declared in the
  `:zerocopy_producer` process (`ZeroCopyProducerService`), started by the
  probe Activity after Surface geometry is known. Live scale/transform
  changes and background/resume reconnect the producer over the same listener.
- The presenter geometry/transform contract is unchanged: the received AHB
  dimensions are validated against the expected `sourceWidth/sourceHeight`,
  and the same shader/viewport path is used as Phase 1.

`python3 tools/zerocopy-probe.py --serial <device> --external` verifies:
- current producer and presenter PIDs differ while their UIDs match;
- producer and presenter both report `zeroCopy=true` and all CPU-copy counters
  are zero;
- presenter logs `transport=external`, matching peer UID, resource/generation,
  and a completed `acquire -> release -> reuseReady` cycle;
- all 12 scale/transform screenshot checks pass.

## Android API contract cross-check

Checked against the official Android NDK `AHardwareBuffer` reference and
Khronos EGL extension specifications before extending this probe into Phase 3:

- **Handle socket APIs**: `AHardwareBuffer_sendHandleToUnixSocket()` and
  `AHardwareBuffer_recvHandleFromUnixSocket()` are available since API 26
  (matching `minSdk = 26`). The contract is an `AF_UNIX` socket. AOSP flattens
  one `GraphicBuffer` and sends it as one `sendmsg` message with SCM_RIGHTS;
  the receiver consumes one `recvmsg` message. The probe uses
  `SOCK_SEQPACKET` so the metadata packet (`ahb_transport_protocol.h`) and the
  handle message remain distinct messages; a stream socket would require an
  additional framing protocol for the handle payload.
- **Same-UID security is our layer**: the official API docs do not specify
  cross-UID authorization for these helpers. The probe therefore uses an
  app-private `0600` socket and checks `SO_PEERCRED` UID equality on both
  sides, rejecting other processes.
- **Reference ownership**:
  - `AHardwareBuffer_allocate()` returns a reference count of 1.
  - sending a handle does not consume the sender reference;
  - receiving a handle acquires a new reference, so the presenter must call
    `AHardwareBuffer_release()` after destroying the EGLImage;
  - the producer releases its allocation during teardown.
  The probe releases the AHB after `eglDestroyImageKHR()`.
- **Format and usage**: `R8G8B8A8_UNORM` maps to GL_RGBA8; the probe allocates
  with `GPU_COLOR_OUTPUT`/`GPU_FRAMEBUFFER` and `GPU_SAMPLED_IMAGE`, matching
  producer FBO writes and presenter texture sampling. CPU usage flags are not
  requested or used. `AHardwareBuffer_isSupported()` is queried when the symbol
  is available (API 29+); API 26 still relies on allocation failure.
- **Stride units**: `AHardwareBuffer_Desc.stride` is a row stride in *pixels*
  (`768` at width 720), not bytes. The probe logs it as diagnostic metadata and
  lets EGL import the actual buffer layout; it never does CPU row addressing.
- **EGLImage path**: `eglGetNativeClientBufferANDROID()` plus
  `EGL_ANDROID_image_native_buffer` with `EGL_NO_CONTEXT` creates the image;
  the AHB is held until `eglDestroyImageKHR()` completes. Capability startup
  checks `EGL_KHR_image_base`, `EGL_ANDROID_image_native_buffer`,
  `EGL_ANDROID_get_native_client_buffer`, and `GL_OES_EGL_image`.
- **Native fence ownership**: `EGL_ANDROID_native_fence_sync` requires
  `eglCreateSyncKHR()` with `EGL_SYNC_NATIVE_FENCE_FD_ANDROID` to take
  ownership of an incoming FD; `eglDestroySyncKHR()` closes that FD.
  `eglDupNativeFenceFDANDROID()` returns an owned duplicate, which the socket
  transport copies and the caller closes. `eglWaitSyncKHR()` is only valid on a
  current context and requires `EGL_KHR_wait_sync` with `GL_OES_EGL_sync` for
  GLES; startup now gates all of those extensions instead of relying only on
  function pointers.
- **Lifetime / blocking behavior**: `AHardwareBuffer_recvHandleFromUnixSocket()`
  blocks until one message arrives. The presenter only calls it after polling
  the socket readable in the `WAIT_REGISTER_HANDLE` state, keeping the frame
  callback non-blocking. AOSP's send helper uses `sendmsg(..., 0)` without
  `MSG_NOSIGNAL`; the producer process ignores `SIGPIPE` so a disconnected
  presenter becomes a normal transport error.
- **Runtime ordering**: acquire and release synchronization is explicit; the
  producer waits on the presenter release fence before writing the AHB again
  and reports `REUSE_READY` before the next `ACQUIRE_FENCE`. No platform API
  contract is relied on for implicit AHB cross-process ordering.

## Device evidence

Device: Samsung SM-M326B (Android 13, arm64, Mali-G57 MC3, Android META-EGL
Android 1.4).

Capabilities reported by native startup:

```text
ahbImage=1 nativeFence=1 waitSync=1 glOesEglImage=1
renderer=Mali-G57 MC3 egl=Android/1.4 Android META-EGL
```

`python3 tools/zerocopy-probe.py --serial RZCT20M4W8A` passed all 12
configurations:

- scales: `1.0`, `1.875`, `2.625`
- transforms: `0`, `1`, `2`, `3`
- output `720x1600`; source dimensions transpose for 90/270; logical size is
  `floor(source / scale)`
- corner markers matched the expected rotated source corners and the center
  marker stayed centered for every configuration
- every frame log reported `zeroCopy=true cpuCopyBytes=0
  anativeWindowLocks=0 glTexSubImage2DCalls=0 dmaBufSyncCalls=0 ahbLockCalls=0`

Additional lifecycle checks on the same device:

- rotating the device resized the probe output between `720x1600` and
  `1600x720`, recreated the source AHB with the new stride, and kept the
  pattern correctly scaled/rotated;
- backgrounding/resuming the Activity and updating scale/transform through
  `onNewIntent` kept the zero-copy path active.

External transport (`--external`) passed the same 12-configuration matrix on
RZCT20M4W8A/SM-M326B:
- presenter PID and producer PID differed, both in the `u0_a318` UID;
- `transport connected peerUid=10318`, received `720x1600`/`1600x720` linear
  AHBs with stride `768`/`1664`;
- first frame and reuse cycles logged `acquireFencesSent=60
  releaseFencesWaited=59 reuseReadySent=59` on the producer and
  `acquireFences=60 releaseFences=60 reuseReady=59 transportFailures=0` on
  the presenter;
- live `scale/transform` update and background/resume reconnected cleanly
  with no transport failure.

Representative native log:

```text
capabilities: ahbImage=1 nativeFence=1 waitSync=1 imageBase=1 getNativeBuffer=1 glOesEglImage=1 glOesEglSync=1 renderer=Mali-G57 MC3 egl=Android/1.4 Android META-EGL transport=internal
configured output=720x1600 source=720x1600 logical=384x853 scale=1.875 transform=0 stride=768 mode=internal usage=0x300 format=1
frame=60 output=720x1600 source=720x1600 logical=384x853 scale=1.875 transform=0 stride=768 transport=internal peerUid=-1 resource=0 generation=0 zeroCopy=true cpuCopyBytes=0 anativeWindowLocks=0 glTexSubImage2DCalls=0 dmaBufSyncCalls=0 ahbLockCalls=0 acquireFences=60 releaseFences=60 reuseReady=0 transportFailures=0
```

## Reproduce

```sh
./gradlew :app:assembleDev
adb install -r app/build/outputs/apk/dev/app-dev.apk
python3 tools/zerocopy-probe.py --serial <device>
# Phase 2 external producer process:
python3 tools/zerocopy-probe.py --serial <device> --external
```

Unit coverage for the probe geometry is in
`app/src/test/java/org/randomcoder/udroid/zerocopy/ZeroCopyProbeGeometryTest.kt`.

## Next gates

1. Move the GPU path into embedded Weston's output renderer and keep the
   Pixman/SHM fallback as the explicit non-accelerated route.
2. Connect the guest GPU producer to the same AHB transport (or an AHB-backed
   Wayland buffer adapter); advertise `linux-dmabuf` only after format/modifier
   negotiation and fence/reuse ordering pass end to end.
3. Qualify real Debian Trixie/Obsidian clients across scale/rotation,
   compositor lifecycle, and stale-buffer/crash recovery.

This probe does not yet claim guest acceleration, compositor GL integration,
direct `SurfaceControl` scanout, or KWin/Plasma qualification.
