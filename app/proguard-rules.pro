# Keep explicit managed/native boundaries used by embedded runtime components.

# libXlorie resolves these classes and methods by their exact JNI names.
# They are not all called from managed code, so R8 would otherwise remove
# methods such as sendTouchEvent from optimized release builds.
-keep class org.randomcoder.udroid.x11.X11DisplayView {
    native <methods>;
    public void resetIme();
    public void setClipboardText(java.lang.String);
    public void requestClipboard();
    private void clientConnectedStateChanged();
    private void serverHeartbeat(long);
    private void setRendererViewport(int,int,int,int,float,float,float,float);
    private void onSyncReply(int);
}

-keep class org.randomcoder.udroid.x11.X11NativeBridge {
    native <methods>;
}

# The optional gfxstream presenter is entered through exact JNI names.
-keep class org.randomcoder.udroid.gfxstream.AhbSurfacePresenterView { *; }

# libudroid_wayland resolves the embedded Weston JNI bridge and its
# compositor-thread callbacks by exact names.
-keep class org.randomcoder.udroid.wayland.WaylandNativeBridge { *; }
-keep class org.randomcoder.udroid.wayland.WaylandNativeBridge$* { *; }
-keep class org.randomcoder.udroid.ui.WaylandClipboardProvider { *; }
