#!/usr/bin/env bash
set -euo pipefail

apk="${1:?usage: verify-release-jni-contract.sh <release.apk>}"

if [[ ! -f "$apk" ]]; then
    echo "Release APK does not exist: $apk" >&2
    exit 1
fi

apkanalyzer="${APKANALYZER:-}"
if [[ -z "$apkanalyzer" ]]; then
    apkanalyzer="$(command -v apkanalyzer || true)"
fi
if [[ -z "$apkanalyzer" ]]; then
    sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
    if [[ -n "$sdk_root" ]]; then
        apkanalyzer="$sdk_root/cmdline-tools/latest/bin/apkanalyzer"
    fi
fi
if [[ -z "$apkanalyzer" || ! -x "$apkanalyzer" ]]; then
    echo "apkanalyzer was not found in PATH or the Android SDK" >&2
    exit 1
fi

dex_listing="$(mktemp)"
trap 'rm -f "$dex_listing"' EXIT
"$apkanalyzer" dex packages --defined-only "$apk" > "$dex_listing"

required_symbols=(
    "org.randomcoder.udroid.x11.X11DisplayView long nativeInit()"
    "org.randomcoder.udroid.x11.X11DisplayView void nativeDestroy(long)"
    "org.randomcoder.udroid.x11.X11DisplayView void setViewport(long,int,int,int,int,int,int,int)"
    "org.randomcoder.udroid.x11.X11DisplayView void setFiltering(long,int)"
    "org.randomcoder.udroid.x11.X11DisplayView void connect(long,int)"
    "org.randomcoder.udroid.x11.X11DisplayView boolean connected(long)"
    "org.randomcoder.udroid.x11.X11DisplayView void sendWindowChange(long,int,int,int,java.lang.String)"
    "org.randomcoder.udroid.x11.X11DisplayView void sendMouseEvent(long,float,float,int,boolean,boolean)"
    "org.randomcoder.udroid.x11.X11DisplayView void sendTouchEvent(long,int,int,int,int)"
    "org.randomcoder.udroid.x11.X11DisplayView void sendTouchFrame(long,int[],int)"
    "org.randomcoder.udroid.x11.X11DisplayView boolean sendKeyEvent(long,int,int,boolean)"
    "org.randomcoder.udroid.x11.X11DisplayView void sendTextEvent(long,byte[])"
    "org.randomcoder.udroid.x11.X11DisplayView void sendLockKeysState(long,int)"
    "org.randomcoder.udroid.x11.X11DisplayView boolean getCursorState(long,int[])"
    "org.randomcoder.udroid.x11.X11DisplayView void resetIme()"
    "org.randomcoder.udroid.x11.X11DisplayView void clientConnectedStateChanged()"
    "org.randomcoder.udroid.x11.X11DisplayView void serverHeartbeat(long)"
    "org.randomcoder.udroid.x11.X11DisplayView void setRendererViewport(int,int,int,int,float,float,float,float)"
    "org.randomcoder.udroid.x11.X11DisplayView void onSyncReply(int)"
    "org.randomcoder.udroid.x11.X11DisplayView void setClipboardText(java.lang.String)"
    "org.randomcoder.udroid.x11.X11DisplayView void requestClipboard()"
    "org.randomcoder.udroid.x11.X11NativeBridge boolean start(java.lang.String[])"
    "org.randomcoder.udroid.x11.X11NativeBridge android.os.ParcelFileDescriptor getXConnection()"
    "org.randomcoder.udroid.x11.X11NativeBridge void windowChanged(android.view.Surface)"
    "org.randomcoder.udroid.x11.X11NativeBridge void cursorWindowChanged(android.view.Surface)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge boolean nativeStart(android.view.Surface,int,int,int,java.lang.String)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeStop()"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge boolean nativeUpdateSurface(android.view.Surface,int,int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge boolean nativeResizeSurface(int,int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge boolean nativeSetOutputConfig(int,int,int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativePointerMotionAbsolute(double,double)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativePointerMotionRelative(double,double)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativePointerAxis(double,double,int,boolean,int,boolean,int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativePointerButton(int,boolean)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeKey(int,boolean)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeTouchDown(double,double,int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeTouchMotion(double,double,int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeTouchUp(int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeTouchFrame()"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeTouchCancel()"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeGestureSwipeBegin(int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeGestureSwipeUpdate(double,double)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeGestureSwipeEnd(boolean)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeGesturePinchBegin(int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeGesturePinchUpdate(double,double,double,double)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeGesturePinchEnd(boolean)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeGestureHoldBegin(int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeGestureHoldEnd(boolean)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeSetClipboardContent(java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeDragBegin(java.lang.String,double,double)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeDragMove(double,double)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeDragDrop(double,double,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeDragCancel()"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeTextInputCommit(java.lang.String)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeTextInputPreedit(java.lang.String,int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeTextInputDelete(int,int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void nativeTextInputAction(int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void onGuestClipboardContent(java.lang.String,java.lang.String,java.lang.String,byte[],java.lang.String)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void onTextInputState(boolean,int,int,int,java.lang.String,int,int,int,int,int,int)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void onTextInputPanel(boolean)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void onPointerCursorVisible(boolean)"
    "org.randomcoder.udroid.wayland.WaylandNativeBridge void onPointerCursorShape(int)"
)

missing=0
for symbol in "${required_symbols[@]}"; do
    if ! grep -Fq "$symbol" "$dex_listing"; then
        echo "Missing release JNI symbol: $symbol" >&2
        missing=1
    fi
done

if (( missing )); then
    exit 1
fi

echo "Release JNI contract verified (${#required_symbols[@]} symbols)."
