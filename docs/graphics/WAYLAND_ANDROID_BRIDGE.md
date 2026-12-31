# Wayland-to-Android bridge plan

Status: implementation checkpoint, 2026-12-31

This document tracks the Wayland protocols needed to make guest Wayland
clients behave like normal interactive Android applications inside uDroid.
It is a living record: for every feature, the chosen bridge method and the
probe evidence are recorded under
[Implementation decisions and probes](#implementation-decisions-and-probes).

The first embedded-Weston checkpoint proved surface presentation, the private
Wayland socket, `weston-simple-shm`, basic pointer/key injection, and clean
compositor restart. This checkpoint adds the Android interaction bridges:
direct touch, scroll, IME/text input, clipboard text, cursor overlay, and
surface resize/detach/reattach without restarting the compositor.

## Scope

The target is a single fullscreen Android `SurfaceView` hosting the guest
Wayland session:

- tap/click where the user touches, drag, scroll, and physical keyboard input
- Android soft keyboard/IME composing, committing, deleting, and actions
- text copy/paste between Android `ClipboardManager` and Wayland selections
- visible pointer/cursor and logical display resize/rotation without killing
  the compositor
- attach/detach/reattach of the Android `Surface` while the Wayland session
  and guest applications continue running

Not in this checkpoint:

- per-Wayland-surface Android `SurfaceControl` windows or Compose semantics
- Android accessibility/AT-SPI translation
- Wayland drag-and-drop, image/file clipboard, or rich HTML clipboard
- a separate guest Wayland input-method client (fcitx/ibus) or Xwayland

## Protocol inventory

### Existing protocols already supplied by embedded Weston

These are already present in `libudroid_wayland.so` or the Wayland client
libraries and need an Android adapter rather than a new global.

| Protocol | Interface(s) | Android/use target | Current status |
| --- | --- | --- | --- |
| Wayland core compositor | `wl_compositor`, `wl_surface`, `wl_subcompositor`, `wl_shm` | `SurfaceView`/`ANativeWindow` presentation | Working preview |
| xdg shell / kiosk shell | `xdg_wm_base`, `xdg_surface`, `xdg_toplevel` | Fullscreen guest surface policy | Working |
| Input seat | `wl_seat`, `wl_pointer`, `wl_keyboard`, `wl_touch` | `MotionEvent`, `KeyEvent`, pointer/button/axis/touch events | Pointer absolute/relative/button/axis and keyboard bridged; multi-touch touch protocol not yet bridged |
| Text input v3 | `zwp_text_input_manager_v3`, `zwp_text_input_v3` | Android IME `InputConnection`/`EditorInfo` | Implemented in `tools/wayland-embed/text_input.c` |
| Text input v1 | `zwp_text_input_manager_v1`, `zwp_text_input_v1` | Legacy client IME fallback | Implemented in `tools/wayland-embed/text_input.c` |
| Input method v1 | `zwp_input_method_manager_v1`, `zwp_input_method_v1` | Only needed if a guest Wayland IME client is used | Not exposed; host is the IME endpoint |
| Data device | `wl_data_device_manager` v3, `wl_data_device`, `wl_data_source`, `wl_data_offer` | `ClipboardManager` text copy/paste | Text selection bridged; DnD/rich MIME not yet |
| Output | `wl_output` | Display size, scale, transform, refresh | Dynamic resize bridged; scale/fractional scale not yet |
| Viewporter | `wp_viewporter` | Fractional/scaled guest output later | Available; not bridged |
| Presentation | `wp_presentation` | Frame feedback and pacing | Available; not used by Android backend |
| DMA-BUF | `zwp_linux_dmabuf_v1` | Zero-copy GPU buffers | Enabled by build; Pixman backend/Android presenter remain SHM-only |
| Pointer constraints / relative pointer | `zwp_pointer_constraints_v1`, `zwp_relative_pointer_v1` | Games, pointer lock | Available; not wired |
| Cursor shape | `wp_cursor_shape_v1` | Android cursor icon hint | Present in wayland-protocols; cursor surface rendering relies on Weston; Android overlay is fallback |

### Protocols/features added or bridged in this checkpoint

| Feature | Protocol(s) | Android API / direction | Status |
| --- | --- | --- | --- |
| Absolute tap/drag | `wl_pointer` absolute motion/button | `MotionEvent` XY -> absolute motion + button press/release | Implemented; direct-touch default |
| Scroll | `wl_pointer.axis` (`axis_source` finger) | Two-finger centroid delta -> pointer axis | Implemented; multi-touch adb probe pending |
| Physical keyboard | `wl_keyboard` keymap/modifiers/key/repeat_info | `KeyEvent` scanCode/keyCode/meta -> evdev key | Implemented; expanded key map |
| Cursor overlay | pointer position + fallback drawing; Weston `wl_pointer.set_cursor` | Android overlay ring/view in trackpad mode | Implemented fallback; client cursor surfaces render through Weston |
| Text input / IME | `zwp_text_input_v3` (manager v2 + v1 fallback) | `InputConnection`, `EditorInfo`, `InputMethodManager` -> enter/leave, preedit, commit, delete, action | Implemented |
| Clipboard text | `wl_data_device` selection | `ClipboardManager`/`ClipData`; async pipe transfer; text/plain;charset=utf-8 | Implemented both directions, text only |
| Dynamic resize/rotation | `wl_output` mode + `weston_output_mode_set_native` | `Surface` size change -> output mode switch, Pixman renderbuffer recreate | Implemented; compositor PID survives rotation |
| Surface detach/reattach | Android `Surface` lifecycle | `surfaceDestroyed` detaches `ANativeWindow`; `surfaceCreated/Changed` reattaches and resizes | Implemented; session socket remains alive |

### Notes on the text-input protocol direction

The host plays the role of both **text-input compositor** and **input method**
for Android:

1. The guest client binds `zwp_text_input_manager_v3`, gets a
   `zwp_text_input_v3`, calls `enable`, commits content type/surrounding text/
   cursor rectangle, and later receives `enter`, `preedit_string`,
   `commit_string`, `delete_surrounding_text`, `action`, and `done` events.
   Legacy clients use `zwp_text_input_manager_v1`/`zwp_text_input_v1`.
2. The Android `WaylandDisplayView` exposes a `WaylandInputConnection` backed
   by `InputMethodManager`. Android IME text is queued to the compositor thread
   and translated into text-input events for the focused text input.
3. `zwp_input_method_v1`/v2 is not required for this path because the host
   itself implements the IME endpoint. A guest IME client (fcitx/ibus) remains
   a separate future mode.

Weston 14's built-in `frontend/text-backend.c` implements the legacy
`zwp_text_input_v1`/input-method-v1 path and launches an input-method process.
It is excluded from the Android build (`frontend/` is skipped). We implemented
our own focused v1/v3 bridges in `tools/wayland-embed/text_input.c` instead.

## Bridge architecture

The Android UI and the compositor run in different processes:

```text
Android UI / Compose Activity (main process)
  |  Binder (WaylandServerProtocol v2 Messages)
  v
:wayland service (app-private process)
  |  JNI + thread-safe wakeup pipe queue
  v
compositor thread (libweston + Android output backend)
  |  Wayland socket bind-mounted into PRoot at /tmp/udroid-wayland
  v
guest Wayland clients
```

All Wayland object calls run on the compositor thread. Binder callbacks from
Android enqueue typed events to a lock-protected queue and wake the event loop
with a pipe (`input_pipe`), so input, IME, clipboard, and resize operations do
not race with libweston. Compositor-originated changes (cursor, selection text,
text-input focus/state) are delivered back to Java through JNI callbacks and
`MESSAGE_EVENT` Binder events.

Java strings are converted between UTF-16 and standard UTF-8 at the JNI
boundary (`jstring_to_utf8`/`utf8_to_jstring`), avoiding modified-UTF-8 limits
for emoji/non-BMP text.

## Probing and implementation record

### Probe clients used

- `weston-simple-shm` — SHM rendering and surface-resize baseline
- `weston-eventdemo` — pointer motion, button, key, focus and click-position probe
- `weston-editor` — legacy `zwp_text_input_v1` IME + text editing probe
- `gtk3-demo --run=search_entry` (Alpine `gtk+3.0-demo`) — real GTK3
  `zwp_text_input_v3` client probe. Rootfs needed `font-dejavu` installed;
  without fonts GTK3 computes unusable font metrics and crashes.
- `wl-copy` / `wl-paste` (Alpine `wl-clipboard`) — `wl_data_device` selection
  copy/paste probes
- Device: Samsung SM-M326B, Android 13, arm64

## Implementation decisions and probes

### Baseline probe — completed 2026-12-31

- Device: Samsung SM-M326B, Android 13, arm64.
- `weston-eventdemo` observed pointer motion, button `272`, and evdev key `30`
  (`a`) through the Android `SurfaceView` and Binder queue.
- `weston-simple-shm` rendered through the embedded Weston kiosk shell.
- `compositor started`, `client_launched`, clean `compositor thread stopped`
  after pressing Back.
- Chosen baseline method already in tree: special Android output backend with
  Pixman rendering into `ANativeWindow`, plus Binder -> lock-protected input
  queue -> compositor event loop.

### Absolute touch, cursor, scroll, keyboard — implemented

**Chosen method**

- `WaylandDisplayView` defaults to **direct touch**: `ACTION_DOWN` sends
  absolute pointer motion at the touch point (surface-local coordinates); a
  tap sends button `272` press/release at that point; moving past touch slop
  sends absolute motion with a held button; `ACTION_UP` releases it.
  A header toggle switches to **Trackpad** mode (relative deltas with
  `TRACKPAD_SPEED = 1.25`).
- Two-finger centroid movement sends `wl_pointer.axis` through
  `udroid_wayland_pointer_axis`: `notify_axis_source(..., FINGER)` and
  horizontal/vertical `weston_pointer_axis_event` values, followed by
  `notify_pointer_frame`.
- Physical key events map Android `KeyEvent` scanCode/keyCode to evdev codes;
  the mapping was expanded with function keys, navigation/page keys, modifiers,
  and editing keys. Weston advertises key repeat info (`25`/`600`).
- A host `cursorView` overlay (white ring/dot with shadow) follows the pointer
  in Trackpad mode via `onWaylandPointerPosition`. Client `wl_pointer.set_cursor`
  surfaces are still rendered by Weston; the overlay is the always-visible
  fallback for clients that do not set a cursor.

**Probe evidence**

- `weston-eventdemo`: direct tap at screen `(200,300)` reported
  `motion x=200,y=247` then `button 272 pressed/released` at `(200,247)`.
  Surface-local `y=247` reflects the 53 px status-bar offset.
- Direct swipe `(250,400)->(450,700)` produced absolute motion events and
  `button 272 pressed` after crossing touch slop, then `released` at the final
  position.
- Trackpad toggle showed the pointer overlay and produced relative motion.
- Key `A` reported `key key: 30, unicode: 97, pressed/released`.

**Known limitations**

- Multi-touch scroll was implemented but not yet exercised with a hardware
  two-pointer injection; `adb shell input` only emits one pointer.
- Cursor overlay can coexist with a client-provided Weston cursor; hiding the
  fallback when a client cursor exists is a follow-up.

### Text input / Android IME — implemented

**Chosen method**

- Implemented host-side `zwp_text_input_manager_v3` (advertises v2) and
  `zwp_text_input_manager_v1` in `tools/wayland-embed/text_input.c`.
- Rejected using Weston `frontend/text-backend.c` as-is: it spawns an external
  input-method client and assumes Weston frontend config, while Android's
  `InputMethodManager` must be the IME endpoint inside the app process.
- Text-input state (`enable`/`disable`, hint, purpose, surrounding text,
  cursor/anchor, cursor rectangle) is tracked on the compositor thread and
  forwarded to Android through the JNI callback
  `WaylandNativeBridge.onTextInputState` -> `MESSAGE_EVENT` ->
  `WaylandEventListener.onTextInputState` -> `WaylandDisplayView`.
- `WaylandDisplayView` implements `onCreateInputConnection` with a
  `BaseInputConnection` (`WaylandInputConnection`) that maps:
  - `commitText`/`finishComposingText` -> `nativeTextInputCommit`
  - `setComposingText` -> `nativeTextInputPreedit`
  - `deleteSurroundingText*` -> `nativeTextInputDelete`
  - `performEditorAction` -> `nativeTextInputAction`
  - `sendKeyEvent` -> raw evdev key injection
  - `getTextBeforeCursor`/`getTextAfterCursor`/`getSelectedText`/
    `getExtractedText` -> cached surrounding text and selection model
- Native events are converted to `preedit_string`, `commit_string`,
  `delete_surrounding_text`, `action`, and `done` (v3) or the equivalent v1
  `serial`-tagged events. `showInputPanel`/`hideInputPanel` request the Android
  keyboard via `InputMethodManager.showSoftInput`/`hideSoftInputFromWindow`.
- Focused clients are entered/left through the Weston keyboard focus signal;
  v3 state is double-buffered and `done` carries the client commit serial.

**Probe evidence**

- `weston-editor` (v1): tapping the entry produced
  `onTextInputState enabled=true ... text=Entry cursor=5 anchor=5`; tapping
  Gboard keys produced `commitText: h/e/l/l/o` and the client sent back
  `text=Entry`, `Entryh`, ... `Entryhello`; backspace updated `cursor` and
  `text` correctly.
- `gtk3-demo --run=search_entry` (v3): GTK3 bound
  `zwp_text_input_manager_v3` version 1, opened the Android keyboard, and
  reported `text=` -> `text=hello ` as Gboard commits arrived. This validates
  the `commit_string`/`done` direction and `set_surrounding_text` feedback.
- Missing fonts in a minimal Alpine rootfs break GTK3 font metrics (huge
  min-window sizes); `apk add font-dejavu` fixes the probe environment.

**Known limitations**

- `deleteSurroundingTextInCodePoints` is treated as UTF-16 length input in the
  view model; exact codepoint accounting for astral characters is approximate.
- v3 `action` is only sent for clients binding v3 version >= 2; v1 clients get
  the regular IME Enter/commit path.
- Raw-only clients that never bind text-input (e.g. `weston-terminal`) do not
  trigger the soft keyboard automatically; a host keyboard toggle is a future
  addition.
- IME language/preedit hints and extracted-text cursor synchronization remain
  minimal.

### Clipboard text bridge — implemented

**Chosen method**

- Hooked Weston's `weston_seat.selection_signal` in
  `tools/wayland-embed/clipboard.c`.
- **Guest -> Android:** on a client selection, choose the best text MIME
  (`text/plain;charset=utf-8`, `text/plain;charset=UTF-8`, `text/plain`,
  `UTF8_STRING`), call `weston_data_source.send` with a pipe write end, read
  the pipe asynchronously on the compositor event loop (1 MiB cap, 3 s
  timeout), then emit `onGuestClipboardText` -> Binder event ->
  `ClipboardManager.setPrimaryClip`.
- **Android -> guest:** `ClipboardManager.OnPrimaryClipChangedListener`
  forwards changed text via `nativeSetClipboardText`; native creates a
  synthetic `weston_data_source` owning a copy of the UTF-8 text with all
  text MIMEs and installs it with `weston_seat_set_selection`. Receiving
  clients call `send`, which writes the stored text into their fd.
  A `lastClipboardText` comparison suppresses guest-copy echo loops.
- On session ready the activity also pushes the current Android clipboard
  into the guest selection so existing clipboard text is immediately
  pasteable.

**Probe evidence**

- Guest `wl-copy guestclip` produced a Samsung clipboard log
  `a success to copy to clipboard` and Gboard clipboard suggestion
  `guestclip`, proving guest -> Android delivery.
- After restarting the preview, `wl-paste --no-newline` inside the guest
  printed `guestclip`, proving Android clipboard -> synthetic Wayland
  selection transfer through the new session's startup push.
- `wl-paste` returned text without blocking or crashing the compositor.

**Known limitations**

- Only plain text MIME is bridged; images, HTML, URI lists, file copies, and
  drag-and-drop (`start_drag`) are not implemented.
- Primary selection (`wp_primary_selection_unstable_v1`) is not bridged.
- Android 10+ background clipboard restrictions are avoided because the
  activity is in the foreground while the session is active.

### Surface resize/rotation and detach/reattach — implemented

**Chosen method**

- `MESSAGE_SURFACE`/`MESSAGE_GEOMETRY` now call
  `WaylandNativeBridge.nativeUpdateSurface(Surface, width, height)` instead of
  tearing down native compositing. The surface swap/resize is queued to the
  compositor thread.
- `udroid_android_backend_update_surface` swaps `ANativeWindow`, updates
  buffer geometry, and calls `weston_output_mode_set_native` with a new mode.
  `android_output_switch_mode` updates the embedded mode, recreates the
  Pixman renderbuffer/shadow at the new size, and schedules a repaint. The
  compositor, socket, and guest clients keep running.
- `surfaceDestroyed`/null surface detaches the `ANativeWindow` (repaints skip
  presentation) without stopping the compositor; a later valid surface
  reattaches and resizes.
- The virtual output head reports physical size `0,0` (unknown) rather than
  treating pixels as millimeters, so clients use their standard DPI fallback.
- Status header dimensions update with the current viewport size.

**Probe evidence**

- With `weston-simple-shm`, forced Android rotation
  `accelerometer_rotation=0; user_rotation=1/0` resized the output to
  `1547x647` and back to `720x1519`; the `:wayland` process PID remained the
  same, `wayland-0` remained present, and the pattern re-rendered in both
  orientations.
- One transient `ANativeWindow_lock failed: -22` was logged during a rotation
  transition and recovered; the failure warning is now logged once per failure
  episode instead of every frame.
- Opening the soft keyboard resized the guest output and GTK3 reflowed without
  restarting the compositor.

**Known limitations**

- Dynamic resize only changes mode; DPI/scale/fractional-scale negotiation and
  orientation transform metadata are not yet sent to `wl_output` beyond the
  mode change.
- Guests may still use old buffer dimensions briefly during rotation; buffers
  queued before configure are discarded by their clients.

## Remaining work

- Add real two-finger touch/scroll probe and `wl_touch`/gesture parity.
- Bridge `wp_primary_selection_unstable_v1`, rich clipboard MIME/DnD, and
  clipboard images/files.
- Add cursor-surface/hotspot visibility arbitration with Android overlay.
- Remove the forced 16 ms repaint tick and move to damage/frame scheduling.
- Add `wp_fractional_scale_v1`/output transform and Android density mapping.
- Add automated protocol probes and CI/device tests for all bridges.
