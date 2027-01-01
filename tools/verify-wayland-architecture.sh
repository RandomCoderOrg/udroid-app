#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

fail() {
    echo "Wayland architecture contract failed: $*" >&2
    exit 1
}

require_file() {
    [[ -f "$ROOT/$1" ]] || fail "missing file $1"
}

require_text() {
    local file="$1"
    local pattern="$2"
    grep -Eq -- "$pattern" "$ROOT/$file" || fail "$file is missing pattern: $pattern"
}

reject_text() {
    local file="$1"
    local pattern="$2"
    if grep -Eq -- "$pattern" "$ROOT/$file"; then
        fail "$file contains forbidden pattern: $pattern"
    fi
}

# The reusable Android host library must stay free of uDroid app/runtime types.
if grep -RInE \
    'org\.randomcoder\.udroid\.(runtime|linuxapps)|EventJournal|RuntimePackStore|NativeLibraryLoader|UdroidApplication' \
    "$ROOT/wayland-host/src/main"; then
    fail "wayland-host contains uDroid-specific dependencies"
fi

# Generic host/JNI layer must not depend on Weston or any other compositor.
reject_text "tools/wayland-embed/udroid_wayland.c" 'libweston|weston_|backend_weston'
require_text "tools/wayland-embed/uwayland_backend.h" 'struct uwayland_backend_ops'

for op in \
    start stop update_surface set_output_config \
    pointer_motion_absolute pointer_motion_relative pointer_axis pointer_button key \
    touch_down touch_motion touch_up touch_frame touch_cancel \
    gesture_swipe_begin gesture_pinch_update gesture_hold_end \
    set_clipboard_content text_commit text_preedit \
    drag_begin drag_move drag_drop drag_cancel; do
    require_text "tools/wayland-embed/uwayland_backend.h" "\(\*${op}\)"
done

require_file "tools/wayland-embed/backend_registry.c"
require_text "tools/wayland-embed/backend_registry.c" 'uwayland_backend_weston_ops'

for file in \
    backend_weston.c android.c clipboard.c drag.c guest_drag.c \
    primary_selection.c text_input.c cursor_shape.c input_gestures.c \
    fractional_scale.c; do
    require_file "tools/wayland-embed/backends/weston/$file"
done

for patch in \
    0001-android-embed.patch \
    0002-host-drag-source.patch \
    0003-guest-drag-hooks.patch \
    0004-fractional-output-scale.patch; do
    require_file "patches/weston/$patch"
done

require_text "wayland-host/src/main/AndroidManifest.xml" 'WaylandServerService'
require_text "wayland-host/src/main/AndroidManifest.xml" '\$\{applicationId\}\.waylandclipboard'

for symbol in \
    MESSAGE_GEOMETRY MESSAGE_OUTPUT_CONFIG MESSAGE_DRAG_BEGIN MESSAGE_DRAG_MOVE MESSAGE_DRAG_DROP MESSAGE_DRAG_CANCEL \
    KEY_OUTPUT_TRANSFORM \
    MESSAGE_CLIPBOARD_SET MESSAGE_TEXT_PREEDIT MESSAGE_TEXT_DELETE MESSAGE_TEXT_ACTION \
    MESSAGE_TOUCH_DOWN MESSAGE_TOUCH_CANCEL MESSAGE_GESTURE_PINCH_UPDATE MESSAGE_GESTURE_HOLD_END \
    EVENT_CLIPBOARD_CONTENT EVENT_DRAG_CONTENT EVENT_CURSOR_VISIBLE EVENT_CURSOR_SHAPE; do
    require_text "wayland-host/src/main/java/org/randomcoder/udroid/wayland/WaylandServerProtocol.kt" "$symbol"
done

require_text "wayland-host/src/main/java/org/randomcoder/udroid/wayland/WaylandNativeBridge.java" 'nativeResizeSurface'
for symbol in \
    nativeUpdateSurface nativeResizeSurface nativeSetOutputConfig nativeDragBegin nativeDragDrop \
    nativeSetClipboardContent nativeTouchFrame nativeGesturePinchEnd; do
    require_text "tools/verify-release-jni-contract.sh" "$symbol"
done

require_file "wayland-host/src/main/java/org/randomcoder/udroid/wayland/WaylandDragMime.kt"
require_text "app/src/main/java/org/randomcoder/udroid/ui/WaylandSessionActivity.kt" 'WaylandDragMime\.advertisedMimes'

require_file "wayland-host/src/main/java/org/randomcoder/udroid/wayland/WaylandOutputScale.kt"
require_file "app/src/main/java/org/randomcoder/udroid/wayland/WaylandOutputModeStore.kt"
require_text "wayland-host/src/main/java/org/randomcoder/udroid/wayland/WaylandOutputScale.kt" 'profileFor'
require_text "app/src/main/java/org/randomcoder/udroid/ui/WaylandSessionActivity.kt" 'WaylandOutputScale\.profileFor'
require_text "app/src/main/java/org/randomcoder/udroid/ui/WaylandSessionActivity.kt" 'WaylandOutputModeStore'
require_text "app/src/main/java/org/randomcoder/udroid/ui/WaylandSessionActivity.kt" 'WaylandOutputMode\.DESKTOP'
require_text "app/src/main/java/org/randomcoder/udroid/ui/LinuxSystemPage.kt" 'WaylandOutputModeSetting'
require_text "app/src/main/java/org/randomcoder/udroid/ui/LinuxSystemPage.kt" 'WaylandOutputModeStore'
require_text "wayland-host/src/main/java/org/randomcoder/udroid/wayland/WaylandServerController.kt" 'MESSAGE_OUTPUT_CONFIG'
require_text "wayland-host/src/main/java/org/randomcoder/udroid/wayland/WaylandServerService.kt" 'nativeSetOutputConfig'
require_text "tools/wayland-embed/backends/weston/android.c" 'weston_head_set_physical_size'
require_text "tools/wayland-embed/backends/weston/android.c" 'weston_output_mode_set_native'
require_text "tools/wayland-embed/backends/weston/android.c" 'android_surface_to_global'
require_text "tools/wayland-embed/backends/weston/android.c" 'android_present_to_buffer'
require_text "tools/wayland-embed/backends/weston/fractional_scale.c" 'wp_fractional_scale_manager_v1_interface'
require_text "tools/wayland-embed/backends/weston/fractional_scale.c" 'wp_fractional_scale_v1_send_preferred_scale'
require_text "tools/wayland-embed/meson.build" 'fractional-scale-v1-protocol.c'

require_file "app/src/main/cpp/zero_copy_probe.cpp"
require_file "app/src/main/java/org/randomcoder/udroid/zerocopy/ZeroCopyProbeGeometry.kt"
require_file "app/src/dev/java/org/randomcoder/udroid/zerocopy/ZeroCopyPresenterProbeActivity.kt"
require_file "app/src/dev/java/org/randomcoder/udroid/zerocopy/ZeroCopyPresenterProbeView.kt"
require_file "app/src/dev/java/org/randomcoder/udroid/zerocopy/ZeroCopyProducer.kt"
require_file "app/src/dev/java/org/randomcoder/udroid/zerocopy/ZeroCopyProducerService.kt"
require_text "app/src/dev/AndroidManifest.xml" 'zerocopy_producer'
require_text "app/src/main/cpp/zero_copy_probe.cpp" 'AHardwareBuffer EGLImage import failed'
require_text "app/src/main/cpp/zero_copy_probe.cpp" 'cpu_copy_bytes_ = 0'
require_text "app/src/main/cpp/zero_copy_probe.cpp" 'UDROID_AHB_ACQUIRE_FENCE'
require_text "app/src/main/cpp/zero_copy_probe.cpp" 'UDROID_AHB_RELEASE_FENCE'
require_text "app/src/main/cpp/zero_copy_probe.cpp" 'UDROID_AHB_REUSE_READY'
require_text "app/src/main/cpp/zero_copy_probe.cpp" 'SO_PEERCRED'
require_file "tools/zerocopy-probe.py"
require_text "tools/zerocopy-probe.py" 'external same-UID AHB socket'
require_file "tools/wayland-probe-client/udroid-wayland-probe.c"
require_file "tools/build-wayland-probe-client.sh"
require_text "tools/wayland-probe-client/udroid-wayland-probe.c" 'zwp_text_input_v3'
require_text "tools/wayland-probe-client/udroid-wayland-probe.c" 'wl_data_device_start_drag'
require_text "tools/wayland-probe-client/udroid-wayland-probe.c" 'drag_source'
require_text "tools/wayland-probe.py" 'def probe_protocol'
require_text "tools/wayland-embed/backends/weston/primary_selection.c" 'focused == device_client'

echo "Wayland architecture contract passed"
