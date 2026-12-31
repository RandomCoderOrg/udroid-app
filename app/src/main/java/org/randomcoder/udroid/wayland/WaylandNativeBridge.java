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

    private WaylandNativeBridge() {}

    static void ensureLoaded(Context context) {
        for (String dependency : DEPENDENCIES) {
            NativeLibraryLoader.INSTANCE.load(context, dependency);
        }
        NativeLibraryLoader.INSTANCE.load(context, "udroid_wayland");
    }

    static native boolean nativeStart(
            Surface surface,
            int width,
            int height,
            int refresh,
            String socketName
    );

    static native void nativeStop();

    static native void nativePointerMotionAbsolute(double x, double y);

    static native void nativePointerMotionRelative(double dx, double dy);

    static native void nativePointerButton(int button, boolean pressed);

    static native void nativeKey(int keycode, boolean pressed);
}
