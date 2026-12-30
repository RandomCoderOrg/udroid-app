package org.randomcoder.udroid.x11;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import org.randomcoder.udroid.runtime.NativeLibraryLoader;

final class X11NativeBridge {
    private X11NativeBridge() {}

    static void ensureLoaded(Context context) {
        NativeLibraryLoader.INSTANCE.load(context, "Xlorie");
    }

    static native boolean start(String[] arguments);
    static native ParcelFileDescriptor getXConnection();
    static native void windowChanged(Surface surface);
    static native void cursorWindowChanged(Surface surface);
}
