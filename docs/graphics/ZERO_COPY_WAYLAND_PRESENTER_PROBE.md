# Zero-copy Wayland presenter probe

Status: Phase 1 app-side probe verified, 2027-01-01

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

Representative native log:

```text
capabilities: ahbImage=1 nativeFence=1 waitSync=1 glOesEglImage=1 renderer=Mali-G57 MC3 egl=Android/1.4 Android META-EGL
configured output=720x1600 source=720x1600 logical=384x853 scale=1.875 transform=0 stride=768 usage=0x300 format=1
frame=60 output=720x1600 source=720x1600 logical=384x853 scale=1.875 transform=0 stride=768 zeroCopy=true cpuCopyBytes=0 anativeWindowLocks=0 glTexSubImage2DCalls=0 dmaBufSyncCalls=0 ahbLockCalls=0 acquireFences=60 releaseFences=60
```

## Reproduce

```sh
./gradlew :app:assembleDev
adb install -r app/build/outputs/apk/dev/app-dev.apk
python3 tools/zerocopy-probe.py --serial <device>
```

Unit coverage for the probe geometry is in
`app/src/test/java/org/randomcoder/udroid/zerocopy/ZeroCopyProbeGeometryTest.kt`.

## Next gates

1. Add same-UID AHardwareBuffer handle transport and explicit producer/consumer
   fences, replacing the in-process producer while keeping the same presenter
   geometry contract.
2. Move the GPU path into embedded Weston's output renderer and keep the
   Pixman/SHM fallback as the explicit non-accelerated route.
3. Advertise/im-port guest `linux-dmabuf` or an AHB-backed Wayland buffer
   adapter only after metadata validation and release-fence retirement pass.
4. Qualify real Debian Trixie/Obsidian clients across scale/rotation and
   lifecycle stress.

This probe does not yet claim guest acceleration, compositor GL integration,
direct `SurfaceControl` scanout, or KWin/Plasma qualification.
