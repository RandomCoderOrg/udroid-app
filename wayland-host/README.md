# wayland-host

App-agnostic Android Wayland host library extracted from uDroid.

## What is reusable

- `WaylandDisplayView` — Android `SurfaceView` + pointer/touch/keyboard/IME
  and `DragEvent` bridge (cross-app URI drop permissions requested via the
  host `Activity`, and `startGuestDrag()` for guest-originated system drags)
- `WaylandCursorOverlayView` — host cursor overlay for client cursor visibility
- `WaylandClipboardProvider` — read-only `content://` provider for rich media paste
- `WaylandServerService` — isolated compositor process and Binder protocol
- `WaylandServerController` / `WaylandServerProtocol` — host-side session client
- `WaylandNativeBridge` + native JNI entry points
- `WaylandRuntimePaths` — configurable runtime/socket/XKB path resolution
- `WaylandHostNativeLibraries` — pluggable native library loader
- `WaylandHostJournal` — optional host event sink

The manifest of this library declares the `:wayland` service and
`${applicationId}.waylandclipboard` provider, so host apps only need to add the
Gradle dependency and their own Activity/UI.

## Host integration points

```kotlin
WaylandHostNativeLibraries.loader = { context, name ->
    // Optional: host-specific library packaging/linker policy.
    // Defaults to System.loadLibrary(name).
}

WaylandRuntimePaths.runtimeDirectoryResolver = { context ->
    // Optional override; defaults to filesDir/runtime/wayland.
    File(context.filesDir, "runtime/wayland")
}

WaylandRuntimePaths.xkbRootResolver = { context, rootfs ->
    // Optional override; defaults to XKB data in the runtime pack layout
    // or rootfs/usr/share/X11/xkb.
}

val controller = WaylandServerController(
    context = context,
    journal = object : WaylandHostJournal { /* optional logging */ },
)
```

The host app supplies:

- guest rootfs/container launch mechanism (PRoot, chroot, VM, etc.)
- rootfs registry and app/command launchers
- UI around `WaylandDisplayView` and `WaylandCursorOverlayView`
- clipboard/media staging policy (the provider serves files from
  `cacheDir/wayland-clipboard`)
- optional `WaylandHostJournal` implementation

## Adding a compositor backend

The native host layer (`tools/wayland-embed/udroid_wayland.c`) only owns the
Android event queue, JNI bridge, Wayland display creation, socket setup, and
backend dispatch. It contains no libweston includes or types.

A compositor backend implements `struct uwayland_backend_ops` from
`tools/wayland-embed/uwayland_backend.h` (output/start/stop/update surface,
input injection, clipboard/text callbacks, and drag begin/move/drop/cancel
hooks) and is registered in
`tools/wayland-embed/backend_registry.c`. The Weston implementation lives in
`backends/weston/` (entry `backend_weston.c`) and is selected by default; `UWAYLAND_BACKEND` can select
another compiled backend by name.

See `docs/graphics/WAYLAND_ANDROID_BRIDGE.md` for the current protocol bridges
and probe evidence.
