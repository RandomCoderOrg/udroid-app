package org.randomcoder.udroid.wayland;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.DragAndDropPermissions;
import android.view.DragEvent;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputContentInfo;
import android.view.inputmethod.InputMethodManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class WaylandDisplayView extends SurfaceView implements SurfaceHolder.Callback {
    public enum TouchMode {
        DIRECT,
        TRACKPAD,
        TOUCHSCREEN,
    }

    public interface Listener {
        void onWaylandSurfaceChanged(Surface surface, int width, int height);

        void onWaylandSurfaceDestroyed();

        void onWaylandPointerMotion(double dx, double dy);

        void onWaylandPointerMotionAbsolute(double x, double y);

        void onWaylandPointerAxis(
                double dx,
                double dy,
                int source,
                boolean discreteX,
                int stepsX,
                boolean discreteY,
                int stepsY);

        void onWaylandPointerButton(int button, boolean pressed);

        void onWaylandKey(int keycode, boolean pressed);

        void onWaylandPointerPosition(double x, double y, boolean visible);

        void onWaylandTouchDown(double x, double y, int pointerId);

        void onWaylandTouchMotion(double x, double y, int pointerId);

        void onWaylandTouchUp(int pointerId);

        void onWaylandTouchFrame();

        void onWaylandTouchCancel();

        void onWaylandGestureSwipeBegin(int fingers);

        void onWaylandGestureSwipeUpdate(double dx, double dy);

        void onWaylandGestureSwipeEnd(boolean cancelled);

        void onWaylandGesturePinchBegin(int fingers);

        void onWaylandGesturePinchUpdate(double dx, double dy, double scale, double rotation);

        void onWaylandGesturePinchEnd(boolean cancelled);

        void onWaylandGestureHoldBegin(int fingers);

        void onWaylandGestureHoldEnd(boolean cancelled);

        void onWaylandTextCommit(String text);

        void onWaylandTextPreedit(String text, int cursorBytes);

        void onWaylandTextDelete(int beforeBytes, int afterBytes);

        void onWaylandTextAction(int action);

        void onWaylandImeContent(
                String imagePath,
                String imageMime,
                String fallbackImagePath,
                String fallbackImageMime);

        boolean onWaylandDragStarted(ClipDescription description);

        void onWaylandDragEntered(double x, double y);

        void onWaylandDragLocation(double x, double y);

        void onWaylandDragDrop(double x, double y, ClipData clipData);

        void onWaylandDragExited();

        void onWaylandDragEnded(boolean successful);
    }

    private static final String[] IME_IMAGE_MIME_TYPES = {
        "image/png", "image/jpeg", "image/gif", "image/webp", "image/*"
    };
    private static final long MAX_IME_CONTENT_BYTES = 8L * 1024L * 1024L;

    private static final int BUTTON_LEFT = 272;
    private static final int BUTTON_RIGHT = 273;
    private static final int BUTTON_MIDDLE = 274;
    private static final int BUTTON_BACK = 278;
    private static final int BUTTON_FORWARD = 277;
    private static final double TRACKPAD_SPEED = 1.25;
    private static final double SCROLL_SCALE = 8.0;
    private static final double PINCH_THRESHOLD = 0.08;
    private static final long HOLD_GESTURE_DELAY_MS = 600L;

    private static final int GESTURE_NONE = 0;
    private static final int GESTURE_TWO_PENDING = 1;
    private static final int GESTURE_SCROLL = 2;
    private static final int GESTURE_PINCH = 3;
    private static final int GESTURE_SWIPE = 4;
    private static final int GESTURE_HOLD_PENDING = 5;
    private static final int GESTURE_HOLD = 6;

    private final float touchSlop;
    private final InputMethodManager inputMethodManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Listener listener;
    private TouchMode touchMode = TouchMode.DIRECT;

    private int viewportWidth;
    private int viewportHeight;
    private double pointerX;
    private double pointerY;
    private boolean pointerInitialized;

    private int activePointerId = -1;
    private float downX;
    private float downY;
    private float lastX;
    private float lastY;
    private float totalX;
    private float totalY;
    private boolean dragging;
    private boolean pressed;

    private int gestureMode = GESTURE_NONE;
    private int gesturePointerId1 = -1;
    private int gesturePointerId2 = -1;
    private int gesturePointerId3 = -1;
    private float gestureStartCentroidX;
    private float gestureStartCentroidY;
    private float gestureLastCentroidX;
    private float gestureLastCentroidY;
    private float gestureStartSpan;
    private float gestureLastSpan;
    private float gestureStartAngle;
    private float gestureLastAngle;
    private boolean gestureCancelled;
    private Runnable holdRunnable;

    private boolean textInputEnabled;
    private boolean panelVisible = true;
    private int contentHint;
    private int contentPurpose;
    private int availableActions;
    private int lastEditorImeOptions = Integer.MIN_VALUE;
    private String surroundingText = "";
    private int cursorChar;
    private int anchorChar;
    private String composingText = "";
    private int cursorRectX;
    private int cursorRectY;
    private int cursorRectWidth;
    private int cursorRectHeight;
    private int lastEditorInputType = Integer.MIN_VALUE;

    public WaylandDisplayView(Context context) {
        super(context);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        inputMethodManager =
                (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
        getHolder().setFormat(PixelFormat.RGBA_8888);
        getHolder().addCallback(this);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setKeepScreenOn(true);
        setOnDragListener((view, event) -> {
            Listener current = listener;
            if (current == null) return false;
            switch (event.getAction()) {
                case DragEvent.ACTION_DRAG_STARTED:
                    {
                        ClipDescription description = event.getClipDescription();
                        return description != null
                                && current.onWaylandDragStarted(description);
                    }
                case DragEvent.ACTION_DRAG_ENTERED:
                    {
                        current.onWaylandDragEntered(dragX(event), dragY(event));
                        return true;
                    }
                case DragEvent.ACTION_DRAG_LOCATION:
                    {
                        current.onWaylandDragLocation(dragX(event), dragY(event));
                        return true;
                    }
                case DragEvent.ACTION_DROP:
                    {
                        DragAndDropPermissions permissions = requestDropPermissions(event);
                        try {
                            ClipData clipData = event.getClipData();
                            if (clipData != null) {
                                current.onWaylandDragDrop(dragX(event), dragY(event), clipData);
                            }
                        } finally {
                            if (permissions != null) permissions.release();
                        }
                        return true;
                    }
                case DragEvent.ACTION_DRAG_EXITED:
                    current.onWaylandDragExited();
                    return true;
                case DragEvent.ACTION_DRAG_ENDED:
                    current.onWaylandDragEnded(event.getResult());
                    return true;
                default:
                    return true;
            }
        });
    }

    private DragAndDropPermissions requestDropPermissions(DragEvent event) {
        Context context = getContext();
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) {
                return ((Activity) context).requestDragAndDropPermissions(event);
            }
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }

    private double dragX(DragEvent event) {
        double width = viewportWidth > 0 ? viewportWidth : getWidth();
        return clamp(event.getX(), 0.0, Math.max(1.0, width));
    }

    private double dragY(DragEvent event) {
        double height = viewportHeight > 0 ? viewportHeight : getHeight();
        return clamp(event.getY(), 0.0, Math.max(1.0, height));
    }

    public boolean startGuestDrag(ClipData clipData) {
        if (clipData == null || listener == null || !isAttachedToWindow()) return false;
        boolean started = false;
        try {
            started =
                    startDragAndDrop(
                            clipData,
                            new DragShadowBuilder(this),
                            null,
                            DRAG_FLAG_GLOBAL | DRAG_FLAG_GLOBAL_URI_READ);
        } catch (RuntimeException error) {
            Log.w("WaylandDisplayView", "Could not start guest drag", error);
        }
        // The Wayland guest drag has already been cancelled natively. Clear
        // the host touch/pointer state so the synthetic button/touch does not
        // stay pressed if Android does not deliver a cancel to this view.
        if (touchMode == TouchMode.TOUCHSCREEN) {
            if (listener != null) listener.onWaylandTouchCancel();
        } else {
            resetGesture();
        }
        return started;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public TouchMode getTouchMode() {
        return touchMode;
    }

    public void setTouchMode(TouchMode mode) {
        if (touchMode == mode) return;
        resetGesture();
        touchMode = mode;
        ensurePointerInitialized();
        if (touchMode == TouchMode.TRACKPAD) {
            notifyPointerPosition(pointerX, pointerY, true);
        } else {
            notifyPointerPosition(pointerX, pointerY, false);
        }
    }

    public void publishCurrentSurface() {
        Surface surface = getHolder().getSurface();
        if (surface != null && surface.isValid() && getWidth() > 0 && getHeight() > 0) {
            updateViewport(getWidth(), getHeight());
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
        updateViewport(width, height);
        if (listener != null && holder.getSurface().isValid()) {
            listener.onWaylandSurfaceChanged(holder.getSurface(), width, height);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        cancelGesture();
        resetSinglePointer();
        if (listener != null) {
            listener.onWaylandSurfaceDestroyed();
        }
    }

    private void updateViewport(int width, int height) {
        viewportWidth = Math.max(1, width);
        viewportHeight = Math.max(1, height);
        if (!pointerInitialized) {
            pointerX = viewportWidth / 2.0;
            pointerY = viewportHeight / 2.0;
            pointerInitialized = true;
        } else {
            pointerX = clamp(pointerX, 0.0, viewportWidth);
            pointerY = clamp(pointerY, 0.0, viewportHeight);
        }
        if (touchMode == TouchMode.TRACKPAD) {
            notifyPointerPosition(pointerX, pointerY, true);
        }
    }

    private void ensurePointerInitialized() {
        if (pointerInitialized) return;
        int width = viewportWidth > 0 ? viewportWidth : getWidth();
        int height = viewportHeight > 0 ? viewportHeight : getHeight();
        if (width <= 0 || height <= 0) return;
        viewportWidth = width;
        viewportHeight = height;
        pointerX = width / 2.0;
        pointerY = height / 2.0;
        pointerInitialized = true;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private void notifyPointerPosition(double x, double y, boolean visible) {
        if (listener != null) {
            listener.onWaylandPointerPosition(x, y, visible);
        }
    }

    private void resetSinglePointer() {
        if (pressed) {
            if (listener != null) listener.onWaylandPointerButton(BUTTON_LEFT, false);
            pressed = false;
        }
        activePointerId = -1;
        dragging = false;
        totalX = 0f;
        totalY = 0f;
    }

    private void cancelHoldRunnable() {
        if (holdRunnable != null) {
            handler.removeCallbacks(holdRunnable);
            holdRunnable = null;
        }
    }

    private void cancelGesture() {
        cancelHoldRunnable();
        if (gestureMode == GESTURE_PINCH) {
            if (listener != null) listener.onWaylandGesturePinchEnd(true);
        } else if (gestureMode == GESTURE_SWIPE) {
            if (listener != null) listener.onWaylandGestureSwipeEnd(true);
        } else if (gestureMode == GESTURE_HOLD) {
            if (listener != null) listener.onWaylandGestureHoldEnd(true);
        }
        gestureMode = GESTURE_NONE;
        gesturePointerId1 = -1;
        gesturePointerId2 = -1;
        gesturePointerId3 = -1;
        gestureCancelled = false;
    }

    private void resetGesture() {
        cancelGesture();
        resetSinglePointer();
    }

    private static float distance(float x1, float y1, float x2, float y2) {
        float dx = x2 - x1;
        float dy = y2 - y1;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private void enterTwoFingerGesture(MotionEvent event) {
        if (event.getPointerCount() < 2) return;
        if (pressed) {
            if (listener != null) listener.onWaylandPointerButton(BUTTON_LEFT, false);
            pressed = false;
        }
        dragging = false;
        activePointerId = -1;
        gestureMode = GESTURE_TWO_PENDING;
        gesturePointerId1 = event.getPointerId(0);
        gesturePointerId2 = event.getPointerId(1);
        gesturePointerId3 = -1;
        float x0 = event.getX(0);
        float y0 = event.getY(0);
        float x1 = event.getX(1);
        float y1 = event.getY(1);
        gestureStartCentroidX = (x0 + x1) / 2f;
        gestureStartCentroidY = (y0 + y1) / 2f;
        gestureLastCentroidX = gestureStartCentroidX;
        gestureLastCentroidY = gestureStartCentroidY;
        gestureStartSpan = Math.max(1f, distance(x0, y0, x1, y1));
        gestureLastSpan = gestureStartSpan;
        gestureStartAngle = (float) Math.atan2(y1 - y0, x1 - x0);
        gestureLastAngle = gestureStartAngle;
        gestureCancelled = false;
    }

    private void enterThreeFingerGesture(MotionEvent event) {
        cancelGesture();
        if (event.getPointerCount() < 3) return;
        if (pressed) {
            if (listener != null) listener.onWaylandPointerButton(BUTTON_LEFT, false);
            pressed = false;
        }
        dragging = false;
        activePointerId = -1;
        gestureMode = GESTURE_HOLD_PENDING;
        gesturePointerId1 = event.getPointerId(0);
        gesturePointerId2 = event.getPointerId(1);
        gesturePointerId3 = event.getPointerId(2);
        float x0 = event.getX(0);
        float y0 = event.getY(0);
        float x1 = event.getX(1);
        float y1 = event.getY(1);
        float x2 = event.getX(2);
        float y2 = event.getY(2);
        gestureStartCentroidX = (x0 + x1 + x2) / 3f;
        gestureStartCentroidY = (y0 + y1 + y2) / 3f;
        gestureLastCentroidX = gestureStartCentroidX;
        gestureLastCentroidY = gestureStartCentroidY;
        gestureCancelled = false;
        holdRunnable =
                () -> {
                    holdRunnable = null;
                    if (gestureMode != GESTURE_HOLD_PENDING || listener == null) return;
                    gestureMode = GESTURE_HOLD;
                    listener.onWaylandGestureHoldBegin(3);
                };
        handler.postDelayed(holdRunnable, HOLD_GESTURE_DELAY_MS);
    }

    private void updateTwoFingerGesture(MotionEvent event) {
        int index1 = event.findPointerIndex(gesturePointerId1);
        int index2 = event.findPointerIndex(gesturePointerId2);
        if (index1 < 0 || index2 < 0) return;
        float x0 = event.getX(index1);
        float y0 = event.getY(index1);
        float x1 = event.getX(index2);
        float y1 = event.getY(index2);
        float centroidX = (x0 + x1) / 2f;
        float centroidY = (y0 + y1) / 2f;
        float span = Math.max(1f, distance(x0, y0, x1, y1));
        float angle = (float) Math.atan2(y1 - y0, x1 - x0);
        if (gestureMode == GESTURE_TWO_PENDING) {
            float totalDx = centroidX - gestureStartCentroidX;
            float totalDy = centroidY - gestureStartCentroidY;
            float centroidTravel = (float) Math.hypot(totalDx, totalDy);
            float spanDelta = Math.abs(span - gestureStartSpan);
            float scaleDelta = spanDelta / gestureStartSpan;
            if (centroidTravel <= touchSlop && spanDelta <= touchSlop) return;
            if (scaleDelta >= PINCH_THRESHOLD && spanDelta > touchSlop) {
                gestureMode = GESTURE_PINCH;
                if (listener != null && gesturePointerId3 == -1) {
                    listener.onWaylandGesturePinchBegin(2);
                }
            } else {
                gestureMode = GESTURE_SCROLL;
            }
        }
        if (gestureMode == GESTURE_PINCH) {
            double dx = centroidX - gestureLastCentroidX;
            double dy = centroidY - gestureLastCentroidY;
            double scale = span / gestureStartSpan;
            double rotation = Math.toDegrees(angle - gestureLastAngle);
            if (listener != null) {
                listener.onWaylandGesturePinchUpdate(dx, dy, scale, rotation);
            }
            gestureLastCentroidX = centroidX;
            gestureLastCentroidY = centroidY;
            gestureLastSpan = span;
            gestureLastAngle = angle;
        } else if (gestureMode == GESTURE_SCROLL) {
            double dx = centroidX - gestureLastCentroidX;
            double dy = centroidY - gestureLastCentroidY;
            if (dx != 0.0 || dy != 0.0) {
                if (listener != null) {
                    listener.onWaylandPointerAxis(
                            dx / SCROLL_SCALE,
                            -dy / SCROLL_SCALE,
                            WaylandServerProtocol.AXIS_SOURCE_FINGER,
                            false,
                            0,
                            false,
                            0);
                }
            }
            gestureLastCentroidX = centroidX;
            gestureLastCentroidY = centroidY;
            gestureLastSpan = span;
            gestureLastAngle = angle;
        }
    }

    private void updateThreeFingerGesture(MotionEvent event) {
        int index1 = event.findPointerIndex(gesturePointerId1);
        int index2 = event.findPointerIndex(gesturePointerId2);
        int index3 = event.findPointerIndex(gesturePointerId3);
        if (index1 < 0 || index2 < 0 || index3 < 0) return;
        float x0 = event.getX(index1);
        float y0 = event.getY(index1);
        float x1 = event.getX(index2);
        float y1 = event.getY(index2);
        float x2 = event.getX(index3);
        float y2 = event.getY(index3);
        float centroidX = (x0 + x1 + x2) / 3f;
        float centroidY = (y0 + y1 + y2) / 3f;
        float totalDx = centroidX - gestureStartCentroidX;
        float totalDy = centroidY - gestureStartCentroidY;
        if (gestureMode == GESTURE_HOLD_PENDING) {
            if (Math.hypot(totalDx, totalDy) <= touchSlop) return;
            cancelHoldRunnable();
            gestureMode = GESTURE_SWIPE;
            if (listener != null) listener.onWaylandGestureSwipeBegin(3);
        }
        if (gestureMode == GESTURE_HOLD) {
            return;
        }
        if (gestureMode == GESTURE_SWIPE) {
            double dx = centroidX - gestureLastCentroidX;
            double dy = centroidY - gestureLastCentroidY;
            if (dx != 0.0 || dy != 0.0) {
                if (listener != null) listener.onWaylandGestureSwipeUpdate(dx, dy);
            }
            gestureLastCentroidX = centroidX;
            gestureLastCentroidY = centroidY;
        }
    }

    private void endTwoFingerGestureIfNeeded(MotionEvent event) {
        if (gestureMode == GESTURE_SCROLL) {
            gestureMode = GESTURE_NONE;
        } else if (gestureMode == GESTURE_PINCH) {
            if (listener != null) listener.onWaylandGesturePinchEnd(false);
            gestureMode = GESTURE_NONE;
        }
        if (event.getPointerCount() <= 1) {
            gestureMode = GESTURE_NONE;
        }
        activePointerId = -1;
    }

    private void endThreeFingerGestureIfNeeded() {
        cancelHoldRunnable();
        if (gestureMode == GESTURE_HOLD) {
            if (listener != null) listener.onWaylandGestureHoldEnd(false);
        } else if (gestureMode == GESTURE_SWIPE) {
            if (listener != null) listener.onWaylandGestureSwipeEnd(false);
        }
        gestureMode = GESTURE_NONE;
        activePointerId = -1;
    }

    private boolean handleRawTouchEvent(MotionEvent event) {
        if (listener == null) return true;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                {
                    int index = event.getActionIndex();
                    listener.onWaylandTouchDown(
                            event.getX(index),
                            event.getY(index),
                            event.getPointerId(index));
                    listener.onWaylandTouchFrame();
                    return true;
                }
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) {
                    listener.onWaylandTouchMotion(
                            event.getX(i), event.getY(i), event.getPointerId(i));
                }
                listener.onWaylandTouchFrame();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                listener.onWaylandTouchUp(event.getPointerId(event.getActionIndex()));
                listener.onWaylandTouchFrame();
                return true;
            case MotionEvent.ACTION_CANCEL:
                listener.onWaylandTouchCancel();
                return true;
            default:
                return true;
        }
    }

    private static int mouseButtonToEvdev(int androidButton) {
        if (androidButton == MotionEvent.BUTTON_SECONDARY) return BUTTON_RIGHT;
        if (androidButton == MotionEvent.BUTTON_TERTIARY) return BUTTON_MIDDLE;
        if (androidButton == MotionEvent.BUTTON_BACK) return BUTTON_BACK;
        if (androidButton == MotionEvent.BUTTON_FORWARD) return BUTTON_FORWARD;
        return BUTTON_LEFT;
    }

    private boolean handleMouseTouchEvent(MotionEvent event) {
        if (listener == null) return true;
        int x = (int) event.getX();
        int y = (int) event.getY();
        pointerX = clamp(event.getX(), 0.0, viewportWidth > 0 ? viewportWidth : getWidth());
        pointerY = clamp(event.getY(), 0.0, viewportHeight > 0 ? viewportHeight : getHeight());
        ensurePointerInitialized();
        listener.onWaylandPointerMotionAbsolute(pointerX, pointerY);
        notifyPointerPosition(pointerX, pointerY, true);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_DOWN:
                {
                    int button = event.getActionButton();
                    if (button == 0) button = MotionEvent.BUTTON_PRIMARY;
                    listener.onWaylandPointerButton(mouseButtonToEvdev(button), true);
                    return true;
                }
            case MotionEvent.ACTION_BUTTON_RELEASE:
            case MotionEvent.ACTION_UP:
                {
                    int button = event.getActionButton();
                    if (button == 0) button = MotionEvent.BUTTON_PRIMARY;
                    listener.onWaylandPointerButton(mouseButtonToEvdev(button), false);
                    return true;
                }
            case MotionEvent.ACTION_MOVE:
                return true;
            default:
                return true;
        }
    }

    private boolean handleMouseGenericMotion(MotionEvent event) {
        if (listener == null) return false;
        ensurePointerInitialized();
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_HOVER_ENTER
                || action == MotionEvent.ACTION_HOVER_MOVE
                || action == MotionEvent.ACTION_MOVE) {
            pointerX = clamp(event.getX(), 0.0, viewportWidth);
            pointerY = clamp(event.getY(), 0.0, viewportHeight);
            listener.onWaylandPointerMotionAbsolute(pointerX, pointerY);
            notifyPointerPosition(pointerX, pointerY, true);
            return true;
        }
        if (action == MotionEvent.ACTION_SCROLL) {
            float hscroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
            float vscroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            if (hscroll == 0f && vscroll == 0f) return true;
            double horizontal = hscroll;
            double vertical = -vscroll;
            int stepsX = Math.round(hscroll);
            int stepsY = Math.round(-vscroll);
            listener.onWaylandPointerAxis(
                    horizontal,
                    vertical,
                    WaylandServerProtocol.AXIS_SOURCE_WHEEL,
                    stepsX != 0,
                    stepsX,
                    stepsY != 0,
                    stepsY);
            return true;
        }
        if (action == MotionEvent.ACTION_BUTTON_PRESS
                || action == MotionEvent.ACTION_BUTTON_RELEASE) {
            return handleMouseTouchEvent(event);
        }
        return false;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)
                || event.isFromSource(InputDevice.SOURCE_TOUCHPAD)
                || event.isFromSource(InputDevice.SOURCE_TRACKBALL)) {
            if (handleMouseGenericMotion(event)) return true;
        }
        return super.onGenericMotionEvent(event);
    }

    @Override
    public boolean onHoverEvent(MotionEvent event) {
        if (listener != null
                && (event.isFromSource(InputDevice.SOURCE_MOUSE)
                        || event.isFromSource(InputDevice.SOURCE_STYLUS))) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_HOVER_ENTER
                    || action == MotionEvent.ACTION_HOVER_MOVE) {
                ensurePointerInitialized();
                pointerX = clamp(event.getX(), 0.0, viewportWidth);
                pointerY = clamp(event.getY(), 0.0, viewportHeight);
                listener.onWaylandPointerMotionAbsolute(pointerX, pointerY);
                notifyPointerPosition(pointerX, pointerY, true);
                return true;
            }
            if (action == MotionEvent.ACTION_HOVER_EXIT) {
                notifyPointerPosition(pointerX, pointerY, false);
                return true;
            }
        }
        return super.onHoverEvent(event);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (listener == null) return super.onTouchEvent(event);
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)
                || event.isFromSource(InputDevice.SOURCE_TOUCHPAD)
                || event.isFromSource(InputDevice.SOURCE_TRACKBALL)) {
            return handleMouseTouchEvent(event);
        }
        if (touchMode == TouchMode.TOUCHSCREEN) {
            return handleRawTouchEvent(event);
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                resetGesture();
                activePointerId = event.getPointerId(0);
                float x = event.getX(0);
                float y = event.getY(0);
                downX = x;
                downY = y;
                lastX = x;
                lastY = y;
                totalX = 0f;
                totalY = 0f;
                if (touchMode == TouchMode.DIRECT) {
                    ensurePointerInitialized();
                    pointerX = clamp(x, 0.0, viewportWidth);
                    pointerY = clamp(y, 0.0, viewportHeight);
                    listener.onWaylandPointerMotionAbsolute(pointerX, pointerY);
                    notifyPointerPosition(pointerX, pointerY, false);
                } else {
                    ensurePointerInitialized();
                    notifyPointerPosition(pointerX, pointerY, true);
                }
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (event.getPointerCount() >= 3) {
                    enterThreeFingerGesture(event);
                } else if (event.getPointerCount() == 2 && gestureMode == GESTURE_NONE) {
                    enterTwoFingerGesture(event);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (gesturePointerId3 != -1
                        && (gestureMode == GESTURE_HOLD_PENDING
                                || gestureMode == GESTURE_HOLD
                                || gestureMode == GESTURE_SWIPE)) {
                    updateThreeFingerGesture(event);
                    return true;
                }
                if (gestureMode == GESTURE_TWO_PENDING
                        || gestureMode == GESTURE_SCROLL
                        || gestureMode == GESTURE_PINCH) {
                    updateTwoFingerGesture(event);
                    return true;
                }
                int index = event.findPointerIndex(activePointerId);
                if (index < 0) return true;
                float mx = event.getX(index);
                float my = event.getY(index);
                float dx = mx - lastX;
                float dy = my - lastY;
                lastX = mx;
                lastY = my;
                totalX += dx;
                totalY += dy;
                if (!dragging && totalX * totalX + totalY * totalY > touchSlop * touchSlop) {
                    dragging = true;
                }
                if (touchMode == TouchMode.DIRECT) {
                    pointerX = clamp(mx, 0.0, viewportWidth);
                    pointerY = clamp(my, 0.0, viewportHeight);
                    listener.onWaylandPointerMotionAbsolute(pointerX, pointerY);
                    if (dragging && !pressed) {
                        pressed = true;
                        listener.onWaylandPointerButton(BUTTON_LEFT, true);
                    }
                } else if (dx != 0f || dy != 0f) {
                    double scaledX = dx * TRACKPAD_SPEED;
                    double scaledY = dy * TRACKPAD_SPEED;
                    pointerX = clamp(pointerX + scaledX, 0.0, viewportWidth);
                    pointerY = clamp(pointerY + scaledY, 0.0, viewportHeight);
                    listener.onWaylandPointerMotion(scaledX, scaledY);
                    notifyPointerPosition(pointerX, pointerY, true);
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (gesturePointerId3 != -1
                        && (gestureMode == GESTURE_HOLD_PENDING
                                || gestureMode == GESTURE_HOLD
                                || gestureMode == GESTURE_SWIPE)) {
                    if (event.getPointerCount() <= 3) {
                        endThreeFingerGestureIfNeeded();
                    }
                } else if (gestureMode == GESTURE_TWO_PENDING
                        || gestureMode == GESTURE_SCROLL
                        || gestureMode == GESTURE_PINCH) {
                    endTwoFingerGestureIfNeeded(event);
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (gestureMode != GESTURE_NONE) {
                    if (gesturePointerId3 != -1) {
                        endThreeFingerGestureIfNeeded();
                    } else {
                        endTwoFingerGestureIfNeeded(event);
                    }
                    resetGesture();
                    return true;
                }
                int upIndex = event.findPointerIndex(activePointerId);
                if (upIndex < 0) {
                    resetGesture();
                    return true;
                }
                float ux = event.getX(upIndex);
                float uy = event.getY(upIndex);
                if (touchMode == TouchMode.DIRECT) {
                    pointerX = clamp(ux, 0.0, viewportWidth);
                    pointerY = clamp(uy, 0.0, viewportHeight);
                    listener.onWaylandPointerMotionAbsolute(pointerX, pointerY);
                    notifyPointerPosition(pointerX, pointerY, false);
                    if (pressed) {
                        listener.onWaylandPointerButton(BUTTON_LEFT, false);
                        pressed = false;
                    } else if (!dragging) {
                        listener.onWaylandPointerButton(BUTTON_LEFT, true);
                        listener.onWaylandPointerButton(BUTTON_LEFT, false);
                    }
                } else if (!dragging) {
                    listener.onWaylandPointerButton(BUTTON_LEFT, true);
                    listener.onWaylandPointerButton(BUTTON_LEFT, false);
                }
                resetGesture();
                return true;
            case MotionEvent.ACTION_CANCEL:
                resetGesture();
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

    static int evdevKeyCode(int keyCode, KeyEvent event) {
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
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 96;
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
            case KeyEvent.KEYCODE_F1: return 59;
            case KeyEvent.KEYCODE_F2: return 60;
            case KeyEvent.KEYCODE_F3: return 61;
            case KeyEvent.KEYCODE_F4: return 62;
            case KeyEvent.KEYCODE_F5: return 63;
            case KeyEvent.KEYCODE_F6: return 64;
            case KeyEvent.KEYCODE_F7: return 65;
            case KeyEvent.KEYCODE_F8: return 66;
            case KeyEvent.KEYCODE_F9: return 67;
            case KeyEvent.KEYCODE_F10: return 68;
            case KeyEvent.KEYCODE_NUM_LOCK: return 69;
            case KeyEvent.KEYCODE_SCROLL_LOCK: return 70;
            case KeyEvent.KEYCODE_F11: return 87;
            case KeyEvent.KEYCODE_F12: return 88;
            case KeyEvent.KEYCODE_SYSRQ: return 99;
            case KeyEvent.KEYCODE_BREAK: return 119;
            case KeyEvent.KEYCODE_META_LEFT: return 125;
            case KeyEvent.KEYCODE_META_RIGHT: return 126;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 97;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 100;
            case KeyEvent.KEYCODE_MOVE_HOME: return 102;
            case KeyEvent.KEYCODE_DPAD_UP: return 103;
            case KeyEvent.KEYCODE_PAGE_UP: return 104;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 105;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 106;
            case KeyEvent.KEYCODE_MOVE_END: return 107;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 108;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 109;
            case KeyEvent.KEYCODE_INSERT: return 110;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 111;
            case KeyEvent.KEYCODE_DPAD_CENTER: return 28;
            case KeyEvent.KEYCODE_NUMPAD_0: return 82;
            case KeyEvent.KEYCODE_NUMPAD_1: return 79;
            case KeyEvent.KEYCODE_NUMPAD_2: return 80;
            case KeyEvent.KEYCODE_NUMPAD_3: return 81;
            case KeyEvent.KEYCODE_NUMPAD_4: return 75;
            case KeyEvent.KEYCODE_NUMPAD_5: return 76;
            case KeyEvent.KEYCODE_NUMPAD_6: return 77;
            case KeyEvent.KEYCODE_NUMPAD_7: return 71;
            case KeyEvent.KEYCODE_NUMPAD_8: return 72;
            case KeyEvent.KEYCODE_NUMPAD_9: return 73;
            case KeyEvent.KEYCODE_NUMPAD_ADD: return 78;
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT: return 74;
            case KeyEvent.KEYCODE_NUMPAD_MULTIPLY: return 55;
            case KeyEvent.KEYCODE_NUMPAD_DIVIDE: return 98;
            case KeyEvent.KEYCODE_NUMPAD_DOT: return 83;
            default: return -1;
        }
    }

    @SuppressWarnings("deprecation")
    private boolean isSoftKeyboardVisible() {
        WindowInsets insets = getRootWindowInsets();
        if (insets == null) {
            return inputMethodManager.isAcceptingText();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return insets.isVisible(WindowInsets.Type.ime());
        }
        return insets.getSystemWindowInsetBottom() > 0;
    }

    public void toggleSoftKeyboard() {
        requestFocus();
        if (isSoftKeyboardVisible()) {
            inputMethodManager.hideSoftInputFromWindow(getWindowToken(), 0);
            return;
        }
        inputMethodManager.restartInput(this);
        post(
                () -> {
                    if (getWindowToken() != null) {
                        inputMethodManager.showSoftInput(
                                this, InputMethodManager.SHOW_IMPLICIT);
                    }
                });
    }

    public void onTextInputPanel(boolean show) {
        panelVisible = show;
        if (!show) {
            postedHideKeyboard();
        } else if (textInputEnabled) {
            postedShowKeyboard();
        }
    }

    private void postedShowKeyboard() {
        post(
                () -> {
                    if (!textInputEnabled || getWindowToken() == null) return;
                    requestFocus();
                    inputMethodManager.showSoftInput(
                            this, InputMethodManager.SHOW_IMPLICIT);
                });
    }

    public void onTextInputState(
            boolean enabled,
            int hint,
            int purpose,
            int actions,
            String surrounding,
            int cursorByte,
            int anchorByte,
            int x,
            int y,
            int width,
            int height) {
        boolean becameEnabled = enabled && !textInputEnabled;
        contentHint = hint;
        contentPurpose = purpose;
        availableActions = actions;
        cursorRectX = x;
        cursorRectY = y;
        cursorRectWidth = width;
        cursorRectHeight = height;
        surroundingText = surrounding != null ? surrounding : "";
        cursorChar = byteOffsetToCharOffset(surroundingText, cursorByte);
        anchorChar = byteOffsetToCharOffset(surroundingText, anchorByte);
        composingText = "";
        textInputEnabled = enabled;
        if (enabled) {
            requestFocus();
            int mappedType = mapInputType(hint, purpose);
            int mappedImeOptions = mapImeOptions(actions);
            boolean typeChanged = mappedType != lastEditorInputType;
            boolean optionsChanged = mappedImeOptions != lastEditorImeOptions;
            lastEditorInputType = mappedType;
            lastEditorImeOptions = mappedImeOptions;
            if (panelVisible) {
                post(
                        () -> {
                            if (!textInputEnabled || getWindowToken() == null) return;
                            if (becameEnabled || typeChanged || optionsChanged) {
                                inputMethodManager.restartInput(this);
                            }
                            inputMethodManager.showSoftInput(
                                    this, InputMethodManager.SHOW_IMPLICIT);
                        });
            }
        } else {
            composingText = "";
            postedHideKeyboard();
        }
    }

    public void onSurfaceDetached() {
        resetGesture();
    }

    private void postedHideKeyboard() {
        post(
                () -> {
                    if (getWindowToken() != null) {
                        inputMethodManager.hideSoftInputFromWindow(getWindowToken(), 0);
                    }
                });
    }

    public void hideSoftKeyboard() {
        inputMethodManager.hideSoftInputFromWindow(getWindowToken(), 0);
    }

    private static int mapInputType(int hint, int purpose) {
        int type = InputType.TYPE_CLASS_TEXT;
        if ((hint & 0x40) != 0) {
            type |= InputType.TYPE_TEXT_VARIATION_PASSWORD;
        } else if (purpose == 6) {
            type |= InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS;
        } else if (purpose == 5) {
            type |= InputType.TYPE_TEXT_VARIATION_URI;
        } else if (purpose == 13) {
            type |= InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
            type |= InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        } else if ((hint & 0x200) != 0) {
            type |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        }
        if ((hint & 0x4) != 0) {
            type |= InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
        } else if ((hint & 0x10) != 0) {
            type |= InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS;
        } else if ((hint & 0x20) != 0) {
            type |= InputType.TYPE_TEXT_FLAG_CAP_WORDS;
        }
        if (purpose == 2 || purpose == 3) {
            type =
                    InputType.TYPE_CLASS_NUMBER
                            | ((purpose == 3)
                                    ? (InputType.TYPE_NUMBER_FLAG_DECIMAL
                                            | InputType.TYPE_NUMBER_FLAG_SIGNED)
                                    : 0);
        } else if (purpose == 4) {
            type = InputType.TYPE_CLASS_PHONE;
        } else if (purpose == 8 || purpose == 9) {
            type =
                    InputType.TYPE_CLASS_NUMBER
                            | InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        }
        return type;
    }

    void acceptImeImageContent(InputContentInfo info, int flags, String mime) {
        final Context appContext = getContext().getApplicationContext();
        final boolean grantPermission =
                (flags & InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0;
        final File directory = new File(appContext.getCacheDir(), "wayland-clipboard");
        final File destination = new File(directory, "ime." + imeExtension(mime));
        new Thread(
                        () -> {
                            boolean permissionRequested = false;
                            try {
                                if (grantPermission) {
                                    info.requestPermission();
                                    permissionRequested = true;
                                }
                                Uri uri = info.getContentUri();
                                if (uri == null) return;
                                if (!directory.exists() && !directory.mkdirs()) return;
                                InputStream input =
                                        appContext.getContentResolver().openInputStream(uri);
                                if (input == null) return;
                                long total = 0;
                                try (InputStream stream = input;
                                        FileOutputStream output =
                                                new FileOutputStream(destination)) {
                                    byte[] buffer = new byte[8192];
                                    int read;
                                    while ((read = stream.read(buffer)) >= 0) {
                                        total += read;
                                        if (total > MAX_IME_CONTENT_BYTES) {
                                            throw new IllegalStateException(
                                                    "IME content exceeds size cap");
                                        }
                                        output.write(buffer, 0, read);
                                    }
                                }
                                if (total <= 0) {
                                    destination.delete();
                                    return;
                                }
                                File png = new File(directory, "ime.png");
                                png.delete();
                                if (!"image/png".equalsIgnoreCase(mime)) {
                                    Bitmap bitmap =
                                            BitmapFactory.decodeFile(
                                                    destination.getAbsolutePath());
                                    if (bitmap != null) {
                                        boolean saved = false;
                                        try (FileOutputStream out =
                                                new FileOutputStream(png)) {
                                            saved =
                                                    bitmap.compress(
                                                            Bitmap.CompressFormat.PNG,
                                                            100,
                                                            out);
                                        } catch (Exception ignored) {
                                            // Keep the original file as fallback.
                                        } finally {
                                            bitmap.recycle();
                                        }
                                        if (!saved) png.delete();
                                    }
                                }
                                final boolean hasPngFallback = png.isFile();
                                post(
                                        () -> {
                                            if (listener != null) {
                                                listener.onWaylandImeContent(
                                                        destination.getAbsolutePath(),
                                                        mime,
                                                        hasPngFallback
                                                                ? png.getAbsolutePath()
                                                                : null,
                                                        hasPngFallback ? "image/png" : null);
                                            }
                                        });
                            } catch (Exception error) {
                                destination.delete();
                                new File(directory, "ime.png").delete();
                                Log.w("uDroid-Wayland", "IME content read failed", error);
                            } finally {
                                if (permissionRequested) {
                                    try {
                                        info.releasePermission();
                                    } catch (Exception ignored) {
                                        // Best effort release of the temporary URI grant.
                                    }
                                }
                            }
                        },
                        "wayland-ime-content")
                .start();
    }

    private static String imeExtension(String mime) {
        String normalized = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        if (normalized.equals("image/gif")) return "gif";
        if (normalized.equals("image/jpeg") || normalized.equals("image/jpg")) return "jpg";
        if (normalized.equals("image/webp")) return "webp";
        return "png";
    }

    private static int mapImeOptions(int actions) {
        return ((actions & (1 << 1)) != 0 ? EditorInfo.IME_ACTION_DONE : EditorInfo.IME_ACTION_NONE)
                | EditorInfo.IME_FLAG_NO_FULLSCREEN;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType =
                textInputEnabled
                        ? mapInputType(contentHint, contentPurpose)
                        : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        outAttrs.imeOptions =
                textInputEnabled
                        ? mapImeOptions(availableActions)
                        : (EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        outAttrs.contentMimeTypes = IME_IMAGE_MIME_TYPES;
        outAttrs.initialSelStart = Math.min(cursorChar, surroundingText.length());
        outAttrs.initialSelEnd = Math.min(anchorChar, surroundingText.length());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            outAttrs.setInitialSurroundingText(surroundingText);
        }
        return new WaylandInputConnection(this);
    }

    private static int byteOffsetToCharOffset(String text, int byteOffset) {
        if (byteOffset <= 0 || text.isEmpty()) return 0;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int limit = Math.min(byteOffset, bytes.length);
        int charIndex = 0;
        int byteIndex = 0;
        while (charIndex < text.length() && byteIndex < limit) {
            int codePoint = text.codePointAt(charIndex);
            int utf8Length = utf8Length(codePoint);
            if (byteIndex + utf8Length > limit) break;
            byteIndex += utf8Length;
            charIndex += Character.charCount(codePoint);
        }
        return charIndex;
    }

    private static int charOffsetToByteOffset(String text, int charOffset) {
        int limit = Math.max(0, Math.min(charOffset, text.length()));
        return text.substring(0, limit).getBytes(StandardCharsets.UTF_8).length;
    }

    private static int utf8Length(int codePoint) {
        if (codePoint < 0x80) return 1;
        if (codePoint < 0x800) return 2;
        if (codePoint < 0x10000) return 3;
        return 4;
    }

    private int composingCursorOffset(String text, int newCursorPosition) {
        int length = text.length();
        if (newCursorPosition > 0) {
            return Math.max(0, Math.min(length, length + newCursorPosition - 1));
        }
        return Math.max(0, Math.min(length, newCursorPosition));
    }

    private void onComposingText(String text, int newCursorPosition) {
        composingText = text;
        int cursorOffset = composingCursorOffset(text, newCursorPosition);
        int cursorBytes = charOffsetToByteOffset(text, cursorOffset);
        if (listener != null) listener.onWaylandTextPreedit(text, cursorBytes);
    }

    private boolean rawKey(int key, boolean shift) {
        if (listener == null) return false;
        if (shift) listener.onWaylandKey(42, true);
        listener.onWaylandKey(key, true);
        listener.onWaylandKey(key, false);
        if (shift) listener.onWaylandKey(42, false);
        return true;
    }

    private boolean sendRawCharacter(int codePoint) {
        if (codePoint == '\n' || codePoint == '\r') return rawKey(28, false);
        if (codePoint == '\t') return rawKey(15, false);
        if (codePoint == '\b') return rawKey(14, false);
        if (codePoint == ' ') return rawKey(57, false);
        if (codePoint >= 'a' && codePoint <= 'z') {
            int[] letters = {
                30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
                49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44
            };
            return rawKey(letters[codePoint - 'a'], false);
        }
        if (codePoint >= 'A' && codePoint <= 'Z') {
            int[] letters = {
                30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
                49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44
            };
            return rawKey(letters[codePoint - 'A'], true);
        }
        if (codePoint >= '1' && codePoint <= '9')
            return rawKey(1 + (codePoint - '0'), false);
        if (codePoint == '0') return rawKey(11, false);
        switch (codePoint) {
            case '!': return rawKey(2, true);
            case '@': return rawKey(3, true);
            case '#': return rawKey(4, true);
            case '$': return rawKey(5, true);
            case '%': return rawKey(6, true);
            case '^': return rawKey(7, true);
            case '&': return rawKey(8, true);
            case '*': return rawKey(9, true);
            case '(': return rawKey(10, true);
            case ')': return rawKey(11, true);
            case '-': return rawKey(12, false);
            case '_': return rawKey(12, true);
            case '=': return rawKey(13, false);
            case '+': return rawKey(13, true);
            case '[': return rawKey(26, false);
            case '{': return rawKey(26, true);
            case ']': return rawKey(27, false);
            case '}': return rawKey(27, true);
            case '\\': return rawKey(43, false);
            case '|': return rawKey(43, true);
            case ';': return rawKey(39, false);
            case ':': return rawKey(39, true);
            case '\'': return rawKey(40, false);
            case '"': return rawKey(40, true);
            case '`': return rawKey(41, false);
            case '~': return rawKey(41, true);
            case ',': return rawKey(51, false);
            case '<': return rawKey(51, true);
            case '.': return rawKey(52, false);
            case '>': return rawKey(52, true);
            case '/': return rawKey(53, false);
            case '?': return rawKey(53, true);
            default: return false;
        }
    }

    private void synthesizeRawText(String text) {
        for (int i = 0; i < text.length(); ) {
            int codepoint = text.codePointAt(i);
            i += Character.charCount(codepoint);
            sendRawCharacter(codepoint);
        }
    }

    private static final class WaylandInputConnection extends BaseInputConnection {
        private final WaylandDisplayView view;

        WaylandInputConnection(WaylandDisplayView view) {
            super(view, true);
            this.view = view;
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            String committed = text == null ? "" : text.toString();
            if (view.textInputEnabled) {
                view.applyCommitText(committed, newCursorPosition);
            } else {
                view.synthesizeRawText(committed);
            }
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            if (!view.textInputEnabled) return true;
            String composed = text == null ? "" : text.toString();
            view.onComposingText(composed, newCursorPosition);
            return true;
        }

        @Override
        public boolean finishComposingText() {
            if (!view.textInputEnabled) return true;
            if (!view.composingText.isEmpty()) {
                String committed = view.composingText;
                view.applyCommitText(committed, 1);
            } else {
                if (view.listener != null) view.listener.onWaylandTextPreedit("", 0);
            }
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            view.deleteSurrounding(beforeLength, afterLength, false);
            return true;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            view.deleteSurrounding(beforeLength, afterLength, true);
            return true;
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            if (event == null) return false;
            int evdev = evdevKeyCode(event.getKeyCode(), event);
            if (evdev < 0 || view.listener == null) return super.sendKeyEvent(event);
            boolean pressed = event.getAction() == KeyEvent.ACTION_DOWN;
            view.listener.onWaylandKey(evdev, pressed);
            return true;
        }

        @Override
        public boolean performEditorAction(int actionCode) {
            if (!view.textInputEnabled) {
                view.rawKey(28, false);
                return true;
            }
            if (view.listener != null) view.listener.onWaylandTextAction(1);
            return true;
        }

        @Override
        public boolean commitContent(InputContentInfo inputContentInfo, int flags, Bundle opts) {
            if (inputContentInfo == null) return false;
            ClipDescription description = inputContentInfo.getDescription();
            if (description == null) return false;
            String mime = null;
            for (int i = 0; i < description.getMimeTypeCount(); i++) {
                String candidate = description.getMimeType(i);
                if (candidate != null
                        && candidate.toLowerCase(Locale.ROOT).startsWith("image/")) {
                    mime = candidate;
                    break;
                }
            }
            if (mime == null) return false;
            if (mime.equals("image/*")) mime = "image/png";
            view.acceptImeImageContent(inputContentInfo, flags, mime);
            return true;
        }

        @Override
        public CharSequence getTextBeforeCursor(int length, int flags) {
            String text = view.textBeforeCursor();
            if (length <= 0 || text.length() <= length) return text;
            return text.substring(text.length() - length);
        }

        @Override
        public CharSequence getTextAfterCursor(int length, int flags) {
            String text = view.textAfterCursor();
            if (length <= 0 || text.length() <= length) return text;
            return text.substring(0, length);
        }

        @Override
        public CharSequence getSelectedText(int flags) {
            if (view.cursorChar == view.anchorChar) return null;
            int start = Math.min(view.cursorChar, view.anchorChar);
            int end = Math.max(view.cursorChar, view.anchorChar);
            start = Math.max(0, Math.min(start, view.surroundingText.length()));
            end = Math.max(start, Math.min(end, view.surroundingText.length()));
            return view.surroundingText.substring(start, end);
        }

        @Override
        public boolean setSelection(int start, int end) {
            view.cursorChar = Math.max(0, Math.min(start, view.surroundingText.length()));
            view.anchorChar = Math.max(0, Math.min(end, view.surroundingText.length()));
            return true;
        }

        @Override
        public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
            ExtractedText extracted = new ExtractedText();
            extracted.text = view.surroundingText;
            extracted.startOffset = 0;
            extracted.selectionStart = view.cursorChar;
            extracted.selectionEnd = view.anchorChar;
            extracted.partialStartOffset = -1;
            extracted.partialEndOffset = -1;
            if (request != null) {
                extracted.flags = request.flags;
            }
            return extracted;
        }
    }

    private String textBeforeCursor() {
        int cursor = Math.max(0, Math.min(cursorChar, surroundingText.length()));
        return surroundingText.substring(0, cursor) + composingText;
    }

    private String textAfterCursor() {
        int cursor = Math.max(0, Math.min(cursorChar, surroundingText.length()));
        return surroundingText.substring(cursor);
    }

    private void applyCommitText(String text, int newCursorPosition) {
        int start = Math.max(0, Math.min(cursorChar, surroundingText.length()));
        int end = Math.max(0, Math.min(anchorChar, surroundingText.length()));
        if (start > end) {
            int swap = start;
            start = end;
            end = swap;
        }
        surroundingText =
                surroundingText.substring(0, start) + text + surroundingText.substring(end);
        int cursor;
        if (newCursorPosition > 0) {
            cursor = start + text.length() + newCursorPosition - 1;
        } else {
            cursor = start + newCursorPosition;
        }
        cursorChar = Math.max(start, Math.min(start + text.length(), cursor));
        anchorChar = cursorChar;
        composingText = "";
        if (listener != null) listener.onWaylandTextCommit(text);
    }

    private void deleteSurrounding(int before, int after, boolean codePoints) {
        if (!textInputEnabled) {
            for (int i = 0; i < before; i++) rawKey(14, false);
            for (int i = 0; i < after; i++) rawKey(111, false);
            return;
        }
        int cursor = Math.max(0, Math.min(cursorChar, surroundingText.length()));
        int start;
        int end;
        if (codePoints) {
            start = offsetByCodePoints(surroundingText, cursor, -Math.max(0, before));
            end = offsetByCodePoints(surroundingText, cursor, Math.max(0, after));
        } else {
            start = Math.max(0, cursor - Math.max(0, before));
            end = Math.min(surroundingText.length(), cursor + Math.max(0, after));
        }
        if (start == end) {
            if (listener != null) {
                listener.onWaylandTextDelete(
                        Math.max(0, before), Math.max(0, after));
            }
            return;
        }
        int beforeBytes =
                charOffsetToByteOffset(surroundingText, cursor)
                        - charOffsetToByteOffset(surroundingText, start);
        int afterBytes =
                charOffsetToByteOffset(surroundingText, end)
                        - charOffsetToByteOffset(surroundingText, cursor);
        surroundingText =
                surroundingText.substring(0, start) + surroundingText.substring(end);
        cursorChar = start;
        anchorChar = start;
        composingText = "";
        if (listener != null) listener.onWaylandTextDelete(beforeBytes, afterBytes);
    }

    private static int offsetByCodePoints(String text, int offset, int codePointDelta) {
        int clamped = Math.max(0, Math.min(offset, text.length()));
        if (codePointDelta == 0) return clamped;
        int count = 0;
        if (codePointDelta < 0) {
            while (count > codePointDelta && clamped > 0) {
                clamped = text.offsetByCodePoints(clamped, -1);
                count--;
            }
        } else {
            while (count < codePointDelta && clamped < text.length()) {
                clamped = text.offsetByCodePoints(clamped, 1);
                count++;
            }
        }
        return clamped;
    }
}
