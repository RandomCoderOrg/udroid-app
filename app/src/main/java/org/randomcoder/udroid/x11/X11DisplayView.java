package org.randomcoder.udroid.x11;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.opengl.GLES20;
import android.os.ParcelFileDescriptor;
import android.text.Editable;
import android.text.InputType;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import androidx.annotation.NonNull;

import com.termux.x11.input.InputEventSender;
import com.termux.x11.input.InputStub;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import org.randomcoder.udroid.x11.MouseButtonState.Source;

/**
 * Minimal uDroid-owned Android surface for the Termux:X11 renderer.
 *
 * This intentionally has no dependency on Termux:X11's Activity, preferences,
 * broadcasts, or navigation. The X server is owned by the supervisor and can
 * continue running while this view is detached.
 */
public final class X11DisplayView extends SurfaceView
        implements InputStub, X11InputSink.TouchFrameTransport {
    private static final int HAL_PIXEL_FORMAT_BGRA_8888 = 5;
    private final InputEventSender inputSender;
    private final X11InputSink inputSink;
    private final TrackpadGestureController trackpadGestures;
    private final NativeTouchController nativeTouches;
    private final float[] mappedPoint = new float[2];
    private final InputMethodManager inputMethodManager;
    private final BaseInputConnection inputConnection;
    private boolean rendererAttached;
    private boolean surfaceAvailable;
    private long nativeContext;
    private Consumer<Surface> surfaceConsumer;
    private boolean imeHasCommittedText;
    private CharSequence composingText;
    private final MouseButtonState mouseButtons = new MouseButtonState();
    private final Set<Integer> overlayKeysDown = new HashSet<>();
    private Runnable onInputReset;
    private Runnable onCompanionInput;
    private int viewportLeft;
    private int viewportTop;
    private int viewportWidth;
    private int viewportHeight;
    private int guestWidth;
    private int guestHeight;
    private int shownX;
    private int shownY;
    private int shownWidth;
    private int shownHeight;
    private float shownSourceLeft;
    private float shownSourceTop;
    private float shownSourceWidth;
    private float shownSourceHeight;
    private X11Settings settings = new X11Settings();

    public X11DisplayView(Context context) {
        super(context);
        inputSink = new StatefulX11InputSink(this);
        inputSender = new InputEventSender(null, inputSink);
        ViewConfiguration viewConfiguration = ViewConfiguration.get(context);
        trackpadGestures =
                new TrackpadGestureController(
                        inputSink,
                        viewConfiguration.getScaledTouchSlop(),
                        viewConfiguration.getScaledDoubleTapSlop(),
                        ViewConfiguration.getDoubleTapTimeout(),
                        ViewConfiguration.getLongPressTimeout()
                );
        nativeTouches = new NativeTouchController(inputSink);
        inputMethodManager =
                (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
        inputConnection = new BaseInputConnection(this, false) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                return replaceImeText(text, false);
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                return replaceImeText(text, true);
            }

            @Override
            public boolean finishComposingText() {
                composingText = null;
                return true;
            }

            @Override
            public Editable getEditable() {
                return null;
            }

            @Override
            public CharSequence getTextBeforeCursor(int length, int flags) {
                return " ";
            }

            @Override
            public CharSequence getTextAfterCursor(int length, int flags) {
                return " ";
            }

            @Override
            public boolean setComposingRegion(int start, int end) {
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                sendDeleteKeys(beforeLength);
                sendForwardDeleteKeys(afterLength);
                composingText = null;
                return true;
            }

            @Override
            public boolean deleteSurroundingTextInCodePoints(
                    int beforeLength,
                    int afterLength
            ) {
                sendDeleteKeys(beforeLength);
                sendForwardDeleteKeys(afterLength);
                composingText = null;
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                return dispatchKeyEvent(event);
            }

            @Override
            public boolean performEditorAction(int actionCode) {
                sendAndroidKey(KeyEvent.KEYCODE_ENTER);
                return true;
            }
        };
        setBackground(new ColorDrawable(Color.TRANSPARENT) {
            @Override
            public boolean isStateful() {
                return true;
            }

            @Override
            public boolean hasFocusStateSpecified() {
                return true;
            }
        });
        setFocusable(true);
        setFocusableInTouchMode(true);
        getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(@NonNull SurfaceHolder holder) {
                holder.setFormat(HAL_PIXEL_FORMAT_BGRA_8888);
                surfaceAvailable = true;
            }

            @Override
            public void surfaceChanged(
                    @NonNull SurfaceHolder holder,
                    int format,
                    int width,
                    int height
            ) {
                surfaceAvailable = true;
                publishGeometry(width, height);
                notifySurfaceChanged(holder.getSurface());
            }

            @Override
            public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
                releaseAllInput();
                surfaceAvailable = false;
                notifySurfaceChanged(null);
            }
        });
        org.randomcoder.udroid.runtime.NativeLibraryLoader.INSTANCE.load(this.getContext(), "Xlorie");
        nativeContext = nativeInit();
    }

    public void setSurfaceConsumer(Consumer<Surface> consumer) {
        boolean firstConsumer = surfaceConsumer == null;
        surfaceConsumer = consumer;
        if (firstConsumer && rendererAttached && surfaceConsumer != null) {
            Surface surface = surfaceAvailable && getHolder().getSurface().isValid()
                    ? getHolder().getSurface() : null;
            surfaceConsumer.accept(surface);
        }
    }

    private void notifySurfaceChanged(Surface surface) {
        if (rendererAttached && surfaceConsumer != null) {
            surfaceConsumer.accept(surface);
        }
    }

    public void attachRenderer(ParcelFileDescriptor descriptor) {
        if (descriptor == null) return;
        if (rendererAttached) {
            try {
                descriptor.close();
            } catch (IOException ignored) {
            }
            return;
        }
        if (nativeContext == 0) nativeContext = nativeInit();
        connect(nativeContext, descriptor.detachFd());
        rendererAttached = true;
        if (surfaceAvailable && getHolder().getSurface().isValid()) {
            notifySurfaceChanged(getHolder().getSurface());
            publishGeometry(getWidth(), getHeight());
        }
        requestFocus();
    }

    public void detachRenderer() {
        if (!rendererAttached) return;
        releaseAllInput();
        notifySurfaceChanged(null);
        connect(nativeContext, -1);
        rendererAttached = false;
    }

    public void resetInput() {
        releaseAllInput();
    }

    public boolean isRendererAttached() {
        return rendererAttached && connected(nativeContext);
    }

    public void applySettings(X11Settings updatedSettings) {
        if (updatedSettings == null) return;
        boolean inputModeChanged = updatedSettings.getTouchMode() != settings.getTouchMode();
        boolean geometryChanged =
                updatedSettings.getResolutionMode() != settings.getResolutionMode() ||
                        updatedSettings.getDisplayScalePercent() !=
                                settings.getDisplayScalePercent() ||
                        updatedSettings.getExactWidth() != settings.getExactWidth() ||
                        updatedSettings.getExactHeight() != settings.getExactHeight() ||
                        updatedSettings.getStretchDisplay() != settings.getStretchDisplay();
        boolean filterChanged =
                updatedSettings.getDisplayFilter() != settings.getDisplayFilter();
        if (inputModeChanged) {
            releaseAllInput();
        }
        settings = updatedSettings;
        inputSender.preferScancodes = settings.getPreferScancodes();
        trackpadGestures.setSpeed(settings.getTrackpadSpeedPercent() / 100f);
        setKeepScreenOn(settings.getKeepScreenOn());
        if (rendererAttached && geometryChanged) {
            publishGeometry(getWidth(), getHeight());
        } else if (rendererAttached && filterChanged) {
            setFiltering(
                    nativeContext,
                    settings.getDisplayFilter() == X11DisplayFilter.NEAREST
                            ? GLES20.GL_NEAREST
                            : GLES20.GL_LINEAR
            );
        }
    }

    private void publishGeometry(int width, int height) {
        if (!rendererAttached || width <= 0 || height <= 0) return;
        X11Viewport viewport = X11GeometryCalculator.calculate(width, height, settings);
        viewportLeft = viewport.getLeft();
        viewportTop = viewport.getTop();
        viewportWidth = viewport.getWidth();
        viewportHeight = viewport.getHeight();
        guestWidth = viewport.getGuestWidth();
        guestHeight = viewport.getGuestHeight();
        shownX = viewportLeft;
        shownY = viewportTop;
        shownWidth = viewportWidth;
        shownHeight = viewportHeight;
        shownSourceLeft = 0f;
        shownSourceTop = 0f;
        shownSourceWidth = guestWidth;
        shownSourceHeight = guestHeight;
        int refreshRate = getDisplay() == null ? 60 : Math.round(getDisplay().getRefreshRate());
        setViewport(
                nativeContext,
                viewportLeft,
                viewportTop,
                viewportWidth,
                viewportHeight,
                guestWidth,
                guestHeight,
                0
        );
        setFiltering(
                nativeContext,
                settings.getDisplayFilter() == X11DisplayFilter.NEAREST
                        ? GLES20.GL_NEAREST
                        : GLES20.GL_LINEAR
        );
        sendWindowChange(nativeContext, guestWidth, guestHeight, refreshRate, "builtin");
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            return super.dispatchKeyEvent(event);
        }
        if (rendererAttached) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && onCompanionInput != null) {
                onCompanionInput.run();
            }
            boolean usePhysicalKeyEvents =
                    overlayKeysDown.contains(KeyEvent.KEYCODE_CTRL_LEFT) ||
                    overlayKeysDown.contains(KeyEvent.KEYCODE_CTRL_RIGHT) ||
                    overlayKeysDown.contains(KeyEvent.KEYCODE_ALT_LEFT) ||
                    overlayKeysDown.contains(KeyEvent.KEYCODE_ALT_RIGHT) ||
                    overlayKeysDown.contains(KeyEvent.KEYCODE_SHIFT_LEFT) ||
                    overlayKeysDown.contains(KeyEvent.KEYCODE_SHIFT_RIGHT) ||
                    overlayKeysDown.contains(KeyEvent.KEYCODE_META_LEFT) ||
                    overlayKeysDown.contains(KeyEvent.KEYCODE_META_RIGHT);
            boolean preferScancodes = inputSender.preferScancodes;
            if (usePhysicalKeyEvents) inputSender.preferScancodes = true;
            try {
                if (event.getKeyCode() == KeyEvent.KEYCODE_ESCAPE &&
                        event.getAction() == KeyEvent.ACTION_UP &&
                        event.hasNoModifiers()) {
                    return sendKeyEvent(event.getScanCode(), event.getKeyCode(), false);
                }
                return inputSender.sendKeyEvent(event);
            } finally {
                inputSender.preferScancodes = preferScancodes;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!rendererAttached) return false;
        requestFocus();
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) ||
                event.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
            return handleMouseEvent(event);
        }

        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && onCompanionInput != null) {
            onCompanionInput.run();
        }
        if (settings.getTouchMode() == X11TouchMode.TRACKPAD) {
            return handleTrackpadTouch(event);
        }
        if (settings.getTouchMode() == X11TouchMode.NATIVE) {
            return handleNativeTouch(event);
        }

        mapToGuest(
                event.getX(event.getActionIndex()),
                event.getY(event.getActionIndex()),
                mappedPoint
        );
        float pointX = mappedPoint[0];
        float pointY = mappedPoint[1];
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                inputSink.sendMouseEvent(
                        pointX,
                        pointY,
                        BUTTON_UNDEFINED,
                        false,
                        false
                );
                if (!mouseButtons.hasExternalButton()) {
                    setDirectTouchLeft(true);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                mapToGuest(event.getX(0), event.getY(0), mappedPoint);
                inputSink.sendMouseEvent(
                        mappedPoint[0],
                        mappedPoint[1],
                        BUTTON_UNDEFINED,
                        false,
                        false
                );
                return true;
            case MotionEvent.ACTION_UP:
                inputSink.sendMouseEvent(
                        pointX,
                        pointY,
                        BUTTON_UNDEFINED,
                        false,
                        false
                );
                releaseTouchButton();
                performClick();
                return true;
            case MotionEvent.ACTION_CANCEL:
                releaseAllInput();
                return true;
            default:
                return true;
        }
    }

    private boolean handleTrackpadTouch(MotionEvent event) {
        return trackpadGestures.onTouchEvent(event);
    }

    private boolean handleNativeTouch(MotionEvent event) {
        int action = event.getActionMasked();
        int actionIndex = event.getActionIndex();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                nativeTouches.cancel();
                mapToGuest(event.getX(actionIndex), event.getY(actionIndex), mappedPoint);
                nativeTouches.handleDown(
                        event.getPointerId(actionIndex),
                        Math.round(mappedPoint[0]),
                        Math.round(mappedPoint[1])
                );
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                mapToGuest(event.getX(actionIndex), event.getY(actionIndex), mappedPoint);
                nativeTouches.handleDown(
                        event.getPointerId(actionIndex),
                        Math.round(mappedPoint[0]),
                        Math.round(mappedPoint[1])
                );
                return true;
            case MotionEvent.ACTION_MOVE:
                // Historical samples are already stale when this callback runs. Replaying
                // them as individual JNI/socket writes creates visible catch-up latency,
                // especially when several contacts share one batched MotionEvent.
                sendNativeMoveFrame(event);
                return true;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                mapToGuest(event.getX(actionIndex), event.getY(actionIndex), mappedPoint);
                nativeTouches.handleUp(
                        event.getPointerId(actionIndex),
                        Math.round(mappedPoint[0]),
                        Math.round(mappedPoint[1])
                );
                if (action == MotionEvent.ACTION_UP) {
                    nativeTouches.cancel();
                }
                if (action == MotionEvent.ACTION_UP) {
                    performClick();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_OUTSIDE:
                nativeTouches.cancel();
                return true;
            default:
                return true;
        }
    }

    private void sendNativeMoveFrame(MotionEvent event) {
        nativeTouches.beginMoveFrame();
        for (int pointerIndex = 0; pointerIndex < event.getPointerCount(); pointerIndex++) {
            mapToGuest(
                    event.getX(pointerIndex),
                    event.getY(pointerIndex),
                    mappedPoint
            );
            nativeTouches.handleMove(
                    event.getPointerId(pointerIndex),
                    Math.round(mappedPoint[0]),
                    Math.round(mappedPoint[1])
            );
        }
        nativeTouches.endMoveFrame();
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (!rendererAttached ||
                (!event.isFromSource(InputDevice.SOURCE_MOUSE) &&
                        !event.isFromSource(InputDevice.SOURCE_TOUCHPAD))) {
            return super.onGenericMotionEvent(event);
        }
        return handleMouseEvent(event);
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType =
                InputType.TYPE_CLASS_TEXT |
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS |
                        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN;
        outAttrs.actionLabel = "↵";
        return inputConnection;
    }

    public void showKeyboard() {
        requestFocus();
        post(() -> inputMethodManager.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT));
    }

    public void hideKeyboard() {
        var controller = ViewCompat.getWindowInsetsController(this);
        if (controller != null) controller.hide(WindowInsetsCompat.Type.ime());
        else inputMethodManager.hideSoftInputFromWindow(getWindowToken(), 0);
    }

    public void setOnInputReset(Runnable callback) {
        onInputReset = callback;
    }

    public void setOnCompanionInput(Runnable callback) {
        onCompanionInput = callback;
    }

    public void setOverlayKey(int keyCode, boolean pressed) {
        if (!rendererAttached || !connected(nativeContext)) return;
        if (pressed ? overlayKeysDown.add(keyCode) : overlayKeysDown.remove(keyCode)) {
            sendKeyEvent(0, keyCode, pressed);
        }
        requestFocus();
    }

    public void setMouseButton(int button, boolean pressed) {
        setExternalMouseButton(Source.PALETTE, button, pressed);
    }

    public void setOverlayMouseButton(int button, boolean pressed) {
        setExternalMouseButton(Source.OVERLAY, button, pressed);
    }

    private void setExternalMouseButton(Source source, int button, boolean pressed) {
        if (!rendererAttached || button < BUTTON_LEFT || button > BUTTON_RIGHT) return;
        requestFocus();
        Boolean changed = mouseButtons.set(source, button, pressed);
        if (changed != null) {
            inputSink.sendMouseEvent(0, 0, button, changed, source != Source.PHYSICAL);
        }
        trackpadGestures.setExternalMouseButtonHeld(
                mouseButtons.hasExternalButton()
        );
    }

    private void setDirectTouchLeft(boolean pressed) {
        Boolean changed = mouseButtons.set(Source.DIRECT, BUTTON_LEFT, pressed);
        if (changed != null) {
            inputSink.sendMouseEvent(0, 0, BUTTON_LEFT, changed, false);
        }
    }

    public void scrollMouse(float verticalDelta) {
        if (!rendererAttached || verticalDelta == 0) return;
        requestFocus();
        inputSink.sendMouseWheelEvent(0, verticalDelta);
    }

    private boolean handleMouseEvent(MotionEvent event) {
        mapToGuest(event.getX(), event.getY(), mappedPoint);
        inputSink.sendMouseEvent(
                mappedPoint[0],
                mappedPoint[1],
                BUTTON_UNDEFINED,
                false,
                false
        );
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_SCROLL:
                if (onCompanionInput != null) onCompanionInput.run();
                inputSink.sendMouseWheelEvent(
                        -120f * event.getAxisValue(MotionEvent.AXIS_HSCROLL),
                        120f * event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                );
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_DOWN:
                if (onCompanionInput != null) onCompanionInput.run();
                int pressed = mapButton(event);
                if (pressed != BUTTON_UNDEFINED) {
                    setExternalMouseButton(Source.PHYSICAL, pressed, true);
                }
                return true;
            case MotionEvent.ACTION_BUTTON_RELEASE:
                int released = event.getActionButton() == 0
                        ? BUTTON_UNDEFINED : mapButton(event);
                if (released != BUTTON_UNDEFINED) {
                    setExternalMouseButton(Source.PHYSICAL, released, false);
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                for (int button : mouseButtons.pressedBy(Source.PHYSICAL)) {
                    setExternalMouseButton(Source.PHYSICAL, button, false);
                }
                return true;
            default:
                return true;
        }
    }

    private void mapToGuest(float x, float y, float[] destination) {
        if (viewportWidth <= 0 || viewportHeight <= 0 ||
                guestWidth <= 0 || guestHeight <= 0) {
            destination[0] = x;
            destination[1] = y;
            return;
        }
        float mappedX =
                (x - viewportLeft) * guestWidth / (float) viewportWidth;
        float mappedY =
                (y - viewportTop) * guestHeight / (float) viewportHeight;
        destination[0] = Math.max(0, Math.min(guestWidth, mappedX));
        destination[1] = Math.max(0, Math.min(guestHeight, mappedY));
    }

    private static int mapButton(MotionEvent event) {
        int button = event.getActionButton();
        if (button == 0) {
            int state = event.getButtonState();
            if ((state & MotionEvent.BUTTON_PRIMARY) != 0) button = MotionEvent.BUTTON_PRIMARY;
            else if ((state & MotionEvent.BUTTON_SECONDARY) != 0) {
                button = MotionEvent.BUTTON_SECONDARY;
            } else if ((state & MotionEvent.BUTTON_TERTIARY) != 0) {
                button = MotionEvent.BUTTON_TERTIARY;
            }
        }
        if (button == MotionEvent.BUTTON_PRIMARY) return BUTTON_LEFT;
        if (button == MotionEvent.BUTTON_SECONDARY) return BUTTON_RIGHT;
        if (button == MotionEvent.BUTTON_TERTIARY) return BUTTON_MIDDLE;
        return BUTTON_UNDEFINED;
    }

    private void releaseTouchButton() {
        setDirectTouchLeft(false);
    }

    private void releaseAllInput() {
        for (int keyCode : overlayKeysDown) {
            if (rendererAttached && connected(nativeContext)) sendKeyEvent(0, keyCode, false);
        }
        overlayKeysDown.clear();
        trackpadGestures.cancel();
        trackpadGestures.setExternalMouseButtonHeld(false);
        nativeTouches.cancel();
        inputSink.releaseAllInput();
        mouseButtons.clear();
        if (onInputReset != null) onInputReset.run();
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) {
            releaseAllInput();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (nativeContext == 0) nativeContext = nativeInit();
    }

    @Override
    protected void onDetachedFromWindow() {
        releaseAllInput();
        notifySurfaceChanged(null);
        super.onDetachedFromWindow();
        if (nativeContext != 0) {
            nativeDestroy(nativeContext);
            nativeContext = 0;
        }
        rendererAttached = false;
    }

    private boolean replaceImeText(CharSequence replacement, boolean keepComposing) {
        String previous = composingText == null ? "" : composingText.toString();
        String next = replacement == null ? "" : replacement.toString();
        if (!rendererAttached) {
            composingText = keepComposing ? next : null;
            return true;
        }
        int sharedPrefix = 0;
        int sharedLimit = Math.min(previous.length(), next.length());
        while (sharedPrefix < sharedLimit &&
                previous.charAt(sharedPrefix) == next.charAt(sharedPrefix)) {
            sharedPrefix++;
        }
        sendDeleteKeys(previous.length() - sharedPrefix);
        if (sharedPrefix < next.length()) {
            sendTextEvent(
                    next.substring(sharedPrefix).getBytes(StandardCharsets.UTF_8)
            );
        }
        composingText = keepComposing ? next : null;
        imeHasCommittedText = true;
        return true;
    }

    private void sendDeleteKeys(int count) {
        for (int index = 0; index < count; index++) {
            sendAndroidKey(KeyEvent.KEYCODE_DEL);
        }
    }

    private void sendForwardDeleteKeys(int count) {
        for (int index = 0; index < count; index++) {
            sendAndroidKey(KeyEvent.KEYCODE_FORWARD_DEL);
        }
    }

    private void sendAndroidKey(int keyCode) {
        sendKeyEvent(0, keyCode, true);
        sendKeyEvent(0, keyCode, false);
    }

    @SuppressWarnings("unused")
    public void resetIme() {
        if (!imeHasCommittedText) return;
        imeHasCommittedText = false;
        post(() -> inputMethodManager.restartInput(this));
    }

    @SuppressWarnings("unused")
    public void setClipboardText(String text) {
        ClipboardManager clipboard =
                (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("X11 clipboard", text));
    }

    @SuppressWarnings("unused")
    public void requestClipboard() {
        // Clipboard synchronization is deliberately disabled for the first
        // renderer/surface checkpoint.
    }

    @SuppressWarnings("unused")
    private void clientConnectedStateChanged() {
        releaseAllInput();
    }

    @SuppressWarnings("unused")
    private void serverHeartbeat(long timestamp) {}

    @SuppressWarnings("unused")
    private void setRendererViewport(
            int x,
            int y,
            int width,
            int height,
            float sourceLeft,
            float sourceTop,
            float sourceWidth,
            float sourceHeight
    ) {
        shownX = x;
        shownY = y;
        shownWidth = width;
        shownHeight = height;
        shownSourceLeft = sourceLeft;
        shownSourceTop = sourceTop;
        shownSourceWidth = sourceWidth;
        shownSourceHeight = sourceHeight;
    }

    public boolean updateCursorOverlay(View cursorView, int[] cursorState) {
        if (nativeContext == 0 || shownSourceWidth <= 0f || shownSourceHeight <= 0f ||
                !getCursorState(nativeContext, cursorState)) {
            return false;
        }
        float scaleX = shownWidth / shownSourceWidth;
        float scaleY = shownHeight / shownSourceHeight;
        int width = Math.max(32, (Math.round(cursorState[4] * scaleX) + 31) / 32 * 32);
        int height = Math.max(32, (Math.round(cursorState[5] * scaleY) + 31) / 32 * 32);
        ViewGroup.LayoutParams params = cursorView.getLayoutParams();
        if (params.width != width || params.height != height) {
            params.width = width;
            params.height = height;
            cursorView.setLayoutParams(params);
        }
        cursorView.setTranslationX(
                Math.round(shownX + (cursorState[0] - cursorState[2] - shownSourceLeft) * scaleX)
        );
        cursorView.setTranslationY(
                Math.round(shownY + (cursorState[1] - cursorState[3] - shownSourceTop) * scaleY)
        );
        return true;
    }

    @SuppressWarnings("unused")
    private void onSyncReply(int serial) {}

    private native long nativeInit();
    private native void nativeDestroy(long ptr);
    private static native void setViewport(
            long ptr,
            int x,
            int y,
            int width,
            int height,
            int expectedWidth,
            int expectedHeight,
            int hiddenBottom
    );
    private static native void setFiltering(long ptr, int filtering);
    private static native void connect(long ptr, int fd);
    private static native boolean connected(long ptr);
    private static native void sendWindowChange(
            long ptr,
            int width,
            int height,
            int refreshRate,
            String displayName
    );

    @Override
    public boolean sendKeyEvent(int scanCode, int keyCode, boolean keyDown) {
        return nativeContext != 0 &&
                sendKeyEvent(nativeContext, scanCode, keyCode, keyDown);
    }

    private static native boolean sendKeyEvent(
            long ptr,
            int scanCode,
            int keyCode,
            boolean keyDown
    );

    @Override
    public void sendMouseEvent(
            float x,
            float y,
            int button,
            boolean buttonDown,
            boolean relative
    ) {
        if (nativeContext != 0) {
            sendMouseEvent(nativeContext, x, y, button, buttonDown, relative);
        }
    }

    private static native void sendMouseEvent(
            long ptr,
            float x,
            float y,
            int button,
            boolean buttonDown,
            boolean relative
    );

    @Override
    public void sendMouseWheelEvent(float deltaX, float deltaY) {
        sendMouseEvent(deltaX, deltaY, BUTTON_SCROLL, false, true);
    }

    @Override
    public void sendTouchEvent(int action, int id, int x, int y) {
        if (nativeContext != 0) sendTouchEvent(nativeContext, action, id, x, y);
    }

    private static native void sendTouchEvent(
            long ptr,
            int action,
            int id,
            int x,
            int y
    );

    @Override
    public void sendTouchFrame(int[] events, int eventCount) {
        if (nativeContext != 0) sendTouchFrame(nativeContext, events, eventCount);
    }

    private static native void sendTouchFrame(
            long ptr,
            int[] events,
            int eventCount
    );

    @Override
    public void sendTextEvent(byte[] text) {
        if (nativeContext != 0) sendTextEvent(nativeContext, text);
    }

    private static native void sendTextEvent(long ptr, byte[] text);

    @Override
    public void sendLockKeysState(int state) {
        if (nativeContext != 0) sendLockKeysState(nativeContext, state);
    }

    private static native void sendLockKeysState(long ptr, int state);

    private static native boolean getCursorState(long ptr, int[] state);

    @Override
    public void sendStylusEvent(
            float x,
            float y,
            int pressure,
            int tiltX,
            int tiltY,
            int orientation,
            int buttons,
            boolean eraser,
            boolean mouseMode
    ) {
        sendMouseEvent(x, y, BUTTON_UNDEFINED, false, false);
    }

}
