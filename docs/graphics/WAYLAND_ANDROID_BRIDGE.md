# Wayland-to-Android bridge plan

Status: implementation checkpoint, 2026-12-31

This document tracks the Wayland protocols needed to make guest Wayland
clients behave like normal interactive Android applications inside uDroid.
It is a living record: for every feature, the chosen bridge method and the
probe evidence are recorded under
[Implementation decisions and probes](#implementation-decisions-and-probes).

The embedded-Weston checkpoint proved surface presentation, the private
Wayland socket, `weston-simple-shm`, basic pointer/key injection, and clean
compositor restart. The next checkpoint added direct touch, scroll, IME/text
input, clipboard text, cursor overlay, and surface resize. This checkpoint
completes the input/IME/clipboard parity pass: raw multi-touch, pointer
gestures, physical mouse, cursor-shape negotiation, rich/image clipboard,
primary selection, IME preedit/action/panel details, and keyboard visibility
control. The reusable Android host was then extracted into `:wayland-host`
with a compositor backend ABI, Android-to-guest drag-and-drop drops were added
on top of that boundary, and guest-originated Wayland drags now hand off to
the Android system drag-and-drop framework.

## Scope

The target is a single fullscreen Android `SurfaceView` hosting the guest
Wayland session:

- tap/drag, trackpad mode, raw multi-touch (`wl_touch`), multi-touch scroll,
  pinch/rotation gestures, and 3-finger swipe/hold gestures
- physical mouse hover, wheel (source + discrete steps), and buttons
- physical and soft-keyboard input, including raw evdev synthesis for clients
  that do not bind text-input
- Android soft keyboard/IME composing, preedit cursor/hints, committing,
  codepoint-aware deletion, actions, show/hide hints, and rich IME content
  (`commitContent`) for images/GIFs
- rich clipboard copy/paste (plain text, HTML, URI list, images) in both
  directions, plus primary selection
- Android `DragEvent` drops into guest clients (plain/HTML/URI/file/image offers)
- guest-initiated Wayland drags handed off to Android system drag targets
- cursor shape requests and client cursor visibility arbitration
- logical display resize/rotation without killing the compositor, and
  attach/detach/reattach of the Android `Surface`

Not in this checkpoint:

- Rendering the guest's Wayland drag icon surface as the Android drag shadow
  (Android's `DragShadowBuilder` shadow is used for now)
- per-Wayland-surface Android `SurfaceControl` windows or Compose semantics
- Android accessibility/AT-SPI translation
- a separate guest Wayland input-method client (fcitx/ibus)
- Xwayland, hardware acceleration, and GPU buffer import

## Protocol inventory

### Existing protocols already supplied by embedded Weston

| Protocol | Interface(s) | Android/use target | Current status |
| --- | --- | --- | --- |
| Wayland core compositor | `wl_compositor`, `wl_surface`, `wl_subcompositor`, `wl_shm` | `SurfaceView`/`ANativeWindow` presentation | Working preview |
| xdg shell / kiosk shell | `xdg_wm_base`, `xdg_surface`, `xdg_toplevel` | Fullscreen guest surface policy | Working |
| Input seat | `wl_seat`, `wl_pointer`, `wl_keyboard`, `wl_touch` | `MotionEvent`, `KeyEvent`, pointer/button/axis/touch events | Absolute/relative pointer, buttons, axis source/discrete steps, keyboard, and raw multi-touch bridged |
| Text input v3 | `zwp_text_input_manager_v3` (v2), `zwp_text_input_v3` | Android IME `InputConnection`/`EditorInfo` | Implemented in `tools/wayland-embed/backends/weston/text_input.c` |
| Text input v1 | `zwp_text_input_manager_v1`, `zwp_text_input_v1` | Legacy client IME fallback | Implemented in `tools/wayland-embed/backends/weston/text_input.c` |
| Input method v1 | `zwp_input_method_manager_v1`, `zwp_input_method_v1` | Only needed if a guest Wayland IME client is used | Not exposed; host is the IME endpoint |
| Data device | `wl_data_device_manager` v3, `wl_data_device`, `wl_data_source`, `wl_data_offer` | `ClipboardManager` rich copy/paste, `DragEvent` drops/system drags | Selection bridged both ways; Android->guest drops via host source; guest->Android `start_drag` captured and handed to Android system drag |
| Output | `wl_output` | Display size, scale, transform, refresh | Dynamic resize and integer scale bridged (desktop default, mobile density option); fractional scale/transform not yet |
| Viewporter | `wp_viewporter` | Fractional/scaled guest output later | Available; not bridged |
| Presentation | `wp_presentation` | Frame feedback and pacing | Available; not used by Android backend |
| DMA-BUF | `zwp_linux_dmabuf_v1` | Zero-copy GPU buffers | Enabled by build; Pixman backend/Android presenter remain SHM-only |
| Pointer constraints / relative pointer | `zwp_pointer_constraints_v1`, `zwp_relative_pointer_v1` | Games, pointer lock | Available; not wired |

### Protocols/features added or bridged in this checkpoint

| Feature | Protocol(s) | Android API / direction | Status |
| --- | --- | --- | --- |
| Direct tap/drag | `wl_pointer` absolute motion/button | `MotionEvent` XY -> absolute motion + button press/release | Implemented; default `Touch` mode |
| Trackpad mode | `wl_pointer` relative motion | Relative touch deltas -> pointer motion + host overlay | Implemented; header toggle |
| Raw multi-touch | `wl_touch` | Android touchscreen events (IDs/x/y/frame/cancel) | Implemented; header `Screen` mode |
| Touchpad/pointer gestures | `wl_pointer.axis`, `zwp_pointer_gestures_v1` (v3) | 2-finger scroll axis (finger source), pinch/rotate, 3-finger swipe, 3-finger hold | Implemented in `tools/wayland-embed/input_gestures.c` |
| Physical mouse | `wl_pointer` hover/motion/axis/button | `MotionEvent` mouse source, wheel source + discrete steps, buttons 272/273/274/277/278 | Implemented |
| Physical keyboard | `wl_keyboard` keymap/modifiers/key/repeat_info | `KeyEvent` scanCode/keyCode/meta -> evdev key | Implemented; expanded key map |
| Soft keyboard raw mode | `wl_keyboard` synthetic keys | Android `InputConnection` ASCII -> evdev press/release | Implemented for clients without text-input |
| Cursor shape | `wp_cursor_shape_manager_v1` (v2) | `wp_cursor_shape_device_v1.set_shape` -> host overlay shape | Implemented in `tools/wayland-embed/cursor_shape.c` |
| Cursor visibility | Weston pointer cursor hook | `wl_pointer.set_cursor` client sprite visibility -> hide host overlay | Implemented via minimal Weston patch hook |
| Text input / IME | `zwp_text_input_v3` (manager v2) + v1 | Android `InputConnection`, `EditorInfo`, `InputMethodManager` | Implemented; preedit hints/cursor, UTF-8 delete, actions, panel hints |
| Rich clipboard | `wl_data_device` selection | `ClipboardManager`/`ClipData`; plain, HTML, URI list, image | Implemented both directions; async pipe capture; media via app cache + shared `/tmp/udroid-wayland/clipboard` URI files |
| Primary selection | `zwp_primary_selection_unstable_v1` | Keyboard-focus offer delivery; mirrors Android clipboard into guest PRIMARY, keeps guest PRIMARY guest-local | Implemented in `tools/wayland-embed/primary_selection.c` |
| Android->guest drag and drop | `wl_data_device`/`wl_data_source` offer + `wl_data_offer` receive | Android `DragEvent` text/HTML/URI/file/image payloads; host source visible to guest clients | Implemented in `tools/wayland-embed/backends/weston/drag.c` |
| Guest->Android drag and drop | `wl_data_device.start_drag` + `wl_data_source.send` capture | Guest source text/HTML/URI/image -> Android `ClipData` + `startDragAndDrop` system drag | Implemented in `tools/wayland-embed/backends/weston/guest_drag.c`; guest icon surfaces not yet used as Android shadow |
| Dynamic resize/rotation | `wl_output` mode + `weston_output_mode_set_native` | `Surface` size change -> output mode switch, Pixman renderbuffer recreate | Implemented; compositor PID survives rotation |
| Surface detach/reattach | Android `Surface` lifecycle | `surfaceDestroyed` detaches `ANativeWindow`; `surfaceCreated/Changed` reattaches and resizes | Implemented in earlier checkpoint |

### Notes on the text-input protocol direction

The host plays the role of both **text-input compositor** and **input method**
for Android:

1. The guest client binds `zwp_text_input_manager_v3`, gets a
   `zwp_text_input_v3`, calls `enable`, commits content type/surrounding text/
   cursor rectangle/available actions, and later receives `enter`, `leave`,
   `preedit_hint`, `preedit_string`, `commit_string`,
   `delete_surrounding_text`, `action`, and `done` events. Legacy clients use
   `zwp_text_input_manager_v1`/`zwp_text_input_v1`.
2. The Android `WaylandDisplayView` exposes a `WaylandInputConnection` backed
   by `InputMethodManager`. Android IME text is queued to the compositor thread
   and translated into text-input events for the focused text input.
3. `available_actions` is tracked as a bitmask (`1 << action`) and mapped to
   `EditorInfo.imeOptions` (`SUBMIT` -> `IME_ACTION_DONE`). The `action` event
   is sent with the client commit serial when the client advertised it.
4. `zwp_input_method_v1`/v2 is not required for this path because the host
   itself implements the IME endpoint. A guest IME client (fcitx/ibus) remains
   a separate future mode.

Weston 14's built-in `frontend/text-backend.c` implements the legacy
`zwp_text_input_v1`/input-method-v1 path and launches an input-method process.
It is excluded from the Android build (`frontend/` is skipped). We implemented
our own focused v1/v3 bridges in `tools/wayland-embed/backends/weston/text_input.c` instead.

### Notes on the Weston patch

`patches/weston/0001-android-embed.patch` keeps the Android build guards and
adds one minimal observability hook:
`udroid_pointer_cursor_changed(pointer, visible)` is called when Weston
creates a pointer client sprite (`pointer_set_cursor`) and when that sprite is
destroyed or replaced. The Android backend forwards visibility through JNI to
`WaylandCursorOverlayView`, so the host overlay is shown only when no client
cursor surface is active. The hook is compiled only under `__ANDROID__`; the
rest of the patch is the upstream-build Android guard set.

## Bridge architecture

The Android UI and the compositor run in different processes:

```text
Android UI / WaylandSessionActivity (main process)
  |  Binder (WaylandServerProtocol v3 Messages)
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
not race with libweston. Compositor-originated changes (selection content,
text-input state/panel, cursor visibility/shape) are delivered back to Java
through JNI callbacks and `MESSAGE_EVENT` Binder events.

Java strings are converted between UTF-16 and standard UTF-8 at the JNI
boundary (`jstring_to_utf8`/`utf8_to_jstring`), avoiding modified-UTF-8 limits
for emoji/non-BMP text. Clipboard image bytes are not passed through Binder:
the service/activity exchange a path in the app cache
(`cacheDir/wayland-clipboard/`) and native code reads or writes the image file
directly (8 MiB cap per clipboard transfer). Media being published to guest
clients is also staged in the Wayland runtime directory at
`files/runtime/wayland/clipboard/` (mounted in the guest as
`/tmp/udroid-wayland/clipboard/`), so `text/uri-list` can point at the real
file on disk and preserve original animated formats such as GIF.

## Probing and implementation record

### Probe clients used

- `weston-simple-shm` — SHM rendering and surface-resize baseline
- `weston-eventdemo` — pointer motion, button, key, focus and click-position probe
- `weston-editor` — legacy `zwp_text_input_v1` IME + text editing + client cursor probe
- `wl-copy` / `wl-paste` (Alpine `wl-clipboard`) — `wl_data_device` selection probes
- A temporary guest-side Python/C-independent probe (`/root/wprobe/wprobe`),
  built inside Alpine with `gcc`, `wayland-dev`, and `wayland-protocols`. It
  creates an xdg-toplevel, binds pointer/keyboard/touch, pointer gestures,
  cursor shape, text-input-v3, primary selection, and data device, and logs
  all incoming events. It can also publish rich clipboard/primary sources or
  read offered formats into its log.
- A temporary dev-build-only broadcast receiver (not committed) injected
  synthetic multi-pointer `MotionEvent`s, mouse `MotionEvent`s, IME
  `InputConnection` calls, and clipboard contents to drive branches that
  `adb shell input` cannot generate (multi-touch, wheel, rich clipboard).
  All temporary probe code was removed before the final commit.
- Device: Samsung SM-M326B, Android 13, arm64.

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

### Input modes, touch, gestures, mouse, and cursor — implemented

**Chosen method**

- `WaylandDisplayView` has three touch modes cycled by the header button:
  - **Touch** (default): direct pointer emulation. `ACTION_DOWN` sends
    absolute pointer motion at the touch point; moving past touch slop holds
    button `272`; `ACTION_UP` releases or taps.
  - **Trackpad**: single-finger movement sends relative pointer deltas scaled
    by `TRACKPAD_SPEED = 1.25`, with a host cursor overlay at the virtual
    pointer position.
  - **Screen**: raw `wl_touch` forwarding. Every active pointer ID is sent as
    `UDROID_INPUT_TOUCH_DOWN/MOTION/UP` followed by a single
    `UDROID_INPUT_TOUCH_FRAME`; `ACTION_CANCEL` sends `TOUCH_CANCEL`. The
    native backend uses Weston's `weston_touch_device` (`notify_touch`,
    `notify_touch_frame`, `notify_touch_cancel`).
- In Touch/Trackpad modes, two- and three-finger gestures are recognized in
  Java and sent as dedicated input events:
  - two-finger centroid delta -> `wl_pointer.axis` with `AXIS_SOURCE_FINGER`
  - span/angle change -> `zwp_pointer_gesture_pinch_v1.begin/update/end`
    (scale + rotation)
  - three-finger horizontal/vertical movement -> `zwp_pointer_gesture_swipe_v1`
  - three fingers held for 600 ms without moving ->
    `zwp_pointer_gesture_hold_v1`
  `tools/wayland-embed/input_gestures.c` implements
  `zwp_pointer_gestures_v1` v3 with `get_swipe_gesture`,
  `get_pinch_gesture`, and `get_hold_gesture`; gestures are delivered to the
  client owning the current pointer focus surface.
- Physical mouse input (`SOURCE_MOUSE`, `SOURCE_TOUCHPAD`,
  `SOURCE_TRACKBALL`):
  - hover/relative motion -> absolute pointer motion and overlay position
  - `ACTION_SCROLL` -> `wl_pointer.axis` with `AXIS_SOURCE_WHEEL`, horizontal/
    vertical values, and discrete steps (`axis_discrete`)
  - buttons map Android `BUTTON_PRIMARY/SECONDARY/TERTIARY/BACK/FORWARD` to
    evdev buttons `272/273/274/278/277`.
- `tools/wayland-embed/cursor_shape.c` implements
  `wp_cursor_shape_manager_v1` v2 and forwards `set_shape` to Android.
  `WaylandCursorOverlayView` draws fallback shapes (arrow, copy, crosshair,
  text, move, hand, resize, zoom, scroll, etc.) for the host overlay.
- `android.c` implements `udroid_pointer_cursor_changed`; the Weston patch
  calls it when a client cursor sprite appears/disappears. The activity hides
  the host overlay while a client cursor sprite is visible.

**Probe evidence**

- Raw touch (`Screen` mode): tapping screen `(360,700)` on a 720×1519 view
  delivered `touch_down id=0 x=250.00 y=63.00` then `touch_up` to the probe
  window (window offset `110,584.5`); swiping `(300,800)->(450,900)` delivered
  a continuous `touch_motion` sequence and `touch_up`, with `touch_frame`
  after each batch.
- Two-finger scroll: injected centroid movement produced `pointer_axis_source
  source=1` (finger) and vertical `pointer_axis` values `3.0` then `1.5` per
  frame.
- Pinch: probes logged `pinch_begin fingers=2`, `pinch_update` scale
  `1.199 -> 3.398`, and `pinch_end cancelled=0`.
- Three-finger swipe: `swipe_begin fingers=3`, `swipe_update dx=24/12`,
  `swipe_end cancelled=0`.
- Three-finger hold: `hold_begin fingers=3` after the 600 ms threshold and
  `hold_end cancelled=0` on release.
- Physical mouse injection produced absolute hover motion, wheel
  `pointer_axis_source source=0`, `pointer_axis_discrete axis=0 discrete=±1`,
  `pointer_axis value=±1`, and button `272` press/release.
- Cursor-shape probe set shape `9`; screenshot in Trackpad mode showed the
  host-drawn text I-beam at the pointer position. With `weston-editor`
  (client cursor sprite) only the small client arrow was visible; the host
  overlay was hidden by the visibility hook.
- Raw keyboard: with a probe client that did not bind text-input, tapping
  Gboard `g` produced `keyboard_key key=34` (evdev G press/release). Hardware
  `adb shell input keyevent KEYCODE_A` produced evdev `key=30`.
- `weston-editor` pointer click, drag, and mouse wheel behavior remained
  functional after the additions.

### Text input / Android IME — implemented

**Chosen method**

- Host-side `zwp_text_input_manager_v3` (advertises v2) and
  `zwp_text_input_manager_v1` in `tools/wayland-embed/backends/weston/text_input.c`.
- Text-input state (`enable`/`disable`, hint, purpose, available actions,
  surrounding text, cursor/anchor, cursor rectangle) is tracked on the
  compositor thread and forwarded to Android through
  `WaylandNativeBridge.onTextInputState` -> `MESSAGE_EVENT` ->
  `WaylandEventListener.onTextInputState` -> `WaylandDisplayView`.
- `WaylandDisplayView` implements `onCreateInputConnection` with a
  `BaseInputConnection` (`WaylandInputConnection`) mapping:
  - `commitText` -> `nativeTextInputCommit` (replaces selection, applies
    `newCursorPosition`)
  - `setComposingText` -> `nativeTextInputPreedit` with UTF-8 byte cursor
  - `finishComposingText` -> commit the cached composition or clear preedit
  - `deleteSurroundingText` / `deleteSurroundingTextInCodePoints` ->
    `nativeTextInputDelete` with exact UTF-8 byte counts
  - `performEditorAction` -> `nativeTextInputAction`
  - `sendKeyEvent` -> raw evdev key injection
  - text before/after cursor, selected text, selection, extracted text use a
    local UTF-16 model initialized from surrounding text.
- Native v3 events:
  - `preedit_hint` (WHOLE over the preedit bytes) + `preedit_string(text,
    cursor_bytes, cursor_bytes)` for composing text
  - `commit_string` after clearing preedit
  - `delete_surrounding_text(before_bytes, after_bytes)`
  - `action(action, commit_count)` only when the client advertised that action
    in `available_actions`; otherwise `SUBMIT` falls back to evdev Return
  - `done(commit_count)` after each IME-originated batch; client state requests
    are double-buffered and committed on `done`
  - `show_input_panel`/`hide_input_panel` request Android keyboard show/hide.
- Android rich IME content (`InputConnection.commitContent`):
  - `EditorInfo.contentMimeTypes` advertises `image/png`, `image/jpeg`,
    `image/gif`, `image/webp`, and `image/*` so Gboard enables its image/GIF
    picker instead of showing "This app does not support Images here".
  - `WaylandInputConnection.commitContent` requests temporary URI read
    permission when flagged, copies the raw image to
    `cache/wayland-clipboard/ime.<ext>` (8 MiB cap) on a background thread,
    then publishes it as a Wayland clipboard selection and synthesizes
    `Ctrl+V` (evdev Ctrl+V) to the focused client. Wayland text-input v3 has
    no binary commit event, so this paste emulation lets clipboard-aware
    editors insert media inline. The activity stages the raw file into
    `files/runtime/wayland/clipboard/ime.<ext>` and offers a guest-readable
    `text/uri-list` (`file:///tmp/udroid-wayland/clipboard/ime.<ext>`) plus
    the original raw MIME (for example `image/gif`), preserving animated
    formats. Non-PNG IME images (GIF/WebP/JPEG) are also decoded with Android
    `BitmapFactory` and saved as `ime.png` as a static first-frame PNG
    fallback; clients that only accept `image/png` still work, while
    file-URI-aware clients (Obsidian/Chromium, GTK file paste) can copy the
    raw animated GIF into their document.
- v1 support: `preedit_styling`, `preedit_cursor` (byte index),
  `preedit_string`, `commit_string`, `delete_surrounding_text`, `keysym`
  (Return for action). `weston-editor` validates the v1 path.
- `EditorInfo.imeOptions` maps v3 available `SUBMIT` to
  `IME_ACTION_DONE` and otherwise `IME_ACTION_NONE`; `EditorInfo.inputType`
  maps hints/purposes (password, email, URI, visible password, multiline,
  numeric, phone, PIN). `WaylandDisplayView` restarts input only when enabled
  or type/options actually change, and tracks IME visibility via
  `WindowInsets` (API 30+) for the header `Keys` toggle.
- Clients that never bind text-input get a plain Android text input
  connection; committed characters are synthesized into evdev key
  press/release events (`WaylandDisplayView.sendRawCharacter`).

**Probe evidence**

- `weston-editor` (v1): tapping the entry opened Gboard
  (`onTextInputState enabled=true`); tapping Gboard `h` changed the editor
  text from `Entry` to `Entryh`, proving v1 commit delivery.
- Custom v3 probe (binds manager v3 v2, sets `MULTILINE|AUTO_CAPITALIZATION`,
  surrounding text, cursor rectangle, available actions `[SUBMIT]`):
  - Gboard opened with a Done/checkmark key (mapping `available_actions` ->
    `IME_ACTION_DONE`).
  - Tapping `g`/`j` produced `text_commit text="g"` / `"j"` and `text_done`.
  - Tapping Done produced `text_action action=1 serial=1` + `text_done`.
  - Gboard backspace produced evdev key `14` (Backspace) press/release.
  - With `--hide-panel` the keyboard stayed hidden; tapping header `Keys`
    showed it, and tapping `Keys` again hid it.
  - UTF-8/composition probe through `InputConnection`:
    `compose("hé😀")` -> `text_preedit_hint start=0 end=7 hint=1`,
    `text_preedit text="hé😀" cursor_begin=7 cursor_end=7`;
    `finishComposingText` -> `text_commit text="hé😀"`;
    `commit("😀")` -> `text_commit text="😀"`;
    `deleteSurroundingTextInCodePoints(1,0)` -> `text_delete before=4 after=0`;
    `performEditorAction` -> `text_action action=1`.
  - Gboard GIF picker: before the bridge change the GIF tab reported "This
    app does not support Images here"; after declaring `contentMimeTypes` and
    implementing `commitContent`, the GIF grid loaded normally. Selecting a
    GIF produced a 44,308-byte `cache/wayland-clipboard/ime.gif`, then the
    synthesized paste made Zim save
    `Notes/Home/pasted_image_261231_115734.png` and render the GIF inline in
    the note next to existing text and images.

**Known limitations**

- Only `SUBMIT` is currently mapped to an Android IME action; the protocol's
  future actions are gated the same way.
- A client's `hide_input_panel` hint is honored, but the user can still
  reopen the keyboard with the header `Keys` button (intentional escape hatch).
- IME language notifications and client-provided preedit style variants other
  than the default WHOLE underline are not surfaced to Android.
- IME image/GIF `commitContent` uses clipboard + `Ctrl+V` emulation because
  text-input v3 has no binary payload event; clients that do not handle
  `Ctrl+V` paste will not receive the media. The temporary image is capped at
  8 MiB and replaces the current Wayland clipboard selection.

### Rich clipboard, images, and primary selection — implemented

**Chosen method**

- **Guest -> Android** (`tools/wayland-embed/backends/weston/clipboard.c`):
  - On `weston_seat.selection_signal`, choose the best MIME per class:
    plain text (`text/plain;charset=utf-8`, `text/plain;charset=UTF-8`,
    `text/plain`, `UTF8_STRING`), `text/html`, `text/uri-list`, and
    `image/png|jpeg|webp|gif`.
  - Open one pipe per selected class, call the client source's `send` for
    each, and read asynchronously on the compositor event loop (nonblocking,
    4 KiB chunks, 8 MiB cap each, 3 s capture timer). Finished captures are
    sent through JNI as plain/html/URI-list strings plus image bytes.
  - `WaylandServerService` writes image bytes to
    `cacheDir/wayland-clipboard/incoming.<ext>` on its I/O executor and sends
    the file path (not the bytes) over Binder to the activity.
  - `WaylandSessionActivity` also resolves image `file://` entries in the
    captured URI list against the active rootfs (falling back to sibling
    installed rootfs directories, useful when a guest was launched manually)
    or shared Wayland runtime directory and copies the original file into
    `cacheDir/wayland-clipboard/incoming.<ext>` (8 MiB cap). This lets a guest
    file copy (`text/uri-list` only, or URI list + static preview bytes)
    preserve the raw animated GIF/WebP rather than degrading to a rendered
    image.
  - `WaylandSessionActivity` builds a `ClipData` containing plain text + HTML
    in the first item, content-scheme URIs as URI items, and the image as a
    `content://<app>.waylandclipboard/incoming.<ext>` item with its raw MIME
    (`image/gif`, `image/png`, etc.).
  - `WaylandClipboardProvider` is read-only, non-exported, and
    `grantUriPermissions="true"`. The Android `ClipboardService` grants
    temporary read permission to the pasting app when it calls
    `getPrimaryClip`, matching the standard `FileProvider` clipboard pattern.
  - Non-`content://` guest URI-list entries (e.g. `file:///tmp/...`) are not
    placed in `ClipData` because Android rejects `file://` exposure; image files
    are imported as image items as described above, and text formats are still
    delivered.
- **Android -> guest**:
  - `WaylandSessionActivity` listens to `ClipboardManager` changes (and
    re-checks the clipboard when the activity regains window focus), reads all
    items (plain, HTML, URIs, and an `image/*` content URI), resolves the raw
    image bytes into `cacheDir/wayland-clipboard/outgoing.<ext>` (8 MiB cap),
    and sends strings + paths via Binder to the service.
  - When media is present, the activity clears and stages it in
    `files/runtime/wayland/clipboard/outgoing.<ext>` (shared to the guest at
    `/tmp/udroid-wayland/clipboard/outgoing.<ext>`), generates a first-frame
    PNG fallback (`outgoing.png`) for non-PNG media, and publishes a guest
    `text/uri-list` containing
    `file:///tmp/udroid-wayland/clipboard/outgoing.<ext>`.
  - `nativeSetClipboardContent` reads the raw image path and optional fallback
    image path directly (8 MiB cap each) and enqueues a clipboard event.
    Native creates an immutable `udroid_clipboard_data` with all offered
    formats (plain/HTML/URI list, raw image MIME, and fallback `image/png`)
    and a synthetic `host_clipboard_source` (accept/send/cancel callbacks,
    destroy signal, MIME array) installed with `weston_seat_set_selection`
    using the next display serial. A receiving client's `send` writes the
    stored bytes into the passed fd.
  - The shared clipboard directory is created/cleaned on compositor start and
    cleared whenever a new Android selection is staged, so stale URI targets
    do not linger. The Wayland runtime mount
    (`files/runtime/wayland` -> `/tmp/udroid-wayland`) is what makes the file
    URIs readable inside PRoot guests.
  - Echo suppression uses a content signature (text/HTML/URI/image MIME and
    content hash) in the activity plus a short suppression window after
    applying guest-originated changes.
  - Host source lifetime: `cancel` does not free during
    `weston_seat_set_selection`; the old source is detached, its destroy
    signal emitted, and freed after the call returns. Clearing Android's
    clipboard installs an empty compositor-owned source (no MIME types)
    instead of a NULL selection so Weston's clipboard cache does not restore
    the previous content.
  - Host source sends are asynchronous and non-blocking: `data_send` sets
    `O_NONBLOCK` on the passed fd, drains what fits immediately, and registers
    a `WL_EVENT_WRITABLE` event source to finish the transfer and close the fd.
    This is required because Weston's clipboard cache calls `source->send`
    synchronously on the compositor thread while its cache pipe is still
    unread; a blocking write for a payload larger than the pipe capacity
    (e.g. a large GIF/image) deadlocked the compositor and all Wayland
    clients.
- **Primary selection** (`tools/wayland-embed/primary_selection.c`):
  - Implements `zwp_primary_selection_device_manager_v1` (v1):
    source/offer/device resources, `set_selection`, `send`, `cancelled`,
    `data_offer`/`selection`, and `receive`.
  - Android clipboard content is mirrored into the primary selection as a
    host data source; offers are sent only to the client with keyboard focus
    as required by the protocol, and refreshed on keyboard focus changes.
  - Guest primary selections are **not** pushed to Android's clipboard.
    Wayland/GTK clients publish PRIMARY on every text selection; mirroring it
    made ordinary drag-selects overwrite Android's clipboard and trigger
    Gboard's clipboard suggestion. Guest PRIMARY remains available to other
    guest clients through the active source (normal middle-click paste), while
    Android clipboard remains the explicit Ctrl+C/CLIPBOARD channel.

**Probe evidence**

- Android -> guest plain text: after pushing `guestclip3`, the probe read
  `text/plain;charset=utf-8`, `text/plain;charset=UTF-8`, `text/plain`, and
  `UTF8_STRING` from the regular selection and from primary selection, all
  returning `guestclip3`.
- Guest -> Android rich text/image: the probe set a selection with
  `plain-text-value`, `<b>hello-html</b>`, a URI list, and a 68-byte
  `image/png`. The activity received all four formats, wrote
  `cache/wayland-clipboard/incoming.png` (68 bytes), and `ClipboardManager`
  reported MIME types `text/plain,text/html,text/uri-list,image/png` with two
  items; the image item opened as `content://.../incoming.png` and read 68
  bytes.
- Android -> guest rich text/image: the temporary probe receiver set a
  `ClipData` with `android-rich-plain`, `<i>android-html</i>`, a
  `content://.../probe.txt` URI, and a `content://.../probe.png` image. The
  guest probe received all plain variants, both HTML MIME variants, a
  `text/uri-list` containing both URIs, and `image/png` with 68 bytes.
- Primary selection Android -> guest: the probe received a primary offer with
  text MIME types and read the Android clipboard text.
- Primary selection guest -> Android: a guest primary source publishing
  `guest-primary-text` did not change Android's clipboard (selection no longer
  overwrites the user's clipboard).
- Clearing: `ClipboardManager.clearPrimaryClip()` produced an empty offer (no
  MIME types) to the guest, the probe did not re-read the old content, Android
  `dumpsys`-style dump showed `clipboard=null`, and guest `wl-paste` printed
  `Nothing is copied`.
- Large clipboard/GIF transfer regression check: pasting a 76,426-byte Gboard
  GIF into Zim created a 60,280-byte attachment inline, and the compositor
  thread remained idle in `epoll_wait`. Before the asynchronous send fix, the
  compositor thread was observed blocked in `pipe_write` on its clipboard
  cache pipe, freezing Zim, Gboard commits, and all new Wayland clients.
- Debian Trixie ARM64 rootfs + official `Obsidian-1.16.2-arm64.AppImage`
  (extracted, Electron/Wayland with `--no-sandbox --disable-gpu
  --disable-dev-shm-usage --password-store=basic`, software rendering; no
  forced `--force-device-scale-factor` so DSF follows `wl_output.scale`) runs
  fullscreen in the embedded compositor with a
  preconfigured vault. Typing via Gboard/evdev keys and pasting media both
  work; the final media verification used a 31,945-byte, 220x220, 16-frame
  animated GIF (`sha256
  fbac0246b503224df23afcabf0b7645e2f9372a871e763b7a26dfeafcbc9743d`):
  - **Gboard GIF picker -> Obsidian**: selection wrote raw
    `cache/wayland-clipboard/ime.gif`, staged `clipboard/ime.gif` +
    `clipboard/ime.png`, offered `text/uri-list`, `image/gif`, and `image/png`,
    and synthetic `Ctrl+V` made Obsidian copy the raw GIF to
    `Vault/ime 1.gif` (identical SHA-256, 16 frames) and insert
    `![[ime 1.gif]]`. Reading view animated it (2,167 changed pixels in the
    GIF region between two screenshots 1s apart).
  - **Android clipboard `content://` GIF -> guest**: probe app set a
    `ClipData` image/gif URI; the activity staged `outgoing.gif` (raw 31,945
    bytes) and `outgoing.png` (27,048-byte first-frame fallback). Guest
    `wl-paste` saw `text/uri-list` =
    `file:///tmp/udroid-wayland/clipboard/outgoing.gif`, `image/gif` =
    31,945 bytes, and `image/png` = 27,048 bytes. Ctrl+V in Obsidian created
    `Vault/outgoing.gif` (identical raw 16-frame GIF).
  - **Guest image/GIF -> Android**: Alpine `wl-copy --type image/gif` (raw
    31,945 bytes) produced `cache/wayland-clipboard/incoming.gif`, and a
    clipboard reader app saw MIME `image/gif,text/uri-list` with
    `content://org.randomcoder.udroid.dev.waylandclipboard/incoming.gif`
    returning the identical 31,945-byte SHA-256. A guest URI-list-only copy
    of `file:///root/ime.gif` was imported via the rootfs file path and
    produced the same Android clipboard result.
  - Plain text still round-trips both ways; refocusing the activity also
    re-syncs Android clipboard changes that happened while it was paused.

**Android-to-guest drag and drop — implemented**

- `WaylandDisplayView` now registers an Android `OnDragListener`; the reusable
  host library exposes drag-started/entered/location/drop/exited/ended
  callbacks on `WaylandEventListener`.
- `WaylandSessionActivity` accepts any Android drag while the preview is
  ready. It advertises `text/uri-list` for all drags (because file managers
  may report only a concrete MIME such as `text/plain`), concrete image MIMEs
  when offered, and `text/plain`/`text/html` plus UTF-8 charset aliases when
  applicable.
- On `ACTION_DROP` it requests temporary cross-app URI permissions, reads
  plain/HTML content, and copies **every** `ClipData` URI item (not just
  images) into the shared guest-visible directory as sanitized
  `drag-<index>-<display-name>` files. The URI list sent to the guest is
  rewritten to `file:///tmp/udroid-wayland/clipboard/drag-...`; images also
  carry raw image bytes and a PNG first-frame fallback. Multi-file drops are
  supported.
- New host protocol messages (`MESSAGE_DRAG_BEGIN/MOVE/DROP/CANCEL` ->
  `nativeDragBegin/Move/Drop/Cancel`) cross the `:wayland` service boundary.
  `uwayland_backend_ops` now has `drag_begin/move/drop/cancel` hooks; Weston
  implements them in `backends/weston/drag.c` using a resource-less
  `weston_data_source` and `weston_pointer_start_drag`.
- Weston normally assumes a client source exists. `patches/weston/0002-host-drag-source.patch`
  makes data-offer finish/action/drop paths tolerate a source with no
  `wl_resource`.
- Wayland clients such as Chromium prefetch offered MIME data via
  `wl_data_offer.receive` during drag hover, before Android exposes
  `ClipData` at `ACTION_DROP`. The Weston host source keeps those pipe fds
  pending and flushes them once the drop payload arrives. A 150 ms event-loop
  timer separates payload flush from the `wl_data_device.drop` event so the
  prefetched data reaches the client first (device probe: without deferral
  Obsidian accepted the offer but dropped no data; with deferral it inserted
  the dropped text).
- Some destinations call `wl_data_offer.accept` without `set_actions`; an
  accepted host offer with action `NONE` falls back to `COPY`.
- Device verification used the existing Debian Trixie/Obsidian preview: the
  compositor logged `using compositor backend: weston` and
  `compositor started (backend=weston): socket=wayland-0 size=720x1519`, the
  probe drag accepted `text/plain`, `text/html`, and `text/uri-list`, and the
  drop inserted the probe text into `Vault/Welcome.md` (guest file content
  verified through the app rootfs). The probe receiver was temporary and is
  not part of the source tree.
- Cross-app verification used Samsung My Files in pop-up view dragging a
  `.txt` file into the floating uDroid Wayland preview. Samsung advertised
  `ClipDescription` mimes `[text/plain]` with label `selectedUri` and a
  `content://media/external/file/...` item typed `text/plain`; the host staged
  it as `drag-0-openssl-pkgs.txt` (and similarly `drag-0-pkg-kde.txt`,
  `drag-0-pkg-games.txt`), advertised `text/uri-list`, and the guest accepted
  the rewritten file URI and the drop completed successfully in Obsidian.

**Guest-to-Android drag and drop — implemented**

- `patches/weston/0003-guest-drag-hooks.patch` calls
  `udroid_guest_drag_started()` from `data_device_start_drag()` after a guest
  client starts a drag, and exports `weston_seat_cancel_drag()` so the
  compositor-side drag grab can be ended cleanly.
- `tools/wayland-embed/backends/weston/guest_drag.c` captures the guest source
  through normal `wl_data_source.send` pipes, choosing the best
  `text/plain`, `text/html`, `text/uri-list`, and image MIME types (8 MiB cap,
  2 s timeout). Once captured, it cancels the guest drag source and calls a
  new `udroid_bridge_on_guest_drag_content` JNI callback.
- The callback travels through `WaylandServerService` as `EVENT_DRAG_CONTENT`
  to `WaylandSessionActivity`. Guest `file://` URI-list entries are resolved
  from the guest rootfs/runtime and copied into the Android clipboard
  provider directory as `drag-out-*`; raw image MIME bytes are cached as
  `drag-incoming.*`. The Activity builds a `ClipData` (`text/plain`,
  `text/html`, `text/uri-list`, and file/image MIME types) and calls
  `WaylandDisplayView.startGuestDrag()`, which invokes
  `startDragAndDrop()` with `DRAG_FLAG_GLOBAL | DRAG_FLAG_GLOBAL_URI_READ`.
- The guest's original pointer/touch grab is cancelled before Android starts;
  `WaylandDisplayView` clears the host touch state. `text/uri-list` files are
  exposed as readable `content://${applicationId}.waylandclipboard/...` URIs
  so Android targets can request drag URI permissions through the standard
  `Activity.requestDragAndDropPermissions()` path.
- Device verification in the Debian Trixie/Obsidian preview: dragging the
  embedded monkey image inside Obsidian triggered a guest Wayland drag; the
  host captured `plain=45` bytes and `html=109` bytes, logged
  `startDragAndDrop` success with `ClipData { text/plain text/html }`, created
  the Android drag surface/input consumer, and dropping back into Obsidian
  inserted the image link (`Welcome.md` verifies the duplicate image link).
  This exercised the full guest->Weston source->Android system drag->Android
  drop path.

**Known limitations**

- Guest drag icon surfaces are not yet rendered as the Android drag shadow;
  Android's `WaylandDisplayView` `DragShadowBuilder` shadow is used instead.
- The guest drag source is cancelled when its data is captured/handed off to
  Android; `dnd_drop_performed`/`dnd_finished` are not sent back to the guest
  source based on the Android drop result.
- Android->guest file-manager drops expose staged files through
  `text/uri-list`; raw bytes for arbitrary file MIME types are not
  additionally offered (images offer their raw image MIME plus the URI file).
- Android supplies no payload until `ACTION_DROP`, so Android drag data cannot
  be prefetched before the drop (the host queues guest prefetch pipe requests
  and flushes them at drop). File staging is bounded by the existing 8 MiB
  clipboard media cap.
- Guest URI-list `file://` entries are imported for image files (so media
  preserves original bytes/animation); arbitrary non-image guest files are not
  yet translated into Android storage URIs. Plain/HTML clipboard content
  remains available.
- Clipboard images are limited to 8 MiB per transfer and to formats Android
  can decode for the PNG fallback (`BitmapFactory`); the shared media files are
  overwritten/cleared per selection, and app cache files rely on Android cache
  cleanup.
- Animated content is preserved only when the receiving client reads the
  `text/uri-list` file URI (or raw image MIME without re-encoding); fallback
  `image/png` offers intentionally carry the first frame for clients that
  cannot consume animated formats.
- Primary selection is only offered to the keyboard-focused client, per
  protocol; unfocused CLI tools such as `wl-paste --primary` correctly report
  no selection. Guest PRIMARY is intentionally not mirrored to Android's
  clipboard; only explicit guest CLIPBOARD selections are.

### Presentation scheduling and idle CPU — implemented

**Chosen method**

- The early Android backend drove a forced 16 ms tick timer that called
  `weston_output_schedule_repaint()` unconditionally, so even an idle preview
  copied the full 720x1519 XRGB framebuffer into `ANativeWindow` 60 times per
  second.
- The tick timer is removed. Repaints are now scheduled only by Weston damage
  and client frame callbacks. `android_output_repaint()` skips
  `ANativeWindow_lock()`/copy when the primary-plane damage region is empty
  unless `needs_full_present` is set.
- `needs_full_present` is set on output enable, mode change, and surface
  attach, so static content is presented once after resize/detach/reattach
  without requiring continuous ticking.
- Frame completion is handed to `weston_output_arm_frame_timer()` instead of
  arming a timer from the end of the copy; this follows Weston's frame timing
  contract used by the X11/RDP/VNC backends.
- If `ANativeWindow_lock()` or `unlockAndPost()` fails transiently, the frame
  stays marked for full present, the failure is logged once, and repaint is
  rescheduled until the surface recovers.

**Probe evidence**

- With the preview idle (no animating client), the compositor consumed **0
  CPU ticks over 5 seconds** (`utime+stime` delta 0, 0.0% at USER_HZ=100),
  compared with the previous unconditional 16 ms tick + full-frame copy.
- An actively animated client (`weston-simple-shm` or animated GIFs in
  Obsidian) continued rendering; two screenshots 1s apart showed the cat GIF
  region changing (47,475 pixels), confirming frame callbacks still drive
  animation.
- Rotating the device with Obsidian live produced `update_surface
  size=1547x647` then `720x1519` with the same compositor PID (`14979`). One
  transient `ANativeWindow present failed: -22` was recovered via the retry
  path and both orientations rendered; no full-frame tick was needed.

**Known limitations**

- Presentation is still a full-frame CPU copy when a frame is presented;
  partial damage presentation into a multi-buffered Android
  `SurfaceView` is unsafe without buffer-age knowledge. GPU/DMA-BUF
  presentation remains the larger future performance step.

### Wayland session persistence and background pause — implemented

**Chosen method**

- `WaylandSessionActivity.onStop()` detaches the Android `Surface`, releases
  input/clipboard listeners, and unbinds from `RuntimeSupervisorService`, but
  leaves the embedded compositor and the guest client process running in the
  `:wayland`/supervisor services. This applies to Home/recents **and** to
  Back/finish: backing out of the preview no longer kills the guest app.
- The embedded Wayland session is tied to the Linux runtime lifetime and is
  stopped when the Linux sessions are stopped (`stopRuntime` / terminal exit,
  which calls `stopWaylandSession`) or when the supervisor service is
  destroyed.
- `RuntimeSupervisorService` records `activeWaylandRootfsName`. When the
  activity reopens for the same rootfs, `startWaylandSession()` returns the
  existing `activeRuntimeDirectory()` instead of restarting Weston or
  relaunching `weston-simple-shm`. The surface update reattaches the new
  `ANativeWindow`.
- While no Android window is attached, `android_output_repaint()` consumes
  damage but leaves the frame incomplete (does not arm
  `finish_frame_timer`), so clients stop receiving further frame callbacks
  after the in-flight frame and the backgrounded preview goes idle. On
  reattach, `udroid_android_backend_update_surface()` sets
  `needs_full_present`, calls `weston_output_damage()` for a full redraw, and
  resumes a paused repaint with `weston_output_finish_frame(NULL,
  INVALID)`.
- On refocus, `WaylandSessionActivity.onWindowFocusChanged()` re-runs the
  Android clipboard diff/push, so copying in another app and returning updates
  the guest selection.

**Probe evidence**

- With Obsidian running animated GIFs, pressing Home left the compositor PID
  and Obsidian PID unchanged; the compositor used **0 CPU ticks over 4 s
  (0.0%)** while backgrounded.
- Launching a probe app (`ClipProbe`), setting Android clipboard text, and
  returning to the Wayland task kept the same compositor PID (`16982`) and
  Obsidian PID; the guest `wl-paste` returned `probe-text`, no new compositor
  start was logged, and animated GIF regions resumed (53,834 changed pixels
  between 1 s-apart screenshots).
- Back/finish while the Linux runtime remains active preserves the compositor
  and guest app (same PID/socket), allowing the user to reopen the preview
  into the same Obsidian session; stopping the Linux runtime tears down the
  compositor and removes `wayland-0`.

### Surface resize/rotation and detach/reattach — implemented

**Chosen method**

- `MESSAGE_SURFACE` sends
  `WaylandNativeBridge.nativeUpdateSurface(Surface, width, height)` for
  attach/swap/detach, while same-surface size changes use
  `MESSAGE_GEOMETRY` + `nativeResizeSurface(width, height)` so no new
  Parcelable `Surface`/`ANativeWindow` wrapper is allocated on every resize.
  Surface changes/resizes are queued to the compositor thread.
- `udroid_android_backend_update_surface` swaps `ANativeWindow` for
  surface attach/swap, or treats a null window with positive size as a
  geometry-only update that keeps the existing `ANativeWindow`; it updates
  buffer geometry and calls `weston_output_mode_set_native` with a new mode.
  `android_output_switch_mode` updates the embedded mode, recreates the
  Pixman renderbuffer/shadow at the new size, and schedules a repaint. The
  compositor, socket, and guest clients keep running.
- `surfaceDestroyed`/null surface detaches the `ANativeWindow` while keeping
  the compositor; a later valid surface reattaches and resizes.
- **Popup/freeform resize freeze fixed:** previously every geometry callback
  resent a Parcelable `Surface` over Binder, creating a new native
  `ANativeWindow` wrapper in the `:wayland` process on each resize. The old
  wrapper could still hold the `BufferQueueProducer` CPU connection, so
  `ANativeWindow_lock()` on the new wrapper called `connect(API_CPU)` and got
  `BAD_VALUE (-22)`; `android_output_repaint()` retried every frame, spammed
  `BufferQueueProducer ... connect: already connected`, and left the last
  frame stuck. Same-surface resizes now use the geometry-only path and keep
  the existing connected window. Verified via an Android display resize:
  `update_surface window=0x0 size=720x1119 (geometry)` followed by restored
  `720x1519` rendered without present failures or connect spam.
- The virtual output head reports physical dimensions derived from Android
  density so toolkits have a realistic DPI hint (see the output scaling
  section below).

**Probe evidence**

- Forced Android rotation with `accelerometer_rotation=0; user_rotation=1/0`
  produced `update_surface ... size=1547x647`, then back to
  `size=720x1519`; the `:wayland` process PID (`14673`) stayed unchanged and
  `wayland-0` remained present. The later geometry-only resize path avoids the
  transient `ANativeWindow_lock -22` previously seen on surface replacement.
- Pressing Back twice (hide IME, then finish activity) logged
  `compositor thread stopped`, removed `wayland-0`, and a fresh launch started
  a new compositor (`PID 15222`) with the same output size.
- Opening the soft keyboard in the probe session produced the IME window and
  the guest client continued rendering without compositor restart.

**Known limitations**

- Dynamic resize changes mode/logical size; optional fractional scale
  (`wp_fractional_scale_v1`) and explicit `wl_output.transform` rotation are
  still follow-up work. Android rotation continues to resize the output mode.
- Guests may briefly queue old-size buffers during rotation; kiosk shell
  reconfigures them when the new size arrives.

### Output scaling and density mapping — implemented (desktop default, mobile option)

**Chosen method**

- uDroid is desktop-first, so the default Wayland output profile is
  **Desktop (1×)**: `wl_output.scale = 1`, fractional scale 1.0, full screen
  logical workspace, and physical head size unknown (`0×0 mm`) so clients use
  their standard 96-DPI desktop fallback. This matches X11/Lorie's default
  100% desktop scale.
- **Mobile (match Android density)** is an explicit per-device option in
  **Linux system → Settings → Wayland output scaling** (persisted by
  `WaylandOutputModeStore` in `wayland-output-mode.xml`). The preview header
  and More menu title show the active profile (for example `Mobile 1.875×`).
  It sets:
  - `wl_output.scale` integer fallback = rounded `densityDpi / 160`, clamped
    `1..4` (160/213 -> 1, 240/300/320 -> 2, 400/420/480 -> 3, 560/640+ -> 4);
  - exact fractional scale = `densityDpi / 160` (clamped `1.0..4.0`), so
    300 DPI gives 1.875× and 420 DPI gives 2.625×;
  - `wp_fractional_scale_v1.preferred_scale` in 120ths
    (`round(fractional_scale * 120)` -> 225 at 300 DPI, 315 at 420 DPI).
- Weston 14 generates the `fractional-scale-v1` protocol headers but does not
  ship a server implementation, so `backends/weston/fractional_scale.c`
  advertises the global for the single Android output, enforces one
  fractional-scale object per surface, and emits `preferred_scale` on create
  and on profile changes.
- Weston's output scaling was extended via
  `patches/weston/0004-fractional-output-scale.patch`:
  - `weston_output.fractional_scale` drives logical size
    (`floor(mode / fractional_scale)`) and the output matrix scale while
    `current_scale` remains the integer `wl_output.scale` fallback;
  - `weston_matrix_init_transform_scale()` accepts a double scale;
  - `weston_output_set_fractional_scale()` switches fractional scale at runtime
    and re-emits `xdg-output` logical size / kiosk reflow events.
- `WaylandOutputScale.profileFor(mode, densityDpi)` computes the host profile.
  `MESSAGE_OUTPUT_CONFIG`/`WaylandNativeBridge.nativeSetOutputConfig(scale,
  densityDpi, transform)` carries scale, density, and display transform through
  `uwayland_backend_ops.set_output_config`; startup values are seeded through
  `UDROID_OUTPUT_SCALE`, `UDROID_OUTPUT_DENSITY_DPI`, and
  `UDROID_OUTPUT_TRANSFORM` before `nativeStart`.
- **Output transform**: `WaylandSessionActivity` maps Android display rotation
  (`0/1/2/3`) to `wl_output.transform` (`normal/90/180/270`), updated from
  `onConfigurationChanged` and a `DisplayManager.DisplayListener` so 1<->3
  rotation changes are noticed even though both are landscape. For 90/270 the
  native mode dimensions are transposed so `wl_output` logical dimensions stay
  aligned with the Android surface orientation. The CPU presenter rotates and
  copies the native Pixman renderbuffer into the current-orientation
  `ANativeWindow` buffer; pixel input maps surface coordinates directly to
  logical coordinates using the fractional scale (surface orientation already
  matches logical orientation).
- In Mobile mode the physical head dimensions are derived from Android
  `densityDpi` (`mm = pixels * 25.4 / densityDpi`, rounded). At 720x1519 /
  300 DPI the head reports 61x129 mm; at 160 DPI it reports 114x241 mm. In
  Desktop mode the head reports `0x0 mm` so toolkits do not treat a 1× phone
  panel as a 300-DPI desktop output.
- Uncovered fractional edges are padded black: the presenter computes covered
  physical pixels with `ceil(logical * fractional_scale)` and fills any
  remainder black so stale pixels from a previous scale/rotation never leak
  into the frame.
- Obsidian/Electron previously carried a legacy
  `--force-device-scale-factor=1.0` workaround in its desktop override and
  remembered launch record; that was removed so Desktop stays 1× and Mobile
  follows `wl_output.scale`/`wp_fractional_scale_v1`. Do not force that flag in
  Wayland guest launch commands.

**Probe evidence**

- Desktop default on Debian Trixie/Obsidian (Android density 300) logs
  `android output: scale=1 densityDpi=0 mode=720x1519 logical=720x1519
  head=0x0mm fractional=1.0000 transform=0`; Obsidian fills the 720-pixel
  logical desktop width and does not rescale when `wm density` changes.
- Mobile profile at 300 DPI logs `scale=2 densityDpi=300 mode=720x1519
  logical=384x810 head=61x129mm fractional=1.8750`; at 420 DPI it logs
  `scale=3 densityDpi=420 mode=720x1519 logical=274x578 head=44x92mm
  fractional=2.6250`. `tools/wayland-probe.py density` cycles 160/240/300/420
  and validates scale, fractional scale, logical size, and physical mm.
- Rotation at live desktop rotation 1, 2, and 3 logs `transform=1/2/3` (with
  transposed mode dimensions for 90/270) and keeps the compositor PID
  unchanged. `tools/wayland-probe.py protocol` passed at rotation 0/1/2/3 at
  Mobile 1.875×, validating output transform/logical metadata, pointer/touch
  coordinate deltas, keyboard, IME, clipboard, cursor, and both drag paths.
- `tools/wayland-probe.py resize` still passed after the profile changes.

**Known limitations**

- Fractional scaling is density-derived (`densityDpi / 160`) with integer
  `wl_output.scale` fallback; there is no independent fractional slider yet.
- Flips (`flipped*` transforms) are not exposed; Android rotations map to
  normal/90/180/270 only.

### Cross-toolkit desktop/mobile validation — verified

Cross-toolkit validation ran on the Debian Trixie rootfs at Desktop 1×
(density 300), Mobile 2× (density 300; later fractional 1.875×), and Mobile 3×
(density 420; later fractional 2.625×):

- **GTK4** (`gtk4-demo`): rendered at all three scales with crisp integer
  scaling; clicking the sidebar Assistant entry changed the content pane at
  every profile. `gtk4-widget-factory` remains unsuitable on the 720-pixel
  desktop output because its 1319-pixel minimum width conflicts with the
  kiosk-shell fullscreen configure (GTK posts a larger xdg_surface geometry);
  this is a minimum-size/window-management limitation, not a scale failure.
- **Qt6** (`lineedits`, `calculator`): rendered and accepted input at all
  three scales. Focusing a `QLineEdit` and injecting the debug IME commit
  inserted `qt-ime-ok` / `qt-mobile2-ime2` / `qt-mobile3-ime2` at 1×/2×/
  3× with the Android keyboard and cursor state aligned.
  - Fixed during validation: Qt 6.8.2 crashed inside `QWaylandDisplay::
    initialize` when `zwp_primary_selection_device_v1.selection(NULL)` was
    sent synchronously from `get_device` before the client had keyboard focus.
    `primary_selection.c` now sends the initial selection only when the device
    client already holds keyboard focus; focus changes still deliver selection
    normally. Qt6 apps render cleanly after the fix.
- **Terminal** (`foot`): rendered at all scales and accepted Android keyboard
  input (`echo FOOT_OK_*` echoed in the terminal at 1×/2×/3×). After
  fractional support was added, `foot` still renders at Mobile 1.875× and logs
  its expected warning when fractional scaling is unavailable to it; GTK4 and
  Qt6 both use the advertised fractional/logical output metadata.
- **Electron/Chromium** (Obsidian): full-width desktop layout at 1× and
  phone-proportioned 2×/3× layouts matching Android density; prior IME,
  clipboard, and drag verification remains applicable, and the protocol probe
  below revalidates the host/guest bridge at all three scales.

Qt6 requiring the primary-selection focus ordering was the only toolkit crash
found; the other apps rendered and accepted input across all profiles.

### Wayland application launching — implemented

**Chosen method**

- `WaylandSessionActivity` header now has an **Apps** button. It scans
  `.desktop` files from the active rootfs with `DesktopApplicationScanner` and
  shows:
  - installed applications (including `OnlyShowIn=UDROID`/normal entries),
  - a `Weston test client` entry when `weston-simple-shm` exists,
  - a **Custom command…** entry that runs an arbitrary command through
    `/bin/sh -c` inside the rootfs.
- `RuntimeSupervisorService.launchWaylandApplication()` launches the selected
  app on the embedded Wayland display without starting X11:
  - creates the PRoot launch with `ProotApplicationLaunchBuilder.create(...,
    x11SocketDirectory = null, waylandRuntimeDirectory = sessionDir)`;
  - mounts `files/runtime/wayland` at `/tmp/udroid-wayland` and exports
    `XDG_RUNTIME_DIR=/tmp/udroid-wayland`, `WAYLAND_DISPLAY=wayland-0`,
    `XDG_SESSION_TYPE=wayland`, `GDK_BACKEND=wayland`,
    `QT_QPA_PLATFORM=wayland`, and
    `ELECTRON_OZONE_PLATFORM_HINT=wayland` (while leaving `DISPLAY` unset);
  - allows relative `Exec=` commands from `.desktop` files, resolving them
    through the guest `PATH` (same behavior as the X11 app launcher).
- Guest process switching is now managed with the same `setsid` + host-PID
  file pattern used for X11 apps. Each launch publishes its host PID, starts
  under `wrapWithPidFile()`, and the previous Wayland guest is terminated with
  a process-group `SIGKILL` (`Os.kill(-hostPid, SIGKILL)`) plus
  `Process.destroyForcibly()`. This prevents orphaned PRoot clients when
  switching apps or closing the session.
- Session reuse (`activeWaylandRootfsName`) keeps the selected app alive across
  backgrounding, and explicit Back/finish stops the current guest process and
  compositor.

**Probe evidence**

- Alpine Wayland preview `Apps` dialog listed `Zim Desktop Wiki` and
  `Weston test client` (plus `Custom command…`).
- Selecting `Zim Desktop Wiki` launched `/usr/bin/python3 /usr/bin/zim` inside
  PRoot with the Wayland environment and `/tmp/udroid-wayland` mount; the
  previous `weston-simple-shm` process was terminated.
- Selecting `Weston test client` again terminated the Zim process and replaced
  it with a fresh `weston-simple-shm` (`PID 20921`), leaving only one Wayland
  guest alive.
- The custom command dialog launched `/usr/bin/weston-simple-shm` inside
  `/bin/sh -c`; the previous test client (`20921`) was replaced by the new
  guest (`21278`). An earlier attempt with a relative `.desktop` executable
  confirmed that relative commands now launch via guest `PATH`.
- Switching guest apps and explicit Back/finish no longer leaves orphaned
  PRoot processes.

**Known limitations**

- App launching is wired into the Wayland preview header; the normal
  X11-default terminal/desktop/app launch profiles still need a user-facing
  Wayland mode selector for rootfs-wide launch defaults.
- Icons/text in the app picker use the Android dialog list; desktop-file
  icons are not yet rendered there.

### Wayland mode for normal launches, remembered apps, and session controls — implemented

**Chosen method**

- Per-rootfs **Session display** setting (`SessionDisplayModeStore`):
  - **X11 (Lorie) · default** preserves existing behavior.
  - **Wayland (embedded Weston) · experimental** makes new terminal tabs,
    normal app launches, and desktop launches use the Wayland runtime.
  - Selectable in Linux system → Settings → Session display. Applies to new
    launches; existing terminal tabs keep their original environment.
- **Terminal launches**: both cold `startRuntime()` and subsequent
  `createTerminalTab()` consult the display mode. In Wayland mode they skip
  X11 startup, bind the Wayland runtime at `/tmp/udroid-wayland`, and export
  `XDG_RUNTIME_DIR`, `WAYLAND_DISPLAY=wayland-0`, `XDG_SESSION_TYPE=wayland`,
  `GDK_BACKEND=wayland`, `QT_QPA_PLATFORM=wayland`,
  `ELECTRON_OZONE_PLATFORM_HINT=wayland`, and `XDG_CURRENT_DESKTOP=UDROID`
  without `DISPLAY=:0`. Commands typed in the terminal inherit these.
- **Desktop sessions**: `ProotDesktopLaunchBuilder` and
  `startDesktopInternal()` accept a Wayland runtime directory. In Wayland
  mode they skip X11 startup, use the active embedded Wayland session (opened
  first from the preview), set the Wayland toolkit environment, and report a
  null X11 display number (UI renders `Wayland display`). X11 mode keeps the
  original `DISPLAY=:0`/`xcb` behavior.
- **Normal app launcher**: when the rootfs display mode is Wayland, launching
  a non-terminal app from the Apps page starts `WaylandSessionActivity` with
  the selected application as its initial guest instead of launching it on
  display `:0`. Terminal applications continue to run inside the terminal,
  now with the Wayland environment. App cards show `Wayland` instead of
  `Display :0` in Wayland mode.
- **Manual/imported rootfs discovery**: `InstalledRootfsDiscovery` and the
  launch builders accept an imported rootfs when it has `etc/os-release`, a
  guest shell (`/bin/sh` or `/usr/bin/env`), and no in-progress
  `.udroid-installing` marker. This makes manually extracted systems such as
  the Debian Trixie Obsidian rootfs selectable for scanning and launching
  alongside installed rootfs entries.
- **Remembered Wayland app/command**: `WaylandLaunchStore` records the last
  launched Wayland application descriptor per rootfs (executable, arguments,
  working directory, name/id; arguments are Base64-encoded). Starting a new
  Wayland session restores that guest instead of the diagnostic
  `weston-simple-shm` client when it still exists; otherwise it falls back to
  the test client. Custom commands are remembered as `/bin/sh -c <command>`.
- **Explicit session controls**: the preview header has a **More** menu:
  - **Restart guest app** — restarts the remembered/current guest without
    restarting Weston; old guest process group is terminated first.
  - **Close preview (keep session running)** — finishes the preview Activity
    while preserving the compositor and guest.
  - **Stop Wayland session** — stops the guest and compositor, removes
    `wayland-0`, and returns to the Linux system page. The next preview start
    creates a fresh compositor and restores the remembered app.

**Probe evidence**

- Setting Alpine to Wayland mode wrote
  `wayland-session-display.xml` (`mode:proot-alpine-3.22=wayland`).
- Opening Terminal after the mode change launched PRoot with Wayland
  environment (`XDG_RUNTIME_DIR=/tmp/udroid-wayland`,
  `WAYLAND_DISPLAY=wayland-0`, `GDK_BACKEND=wayland`,
  `QT_QPA_PLATFORM=wayland`) and no `DISPLAY=:0`/X11 socket mount.
- Launching **Zim Desktop Wiki** from the Apps page in Wayland mode opened
  `WaylandSessionActivity` as the initial guest; only `python3 /usr/bin/zim`
  ran (no `weston-simple-shm`), and a fresh compositor started.
- **Restart guest app** kept compositor PID `26829`, replaced Zim PID
  `26861` with `26965`, and left exactly one guest process.
- **Stop Wayland session** returned to `MainActivity`, removed `wayland-0`,
  and killed the guest; reopening preview started Zim again as the remembered
  app (PID `27122`) with no test-client fallback.
- **Close preview** returned to `MainActivity` while preserving compositor
  `26829` and Zim `27122`; reopening reattached to the same PIDs.
- Unit tests cover Wayland terminal/desktop environment construction and
  manual imported-rootfs discovery.

**Known limitations**

- Wayland desktop sessions require an active Wayland preview window and a
  desktop environment capable of running under the embedded compositor.
- The app picker still uses text labels rather than desktop icons.
- Imported rootfs entries remain launchable/selectable but reset source
  metadata/reset availability stays unavailable unless the original source
  metadata exists.

### Host-app and compositor boundaries — refactored

**Android library boundary**

- Reusable host code now lives in the Gradle library module `:wayland-host`
  (`wayland-host/`), with package names kept stable for uDroid:
  - `WaylandDisplayView`, `WaylandCursorOverlayView`
  - `WaylandClipboardProvider`
  - `WaylandServerService`, `WaylandServerController`, `WaylandServerProtocol`
  - `WaylandNativeBridge`, `WaylandEventListener`
  - `WaylandRuntimePaths`, `WaylandHostNativeLibraries`, `WaylandHostJournal`
- The library manifest owns the `:wayland` service and
  `${applicationId}.waylandclipboard` provider declarations, so another app
  gets them by depending on `:wayland-host`. No app-specific
  `RuntimeSupervisorService`, `EventJournal`, `NativeLibraryLoader`,
  `RuntimePackStore`, PRoot, or `LinuxApplication` imports remain in
  `wayland-host/src`.
- Host-specific policy is injected:
  - `WaylandHostNativeLibraries.loader` — app/runtime-pack library loading
    (uDroid wires `NativeLibraryLoader` in `UdroidApplication`; external apps
    default to standard `System.loadLibrary`).
  - `WaylandRuntimePaths.xkbRootResolver` /
    `runtimeDirectoryResolver` — runtime pack/XKB paths.
  - `WaylandHostJournal` — optional event logging (uDroid adapts its
    `EventJournal`; default is a no-op).
- `WaylandLaunchStore` and `WaylandSessionActivity` stay in the uDroid app as
  host-specific app launcher/persistence adapters.

**Compositor backend boundary**

- `tools/wayland-embed/udroid_wayland.c` (host/JNI/event queue) no longer
  includes `libweston` or references `weston_*` types. It owns only:
  - Android event queue / JNI callbacks
  - `wl_display` creation, `wl_display_add_socket`, stop/input pipes
  - dispatch through `struct uwayland_backend_ops`
- `tools/wayland-embed/uwayland_backend.h` defines the compositor backend
  contract: start/stop/update surface, pointer/touch/key injection, gesture
  injection, clipboard content, text-input operations, and host-originated
  drag begin/move/drop/cancel hooks.
- `tools/wayland-embed/backends/weston/backend_weston.c` contains all current Weston-specific
  setup/shutdown/input/metrics integration and exports
  `uwayland_backend_weston_ops`.
- `tools/wayland-embed/backend_registry.c` selects a backend by name (default
  `weston`, or `UWAYLAND_BACKEND`); future backends implement the same vtable
  and register alongside Weston without changing Android/JNI code.
- `tools/wayland-embed/uwayland_bridge.h` isolates host callback hooks
  (`udroid_bridge_on_*`) used by protocol modules.

## Committed regression probes

The Wayland checkpoint now carries lightweight, committed probes instead of
relying only on temporary device scripts:

- **Host/backend boundary contract**:
  `tools/verify-wayland-architecture.sh` verifies that `wayland-host/src`
  stays free of uDroid app/runtime types, `udroid_wayland.c` has no
  libweston/Weston references, the backend vtable covers input/clipboard/
  text/drag hooks, Weston backend files and the three Weston patches exist,
  the library manifest owns the service/provider, and the protocol/JNI
  contract includes geometry resize, output scaling/profile, drag, touch,
  gesture, IME, and clipboard entries. It runs in CI.
- **JVM unit probes** (`:wayland-host:testDebugUnitTest`) cover:
  `WaylandDragMime` (Samsung Files `text/plain` drags advertise
  `text/uri-list` + charset aliases; image/generic file cases; deduplication),
  the `WaylandServerProtocol` message/event numbering and wire key names for
  input, gestures, text input, clipboard, drag, resize, and output config,
  `WaylandOutputScale` desktop/mobile profile math and density/scale/
  physical-size mapping, and the clipboard provider's file MIME/extension
  mapping.
- **Device resize probe**: `tools/wayland-probe.py resize` runs against a dev
  build with the Wayland preview open. It changes `wm size`, waits for the
  geometry-only `update_surface ... (geometry)` log, asserts the compositor
  PID is unchanged and that no `ANativeWindow present failed`,
  `connect: already connected`, `dequeueBuffer failed`, or `Fatal signal`
  appears, then restores the previous size and verifies the restore geometry
  event. `tools/test_wayland_probe.py` unit-tests the parser/analyzer logic
  without a device.
- **Device density probe**: `tools/wayland-probe.py density` reads the
  persisted output profile from the app's `wayland-output-mode.xml`, cycles
  Android `wm density` through 160, 240, 300, and 420, validates either the
  unchanged desktop profile or each mobile `output config` line (scale,
  logical dimensions, physical mm), checks for forbidden logs, asserts the
  compositor PID stays unchanged, and restores the previous density override.
  `tools/test_wayland_probe.py` covers the parser/validator helpers.
- **Guest Wayland protocol probe**: `tools/wayland-probe-client/
  udroid-wayland-probe.c` is a small guest client built by
  `tools/build-wayland-probe-client.sh` and launched directly through the
  installed PRoot runtime by `tools/wayland-probe.py protocol`. It logs
  `wl_output` metadata, maps an SHM surface with a test pattern, and records
  pointer/touch/keyboard/IME/clipboard/data-device/cursor events to
  `/tmp/udroid-wayland/wayland-probe.log`. The device probe asserts:
  - output scale, logical/buffer dimensions, and physical mm for the active
    profile;
  - pointer tap and touch tap/swipe coordinate deltas match the output scale,
    including after switching touch modes;
  - key events, text-input commit, host→guest and guest→Android clipboard
    text/HTML, cursor visibility/shape, host→guest drag enter/motion/drop with
    coordinates and payload, and guest→Android drag handoff/roundtrip.

  Debug-only ADB broadcast hooks in `WaylandSessionActivity` drive IME commit,
  clipboard set/get, host drag simulation, cursor logs, keyboard dismissal
  (`hide_keyboard`), and profile changes; they are compiled only for debug
  builds (`BuildConfig.DEBUG`). The probe passed on device at Desktop 1×,
  Mobile 1.875×, Mobile 2.625×, and at display rotations 0/1/2/3 with the
  compositor PID unchanged.
- **CI enforcement**: `.github/workflows/android.yml` runs the architecture
  contract, probe-helper unit tests, and existing debug-helper tests on every
  Android build; `testDebugUnitTest` runs the Wayland JVM protocol tests.

Device-only drag/IME/clipboard/gesture protocol clients are still future
probes; the current resize probe covers the popup/freeform regression that
previously froze the last presented frame.

## Remaining work

1. **Hardware acceleration and DMA-BUF/GPU buffer import — top priority**
   - Add a capability-gated GPU output path for the embedded Weston session:
     probe the app's EGL/GLES, AHardwareBuffer, and DMA-BUF import support at
     startup, log the selected route and fallback reason, and keep the current
     Pixman/SHM-presenter path as the safe default until the GPU route passes.
   - Reuse the existing validated gfxstream AHardwareBuffer transport and
     presenter lifecycle (`ahb_transport_protocol.h`, resource/generation
     identity, acquire/release fences) instead of assuming raw app-facing
     DMA-BUF EGL import or a fabricated DRM render node.
   - Wire guest Wayland clients to accelerated EGL/Vulkan only after buffer
     metadata, format/modifier negotiation, acquire fences, release fences,
     and stale-resource retirement are verified end to end. Do not advertise
     `zwp_linux_dmabuf_v1` until the compositor import path is truthful.
   - Extend `tools/wayland-probe.py` with GPU/DMA-BUF checks covering route
     selection, pixel correctness, fence/reuse ordering, resize/rotation,
     surface detach/reattach, fallback behavior, and sustained frame pacing on
     Debian Trixie/Obsidian.
   - Phase 1 and Phase 2 app-side probes are implemented and verified in
     [`ZERO_COPY_WAYLAND_PRESENTER_PROBE.md`](ZERO_COPY_WAYLAND_PRESENTER_PROBE.md):
     `AHardwareBuffer -> EGLImage -> GLES -> EGLSurface` with explicit fences,
     zero CPU-copy counters, and correct scaling/rotation across all
     `1×/1.875×/2.625×` and `0/1/2/3` configurations on SM-M326B, plus a
     same-UID separate-process AHB handle transport with
     `REGISTER_BUFFER/ACQUIRE_FENCE/RELEASE_FENCE/REUSE_READY` lifecycle.
     `tools/zerocopy-probe.py` automates both in-process and `--external`
     matrices.
2. Optionally map guest Wayland drag icon surfaces to Android drag shadows and
   report Android drop results back to guest data sources.
3. Extend the committed guest protocol probe with multi-touch gestures,
   image/URI rich clipboard/drag payloads, and cursor-shape visual comparison
   beyond the current pointer/touch/keyboard/IME/text clipboard/host- and
   guest-drag checks.
4. XWayland and multi-window Wayland shell stay deferred until the GPU/DMA-BUF
   path is qualified.
