package org.randomcoder.udroid.wayland;

import android.content.Context;
import android.view.Surface;

final class WaylandNativeBridge {
    private static final String[] DEPENDENCIES = {
        "android-support",
        "ffi",
        "wayland-server",
        "wayland-client",
        "pixman-1",
        "xkbcommon",
        "drm",
    };

    interface PlatformListener {
        void onGuestClipboardContent(
                String plain,
                String html,
                String uriList,
                byte[] image,
                String imageMime);

        void onGuestDragContent(
                String plain,
                String html,
                String uriList,
                byte[] image,
                String imageMime);

        void onTextInputState(
                boolean enabled,
                int contentHint,
                int contentPurpose,
                int availableActions,
                String surroundingText,
                int cursor,
                int anchor,
                int cursorX,
                int cursorY,
                int cursorWidth,
                int cursorHeight);

        void onTextInputPanel(boolean show);

        void onPointerCursorVisible(boolean visible);

        void onPointerCursorShape(int shape);
    }

    private static volatile PlatformListener platformListener;

    private WaylandNativeBridge() {}

    static void ensureLoaded(Context context) {
        for (String dependency : DEPENDENCIES) {
            WaylandHostNativeLibraries.INSTANCE.load(context, dependency);
        }
        WaylandHostNativeLibraries.INSTANCE.load(context, "udroid_wayland");
    }

    static void setPlatformListener(PlatformListener listener) {
        platformListener = listener;
    }

    /** Called from the compositor thread through JNI. */
    private static void onGuestClipboardContent(
            String plain,
            String html,
            String uriList,
            byte[] image,
            String imageMime) {
        PlatformListener listener = platformListener;
        if (listener != null) {
            listener.onGuestClipboardContent(plain, html, uriList, image, imageMime);
        }
    }

    /** Called from the compositor thread through JNI. */
    private static void onGuestDragContent(
            String plain,
            String html,
            String uriList,
            byte[] image,
            String imageMime) {
        PlatformListener listener = platformListener;
        if (listener != null) {
            listener.onGuestDragContent(plain, html, uriList, image, imageMime);
        }
    }

    /** Called from the compositor thread through JNI. */
    private static void onTextInputState(
            boolean enabled,
            int contentHint,
            int contentPurpose,
            int availableActions,
            String surroundingText,
            int cursor,
            int anchor,
            int cursorX,
            int cursorY,
            int cursorWidth,
            int cursorHeight) {
        PlatformListener listener = platformListener;
        if (listener != null) {
            listener.onTextInputState(
                    enabled,
                    contentHint,
                    contentPurpose,
                    availableActions,
                    surroundingText,
                    cursor,
                    anchor,
                    cursorX,
                    cursorY,
                    cursorWidth,
                    cursorHeight);
        }
    }

    /** Called from the compositor thread through JNI. */
    private static void onTextInputPanel(boolean show) {
        PlatformListener listener = platformListener;
        if (listener != null) listener.onTextInputPanel(show);
    }

    /** Called from the compositor thread through JNI. */
    private static void onPointerCursorVisible(boolean visible) {
        PlatformListener listener = platformListener;
        if (listener != null) listener.onPointerCursorVisible(visible);
    }

    /** Called from the compositor thread through JNI. */
    private static void onPointerCursorShape(int shape) {
        PlatformListener listener = platformListener;
        if (listener != null) listener.onPointerCursorShape(shape);
    }

    static native boolean nativeStart(
            Surface surface,
            int width,
            int height,
            int refresh,
            String socketName);

    static native void nativeStop();

    static native boolean nativeUpdateSurface(Surface surface, int width, int height);

    static native boolean nativeResizeSurface(int width, int height);

    static native boolean nativeSetOutputConfig(int scale, int densityDpi, int transform);

    static native void nativePointerMotionAbsolute(double x, double y);

    static native void nativePointerMotionRelative(double dx, double dy);

    static native void nativePointerAxis(
            double dx,
            double dy,
            int source,
            boolean discreteX,
            int stepsX,
            boolean discreteY,
            int stepsY);

    static native void nativePointerButton(int button, boolean pressed);

    static native void nativeKey(int keycode, boolean pressed);

    static native void nativeTouchDown(double x, double y, int id);

    static native void nativeTouchMotion(double x, double y, int id);

    static native void nativeTouchUp(int id);

    static native void nativeTouchFrame();

    static native void nativeTouchCancel();

    static native void nativeGestureSwipeBegin(int fingers);

    static native void nativeGestureSwipeUpdate(double dx, double dy);

    static native void nativeGestureSwipeEnd(boolean cancelled);

    static native void nativeGesturePinchBegin(int fingers);

    static native void nativeGesturePinchUpdate(
            double dx, double dy, double scale, double rotation);

    static native void nativeGesturePinchEnd(boolean cancelled);

    static native void nativeGestureHoldBegin(int fingers);

    static native void nativeGestureHoldEnd(boolean cancelled);

    static native void nativeSetClipboardContent(
            String plain,
            String html,
            String uriList,
            String imagePath,
            String imageMime,
            String fallbackImagePath,
            String fallbackImageMime);

    static native void nativeDragBegin(String mimeTypes, double x, double y);

    static native void nativeDragMove(double x, double y);

    static native void nativeDragDrop(
            double x,
            double y,
            String plain,
            String html,
            String uriList,
            String imagePath,
            String imageMime,
            String fallbackImagePath,
            String fallbackImageMime);

    static native void nativeDragCancel();

    static native void nativeTextInputCommit(String text);

    static native void nativeTextInputPreedit(String text, int cursorBytes);

    static native void nativeTextInputDelete(int beforeLength, int afterLength);

    static native void nativeTextInputAction(int action);
}
