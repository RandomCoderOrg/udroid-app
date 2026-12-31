package org.randomcoder.udroid.wayland;

import android.content.Context;
import android.graphics.PixelFormat;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewConfiguration;

public final class WaylandDisplayView extends SurfaceView implements SurfaceHolder.Callback {
    public interface Listener {
        void onWaylandSurfaceChanged(Surface surface, int width, int height);

        void onWaylandSurfaceDestroyed();

        void onWaylandPointerMotion(double dx, double dy);

        void onWaylandPointerButton(int button, boolean pressed);

        void onWaylandKey(int keycode, boolean pressed);
    }

    private static final int BUTTON_LEFT = 272;
    private static final double TRACKPAD_SPEED = 1.25;

    private final float touchSlop;
    private Listener listener;
    private int activePointerId = -1;
    private float lastX;
    private float lastY;
    private float totalX;
    private float totalY;
    private boolean dragging;

    public WaylandDisplayView(Context context) {
        super(context);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        getHolder().setFormat(PixelFormat.RGBA_8888);
        getHolder().addCallback(this);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setKeepScreenOn(true);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void publishCurrentSurface() {
        Surface surface = getHolder().getSurface();
        if (surface != null && surface.isValid() && getWidth() > 0 && getHeight() > 0) {
            if (listener != null) {
                listener.onWaylandSurfaceChanged(surface, getWidth(), getHeight());
            }
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        publishCurrentSurface();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (listener != null && holder.getSurface().isValid()) {
            listener.onWaylandSurfaceChanged(holder.getSurface(), width, height);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (listener != null) {
            listener.onWaylandSurfaceDestroyed();
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (listener == null) return super.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                activePointerId = event.getPointerId(0);
                lastX = event.getX(0);
                lastY = event.getY(0);
                totalX = 0f;
                totalY = 0f;
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                int index = event.findPointerIndex(activePointerId);
                if (index < 0) return true;
                float x = event.getX(index);
                float y = event.getY(index);
                float dx = x - lastX;
                float dy = y - lastY;
                lastX = x;
                lastY = y;
                totalX += dx;
                totalY += dy;
                if (!dragging && totalX * totalX + totalY * totalY > touchSlop * touchSlop) {
                    dragging = true;
                }
                if (dx != 0f || dy != 0f) {
                    listener.onWaylandPointerMotion(dx * TRACKPAD_SPEED, dy * TRACKPAD_SPEED);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (!dragging) {
                    listener.onWaylandPointerButton(BUTTON_LEFT, true);
                    listener.onWaylandPointerButton(BUTTON_LEFT, false);
                }
                activePointerId = -1;
                dragging = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                activePointerId = -1;
                dragging = false;
                return true;
            default:
                return true;
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int evdev = evdevKeyCode(keyCode, event);
        if (listener != null && evdev >= 0) {
            listener.onWaylandKey(evdev, true);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        int evdev = evdevKeyCode(keyCode, event);
        if (listener != null && evdev >= 0) {
            listener.onWaylandKey(evdev, false);
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    private static int evdevKeyCode(int keyCode, KeyEvent event) {
        int scanCode = event.getScanCode();
        if (scanCode > 0) return scanCode;
        switch (keyCode) {
            case KeyEvent.KEYCODE_ESCAPE: return 1;
            case KeyEvent.KEYCODE_1: return 2;
            case KeyEvent.KEYCODE_2: return 3;
            case KeyEvent.KEYCODE_3: return 4;
            case KeyEvent.KEYCODE_4: return 5;
            case KeyEvent.KEYCODE_5: return 6;
            case KeyEvent.KEYCODE_6: return 7;
            case KeyEvent.KEYCODE_7: return 8;
            case KeyEvent.KEYCODE_8: return 9;
            case KeyEvent.KEYCODE_9: return 10;
            case KeyEvent.KEYCODE_0: return 11;
            case KeyEvent.KEYCODE_MINUS: return 12;
            case KeyEvent.KEYCODE_EQUALS: return 13;
            case KeyEvent.KEYCODE_DEL: return 14;
            case KeyEvent.KEYCODE_TAB: return 15;
            case KeyEvent.KEYCODE_Q: return 16;
            case KeyEvent.KEYCODE_W: return 17;
            case KeyEvent.KEYCODE_E: return 18;
            case KeyEvent.KEYCODE_R: return 19;
            case KeyEvent.KEYCODE_T: return 20;
            case KeyEvent.KEYCODE_Y: return 21;
            case KeyEvent.KEYCODE_U: return 22;
            case KeyEvent.KEYCODE_I: return 23;
            case KeyEvent.KEYCODE_O: return 24;
            case KeyEvent.KEYCODE_P: return 25;
            case KeyEvent.KEYCODE_LEFT_BRACKET: return 26;
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return 27;
            case KeyEvent.KEYCODE_ENTER: return 28;
            case KeyEvent.KEYCODE_CTRL_LEFT: return 29;
            case KeyEvent.KEYCODE_A: return 30;
            case KeyEvent.KEYCODE_S: return 31;
            case KeyEvent.KEYCODE_D: return 32;
            case KeyEvent.KEYCODE_F: return 33;
            case KeyEvent.KEYCODE_G: return 34;
            case KeyEvent.KEYCODE_H: return 35;
            case KeyEvent.KEYCODE_J: return 36;
            case KeyEvent.KEYCODE_K: return 37;
            case KeyEvent.KEYCODE_L: return 38;
            case KeyEvent.KEYCODE_SEMICOLON: return 39;
            case KeyEvent.KEYCODE_APOSTROPHE: return 40;
            case KeyEvent.KEYCODE_GRAVE: return 41;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return 42;
            case KeyEvent.KEYCODE_BACKSLASH: return 43;
            case KeyEvent.KEYCODE_Z: return 44;
            case KeyEvent.KEYCODE_X: return 45;
            case KeyEvent.KEYCODE_C: return 46;
            case KeyEvent.KEYCODE_V: return 47;
            case KeyEvent.KEYCODE_B: return 48;
            case KeyEvent.KEYCODE_N: return 49;
            case KeyEvent.KEYCODE_M: return 50;
            case KeyEvent.KEYCODE_COMMA: return 51;
            case KeyEvent.KEYCODE_PERIOD: return 52;
            case KeyEvent.KEYCODE_SLASH: return 53;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 54;
            case KeyEvent.KEYCODE_ALT_LEFT: return 56;
            case KeyEvent.KEYCODE_SPACE: return 57;
            case KeyEvent.KEYCODE_CAPS_LOCK: return 58;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 100;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 97;
            case KeyEvent.KEYCODE_MOVE_HOME: return 102;
            case KeyEvent.KEYCODE_MOVE_END: return 107;
            case KeyEvent.KEYCODE_DPAD_UP: return 103;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 105;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 106;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 108;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 111;
            default: return -1;
        }
    }
}
