package org.randomcoder.udroid.wayland;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Build;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewConfiguration;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import java.nio.charset.StandardCharsets;

public final class WaylandDisplayView extends SurfaceView implements SurfaceHolder.Callback {
    public enum TouchMode {
        DIRECT,
        TRACKPAD,
    }

    public interface Listener {
        void onWaylandSurfaceChanged(Surface surface, int width, int height);

        void onWaylandSurfaceDestroyed();

        void onWaylandPointerMotion(double dx, double dy);

        void onWaylandPointerMotionAbsolute(double x, double y);

        void onWaylandPointerAxis(double dx, double dy);

        void onWaylandPointerButton(int button, boolean pressed);

        void onWaylandKey(int keycode, boolean pressed);

        void onWaylandPointerPosition(double x, double y, boolean visible);

        void onWaylandTextCommit(String text);

        void onWaylandTextPreedit(String text);

        void onWaylandTextDelete(int beforeBytes, int afterBytes);

        void onWaylandTextAction(int action);
    }

    private static final int BUTTON_LEFT = 272;
    private static final double TRACKPAD_SPEED = 1.25;
    private static final double SCROLL_SCALE = 8.0;

    private final float touchSlop;
    private final InputMethodManager inputMethodManager;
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
    private boolean scrolling;
    private int scrollPointerId1 = -1;
    private int scrollPointerId2 = -1;
    private float lastCentroidX;
    private float lastCentroidY;

    private boolean textInputEnabled;
    private int contentHint;
    private int contentPurpose;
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
        resetGesture();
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

    private void resetGesture() {
        if (pressed) {
            if (listener != null) listener.onWaylandPointerButton(BUTTON_LEFT, false);
            pressed = false;
        }
        activePointerId = -1;
        dragging = false;
        scrolling = false;
        scrollPointerId1 = -1;
        scrollPointerId2 = -1;
        totalX = 0f;
        totalY = 0f;
    }

    private void startScroll(MotionEvent event) {
        if (event.getPointerCount() < 2) return;
        if (pressed) {
            if (listener != null) listener.onWaylandPointerButton(BUTTON_LEFT, false);
            pressed = false;
        }
        scrolling = true;
        dragging = false;
        scrollPointerId1 = event.getPointerId(0);
        scrollPointerId2 = event.getPointerId(1);
        float x0 = event.getX(0);
        float y0 = event.getY(0);
        float x1 = event.getX(1);
        float y1 = event.getY(1);
        lastCentroidX = (x0 + x1) / 2f;
        lastCentroidY = (y0 + y1) / 2f;
    }

    private void updateScroll(MotionEvent event) {
        int index1 = event.findPointerIndex(scrollPointerId1);
        int index2 = event.findPointerIndex(scrollPointerId2);
        if (index1 < 0 || index2 < 0) return;
        float centroidX = (event.getX(index1) + event.getX(index2)) / 2f;
        float centroidY = (event.getY(index1) + event.getY(index2)) / 2f;
        float dx = centroidX - lastCentroidX;
        float dy = centroidY - lastCentroidY;
        lastCentroidX = centroidX;
        lastCentroidY = centroidY;
        if (dx != 0f || dy != 0f) {
            if (listener != null) {
                listener.onWaylandPointerAxis(dx / SCROLL_SCALE, -dy / SCROLL_SCALE);
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (listener == null) return super.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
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
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (event.getPointerCount() >= 2 && !scrolling && !pressed) {
                    startScroll(event);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (scrolling) {
                    updateScroll(event);
                    return true;
                }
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
                if (touchMode == TouchMode.DIRECT) {
                    pointerX = clamp(x, 0.0, viewportWidth);
                    pointerY = clamp(y, 0.0, viewportHeight);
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
            }
            case MotionEvent.ACTION_POINTER_UP: {
                if (scrolling) {
                    scrolling = false;
                    activePointerId = -1;
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (scrolling) {
                    resetGesture();
                    return true;
                }
                int index = event.findPointerIndex(activePointerId);
                if (index < 0) {
                    resetGesture();
                    return true;
                }
                float x = event.getX(index);
                float y = event.getY(index);
                if (touchMode == TouchMode.DIRECT) {
                    pointerX = clamp(x, 0.0, viewportWidth);
                    pointerY = clamp(y, 0.0, viewportHeight);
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
            }
            case MotionEvent.ACTION_CANCEL: {
                resetGesture();
                return true;
            }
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
            default: return -1;
        }
    }

    public void onTextInputState(
            boolean enabled,
            int hint,
            int purpose,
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
        cursorRectX = x;
        cursorRectY = y;
        cursorRectWidth = width;
        cursorRectHeight = height;
        if (surrounding != null) {
            surroundingText = surrounding;
        } else {
            surroundingText = "";
        }
        cursorChar = byteOffsetToCharOffset(surroundingText, cursorByte);
        anchorChar = byteOffsetToCharOffset(surroundingText, anchorByte);
        composingText = "";
        textInputEnabled = enabled;
        if (enabled) {
            requestFocus();
            int mappedType = mapInputType(hint, purpose);
            boolean typeChanged = mappedType != lastEditorInputType;
            lastEditorInputType = mappedType;
            post(
                    () -> {
                        if (!enabled || getWindowToken() == null) return;
                        if (becameEnabled || typeChanged) {
                            inputMethodManager.restartInput(this);
                        }
                        inputMethodManager.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
                    });
        } else {
            composingText = "";
            postedHideKeyBoard();
        }
    }

    public void onSurfaceDetached() {
        resetGesture();
    }

    private void postedHideKeyBoard() {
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

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = mapInputType(contentHint, contentPurpose);
        outAttrs.imeOptions =
                EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_FULLSCREEN;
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

    private static final class WaylandInputConnection extends BaseInputConnection {
        private final WaylandDisplayView view;

        WaylandInputConnection(WaylandDisplayView view) {
            super(view, true);
            this.view = view;
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            String committed = text == null ? "" : text.toString();
            view.applyCommitText(committed);
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            String composed = text == null ? "" : text.toString();
            view.composingText = composed;
            if (view.listener != null) view.listener.onWaylandTextPreedit(composed);
            return true;
        }

        @Override
        public boolean finishComposingText() {
            if (!view.composingText.isEmpty()) {
                String committed = view.composingText;
                view.applyCommitText(committed);
            } else {
                if (view.listener != null) view.listener.onWaylandTextPreedit("");
            }
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            view.deleteSurrounding(beforeLength, afterLength);
            return true;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            view.deleteSurrounding(beforeLength, afterLength);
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
            if (view.listener != null) view.listener.onWaylandTextAction(1);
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

    private void applyCommitText(String text) {
        int start = Math.max(0, Math.min(cursorChar, surroundingText.length()));
        int end = Math.max(0, Math.min(anchorChar, surroundingText.length()));
        if (start > end) {
            int swap = start;
            start = end;
            end = swap;
        }
        String updated =
                surroundingText.substring(0, start) + text + surroundingText.substring(end);
        surroundingText = updated;
        cursorChar = start + text.length();
        anchorChar = cursorChar;
        composingText = "";
        if (listener != null) listener.onWaylandTextCommit(text);
    }

    private void deleteSurrounding(int beforeChars, int afterChars) {
        int cursor = Math.max(0, Math.min(cursorChar, surroundingText.length()));
        int start = Math.max(0, cursor - Math.max(0, beforeChars));
        int end = Math.min(surroundingText.length(), cursor + Math.max(0, afterChars));
        if (start == end) {
            if (listener != null) {
                listener.onWaylandTextDelete(Math.max(0, beforeChars), Math.max(0, afterChars));
            }
            return;
        }
        int beforeBytes = charOffsetToByteOffset(surroundingText, cursor)
                - charOffsetToByteOffset(surroundingText, start);
        int afterBytes = charOffsetToByteOffset(surroundingText, end)
                - charOffsetToByteOffset(surroundingText, cursor);
        surroundingText = surroundingText.substring(0, start) + surroundingText.substring(end);
        cursorChar = start;
        anchorChar = start;
        composingText = "";
        if (listener != null) listener.onWaylandTextDelete(beforeBytes, afterBytes);
    }
}
