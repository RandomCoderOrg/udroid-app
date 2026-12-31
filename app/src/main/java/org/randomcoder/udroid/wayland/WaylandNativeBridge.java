package org.randomcoder.udroid.wayland;

import android.content.Context;
import android.view.Surface;
import org.randomcoder.udroid.runtime.NativeLibraryLoader;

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
        void onGuestClipboardText(String text);

        void onTextInputState(
                boolean enabled,
                int contentHint,
                int contentPurpose,
                String surroundingText,
                int cursor,
                int anchor,
                int cursorX,
                int cursorY,
                int cursorWidth,
                int cursorHeight);
    }

    private static volatile PlatformListener platformListener;

    private WaylandNativeBridge() {}

    static void ensureLoaded(Context context) {
        for (String dependency : DEPENDENCIES) {
            NativeLibraryLoader.INSTANCE.load(context, dependency);
        }
        NativeLibraryLoader.INSTANCE.load(context, "udroid_wayland");
    }

    static void setPlatformListener(PlatformListener listener) {
        platformListener = listener;
    }

    /** Called from the compositor thread through JNI. */
    private static void onGuestClipboardText(String text) {
        PlatformListener listener = platformListener;
        if (listener != null) listener.onGuestClipboardText(text);
    }

    /** Called from the compositor thread through JNI. */
    private static void onTextInputState(
            boolean enabled,
            int contentHint,
            int contentPurpose,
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
                    surroundingText,
                    cursor,
                    anchor,
                    cursorX,
                    cursorY,
                    cursorWidth,
                    cursorHeight);
        }
    }

    static native boolean nativeStart(
            Surface surface,
            int width,
            int height,
            int refresh,
            String socketName);

    static native void nativeStop();

    static native boolean nativeUpdateSurface(Surface surface, int width, int height);

    static native void nativePointerMotionAbsolute(double x, double y);

    static native void nativePointerMotionRelative(double dx, double dy);

    static native void nativePointerAxis(double horizontal, double vertical);

    static native void nativePointerButton(int button, boolean pressed);

    static native void nativeKey(int keycode, boolean pressed);

    static native void nativeSetClipboardText(String text);

    static native void nativeTextInputCommit(String text);

    static native void nativeTextInputPreedit(String text);

    static native void nativeTextInputDelete(int beforeLength, int afterLength);

    static native void nativeTextInputAction(int action);
}
