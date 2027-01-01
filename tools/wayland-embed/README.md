# Embedded Wayland host layout

- **Host core (compositor-agnostic):**
  - `udroid_wayland.c` — JNI entry points, Android input queue, `wl_display`
    creation/socket setup, and dispatch through a backend vtable.
  - `backend_registry.c` — backend lookup/selection (`UWAYLAND_BACKEND`).
  - `uwayland_backend.h` — compositor backend ABI (`struct uwayland_backend_ops`).
  - `uwayland_bridge.h` — host callback contract implemented by JNI layer.
- **Weston backend (compositor-specific):** `backends/weston/`
  - `backend_weston.c` — Weston compositor setup/teardown and ops table.
  - `android.c` — Android ANativeWindow output backend and seat/input bridge.
  - `clipboard.c`, `drag.c`, `guest_drag.c`, `primary_selection.c`,
    `text_input.c`, `cursor_shape.c`, `input_gestures.c` — Weston protocol/seat
    bridges (`drag.c` provides the host-originated data source for Android
    drops; `guest_drag.c` captures guest `start_drag` sources for Android
    system drags).
- **Other compositors:** implement `uwayland_backend_ops`, register the ops
  table in `backend_registry.c`, and keep all libweston/Weston code under its
  own `backends/<name>/` directory. The JNI/Android host layer does not need
  changes.
