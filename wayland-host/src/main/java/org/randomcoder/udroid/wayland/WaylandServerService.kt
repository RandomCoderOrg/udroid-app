package org.randomcoder.udroid.wayland

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.system.Os
import android.util.Log
import android.view.Surface
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class WaylandServerService : Service() {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val nativeStarted = AtomicBoolean(false)
    private var startConfig: StartConfig? = null
    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var activeSurface: Surface? = null
    private var activeWidth = 0
    private var activeHeight = 0
    private var outputScale = 1
    private var outputDensityDpi = 0
    private var outputTransform = 0
    private var appliedOutputScale = 0
    private var appliedOutputDensityDpi = 0
    private var appliedOutputTransform = -1
    private var statusClient: Messenger? = null
    private var bootId: String? = null

    private val platformListener =
        object : WaylandNativeBridge.PlatformListener {
            override fun onGuestClipboardContent(
                plain: String?,
                html: String?,
                uriList: String?,
                image: ByteArray?,
                imageMime: String?,
            ) {
                ioExecutor.execute {
                    var imagePath: String? = null
                    if (image != null && image.isNotEmpty()) {
                        val directory = File(cacheDir, "wayland-clipboard")
                        directory.mkdirs()
                        val extension = imageExtension(imageMime)
                        val file = File(directory, "incoming.$extension")
                        runCatching { file.writeBytes(image) }
                            .onSuccess { imagePath = file.absolutePath }
                            .onFailure { Log.w(TAG, "Could not store clipboard image", it) }
                    }
                    mainHandler.post {
                        sendEvent(WaylandServerProtocol.EVENT_CLIPBOARD_CONTENT) {
                            putString(WaylandServerProtocol.KEY_TEXT, plain)
                            putString(WaylandServerProtocol.KEY_HTML, html)
                            putString(WaylandServerProtocol.KEY_URI_LIST, uriList)
                            putString(WaylandServerProtocol.KEY_IMAGE_PATH, imagePath)
                            putString(WaylandServerProtocol.KEY_IMAGE_MIME, imageMime)
                        }
                    }
                }
            }

            override fun onGuestDragContent(
                plain: String?,
                html: String?,
                uriList: String?,
                image: ByteArray?,
                imageMime: String?,
            ) {
                ioExecutor.execute {
                    var imagePath: String? = null
                    if (image != null && image.isNotEmpty()) {
                        val directory = File(cacheDir, "wayland-clipboard")
                        directory.mkdirs()
                        val extension = imageExtension(imageMime)
                        val file = File(directory, "drag-incoming.$extension")
                        runCatching { file.writeBytes(image) }
                            .onSuccess { imagePath = file.absolutePath }
                            .onFailure { Log.w(TAG, "Could not store drag image", it) }
                    }
                    mainHandler.post {
                        sendEvent(WaylandServerProtocol.EVENT_DRAG_CONTENT) {
                            putString(WaylandServerProtocol.KEY_TEXT, plain)
                            putString(WaylandServerProtocol.KEY_HTML, html)
                            putString(WaylandServerProtocol.KEY_URI_LIST, uriList)
                            putString(WaylandServerProtocol.KEY_IMAGE_PATH, imagePath)
                            putString(WaylandServerProtocol.KEY_IMAGE_MIME, imageMime)
                        }
                    }
                }
            }

            override fun onTextInputState(
                enabled: Boolean,
                contentHint: Int,
                contentPurpose: Int,
                availableActions: Int,
                surroundingText: String,
                cursor: Int,
                anchor: Int,
                cursorX: Int,
                cursorY: Int,
                cursorWidth: Int,
                cursorHeight: Int,
            ) {
                mainHandler.post {
                    sendEvent(WaylandServerProtocol.EVENT_TEXT_INPUT_STATE) {
                        putBoolean(WaylandServerProtocol.KEY_ENABLED, enabled)
                        putInt(WaylandServerProtocol.KEY_CONTENT_HINT, contentHint)
                        putInt(WaylandServerProtocol.KEY_CONTENT_PURPOSE, contentPurpose)
                        putInt(WaylandServerProtocol.KEY_AVAILABLE_ACTIONS, availableActions)
                        putString(WaylandServerProtocol.KEY_SURROUNDING_TEXT, surroundingText)
                        putInt(WaylandServerProtocol.KEY_CURSOR, cursor)
                        putInt(WaylandServerProtocol.KEY_ANCHOR, anchor)
                        putInt(WaylandServerProtocol.KEY_CURSOR_X, cursorX)
                        putInt(WaylandServerProtocol.KEY_CURSOR_Y, cursorY)
                        putInt(WaylandServerProtocol.KEY_CURSOR_WIDTH, cursorWidth)
                        putInt(WaylandServerProtocol.KEY_CURSOR_HEIGHT, cursorHeight)
                    }
                }
            }

            override fun onTextInputPanel(show: Boolean) {
                mainHandler.post {
                    sendEvent(WaylandServerProtocol.EVENT_TEXT_INPUT_PANEL) {
                        putBoolean(WaylandServerProtocol.KEY_SHOW, show)
                    }
                }
            }

            override fun onPointerCursorVisible(visible: Boolean) {
                mainHandler.post {
                    sendEvent(WaylandServerProtocol.EVENT_CURSOR_VISIBLE) {
                        putBoolean(WaylandServerProtocol.KEY_VISIBLE, visible)
                    }
                }
            }

            override fun onPointerCursorShape(shape: Int) {
                mainHandler.post {
                    sendEvent(WaylandServerProtocol.EVENT_CURSOR_SHAPE) {
                        putInt(WaylandServerProtocol.KEY_SHAPE, shape)
                    }
                }
            }
        }
    private val messenger by lazy {
        Messenger(
            Handler(Looper.getMainLooper()) { message ->
                when (message.what) {
                    WaylandServerProtocol.MESSAGE_START -> handleStart(message)
                    WaylandServerProtocol.MESSAGE_STOP -> handleStop(message)
                    WaylandServerProtocol.MESSAGE_SURFACE -> handleSurface(message)
                    WaylandServerProtocol.MESSAGE_GEOMETRY -> handleGeometry(message)
                    WaylandServerProtocol.MESSAGE_OUTPUT_CONFIG -> handleOutputConfig(message)
                    WaylandServerProtocol.MESSAGE_POINTER_MOTION -> handlePointerMotion(message)
                    WaylandServerProtocol.MESSAGE_POINTER_MOTION_ABSOLUTE ->
                        handlePointerMotionAbsolute(message)
                    WaylandServerProtocol.MESSAGE_POINTER_AXIS -> handlePointerAxis(message)
                    WaylandServerProtocol.MESSAGE_POINTER_BUTTON -> handlePointerButton(message)
                    WaylandServerProtocol.MESSAGE_KEY -> handleKey(message)
                    WaylandServerProtocol.MESSAGE_TOUCH_DOWN -> handleTouchDown(message)
                    WaylandServerProtocol.MESSAGE_TOUCH_MOTION -> handleTouchMotion(message)
                    WaylandServerProtocol.MESSAGE_TOUCH_UP -> handleTouchUp(message)
                    WaylandServerProtocol.MESSAGE_TOUCH_FRAME -> {
                        if (nativeStarted.get()) WaylandNativeBridge.nativeTouchFrame()
                    }
                    WaylandServerProtocol.MESSAGE_TOUCH_CANCEL -> {
                        if (nativeStarted.get()) WaylandNativeBridge.nativeTouchCancel()
                    }
                    WaylandServerProtocol.MESSAGE_GESTURE_SWIPE_BEGIN -> {
                        if (nativeStarted.get()) {
                            WaylandNativeBridge.nativeGestureSwipeBegin(
                                message.data.getInt(WaylandServerProtocol.KEY_FINGERS, 0),
                            )
                        }
                    }
                    WaylandServerProtocol.MESSAGE_GESTURE_SWIPE_UPDATE -> {
                        if (nativeStarted.get()) {
                            WaylandNativeBridge.nativeGestureSwipeUpdate(
                                message.data.getDouble(WaylandServerProtocol.KEY_DELTA_X, 0.0),
                                message.data.getDouble(WaylandServerProtocol.KEY_DELTA_Y, 0.0),
                            )
                        }
                    }
                    WaylandServerProtocol.MESSAGE_GESTURE_SWIPE_END -> {
                        if (nativeStarted.get()) {
                            WaylandNativeBridge.nativeGestureSwipeEnd(
                                message.data.getBoolean(WaylandServerProtocol.KEY_CANCELLED, false),
                            )
                        }
                    }
                    WaylandServerProtocol.MESSAGE_GESTURE_PINCH_BEGIN -> {
                        if (nativeStarted.get()) {
                            WaylandNativeBridge.nativeGesturePinchBegin(
                                message.data.getInt(WaylandServerProtocol.KEY_FINGERS, 0),
                            )
                        }
                    }
                    WaylandServerProtocol.MESSAGE_GESTURE_PINCH_UPDATE -> {
                        if (nativeStarted.get()) {
                            WaylandNativeBridge.nativeGesturePinchUpdate(
                                message.data.getDouble(WaylandServerProtocol.KEY_DELTA_X, 0.0),
                                message.data.getDouble(WaylandServerProtocol.KEY_DELTA_Y, 0.0),
                                message.data.getDouble(WaylandServerProtocol.KEY_SCALE, 1.0),
                                message.data.getDouble(WaylandServerProtocol.KEY_ROTATION, 0.0),
                            )
                        }
                    }
                    WaylandServerProtocol.MESSAGE_GESTURE_PINCH_END -> {
                        if (nativeStarted.get()) {
                            WaylandNativeBridge.nativeGesturePinchEnd(
                                message.data.getBoolean(WaylandServerProtocol.KEY_CANCELLED, false),
                            )
                        }
                    }
                    WaylandServerProtocol.MESSAGE_GESTURE_HOLD_BEGIN -> {
                        if (nativeStarted.get()) {
                            WaylandNativeBridge.nativeGestureHoldBegin(
                                message.data.getInt(WaylandServerProtocol.KEY_FINGERS, 0),
                            )
                        }
                    }
                    WaylandServerProtocol.MESSAGE_GESTURE_HOLD_END -> {
                        if (nativeStarted.get()) {
                            WaylandNativeBridge.nativeGestureHoldEnd(
                                message.data.getBoolean(WaylandServerProtocol.KEY_CANCELLED, false),
                            )
                        }
                    }
                    WaylandServerProtocol.MESSAGE_TEXT_COMMIT -> handleTextCommand(message) { text ->
                        WaylandNativeBridge.nativeTextInputCommit(text)
                    }
                    WaylandServerProtocol.MESSAGE_TEXT_PREEDIT -> handleTextPreedit(message)
                    WaylandServerProtocol.MESSAGE_TEXT_DELETE -> handleTextDelete(message)
                    WaylandServerProtocol.MESSAGE_TEXT_ACTION -> handleTextAction(message)
                    WaylandServerProtocol.MESSAGE_CLIPBOARD_SET -> handleClipboardSet(message)
                    WaylandServerProtocol.MESSAGE_DRAG_BEGIN -> handleDragBegin(message)
                    WaylandServerProtocol.MESSAGE_DRAG_MOVE -> handleDragMove(message)
                    WaylandServerProtocol.MESSAGE_DRAG_DROP -> handleDragDrop(message)
                    WaylandServerProtocol.MESSAGE_DRAG_CANCEL -> handleDragCancel()
                    else -> return@Handler false
                }
                true
            },
        )
    }

    override fun onCreate() {
        super.onCreate()
        WaylandNativeBridge.setPlatformListener(platformListener)
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        stopNativeLocked(notifyState = false)
        return false
    }

    override fun onDestroy() {
        stopNativeLocked(notifyState = false)
        WaylandNativeBridge.setPlatformListener(null)
        ioExecutor.shutdown()
        super.onDestroy()
    }

    private fun handleStart(message: Message) {
        if (message.arg1 != WaylandServerProtocol.VERSION) {
            reply(
                message.replyTo,
                WaylandServerProtocol.STATE_FAILED,
                "Unsupported Wayland Binder protocol ${message.arg1}",
            )
            return
        }
        val data = message.data
        statusClient = message.replyTo
        bootId = data.getString(WaylandServerProtocol.KEY_BOOT_ID)
        outputScale =
            WaylandOutputScale.normalizeScale(
                data.getInt(WaylandServerProtocol.KEY_OUTPUT_SCALE, outputScale),
            )
        outputDensityDpi =
            WaylandOutputScale.normalizeDensityDpi(
                data.getInt(WaylandServerProtocol.KEY_DENSITY_DPI, outputDensityDpi),
            )
        outputTransform =
            data.getInt(WaylandServerProtocol.KEY_OUTPUT_TRANSFORM, outputTransform)
                .coerceIn(0, 3)
        appliedOutputScale = 0
        appliedOutputDensityDpi = 0
        appliedOutputTransform = -1
        val runtimeDirectory =
            requireNotNull(data.getString(WaylandServerProtocol.KEY_RUNTIME_DIRECTORY)) {
                "Missing Wayland runtime directory"
            }.let(::File)
        val xkbRoot =
            requireNotNull(data.getString(WaylandServerProtocol.KEY_XKB_ROOT)) {
                "Missing XKB data directory"
            }.let(::File)
        runCatching {
            prepareRuntime(runtimeDirectory, xkbRoot)
            startConfig =
                StartConfig(
                    width = data.getInt(WaylandServerProtocol.KEY_WIDTH, 0),
                    height = data.getInt(WaylandServerProtocol.KEY_HEIGHT, 0),
                    refresh = data.getInt(WaylandServerProtocol.KEY_REFRESH, 60_000),
                )
            reply(
                statusClient,
                WaylandServerProtocol.STATE_STARTING,
                "Starting Wayland display",
                bootId = bootId,
            )
            startNativeIfReady()
        }.onFailure { error ->
            Log.e(TAG, "Embedded Wayland start failed", error)
            stopNativeLocked(notifyState = false)
            reply(
                statusClient,
                WaylandServerProtocol.STATE_FAILED,
                error.message ?: error.javaClass.simpleName,
                bootId = bootId,
            )
        }
    }

    private fun handleOutputConfig(message: Message) {
        val scale =
            WaylandOutputScale.normalizeScale(
                message.data.getInt(WaylandServerProtocol.KEY_OUTPUT_SCALE, outputScale),
            )
        val density =
            WaylandOutputScale.normalizeDensityDpi(
                message.data.getInt(WaylandServerProtocol.KEY_DENSITY_DPI, outputDensityDpi),
            )
        val transform =
            message.data
                .getInt(WaylandServerProtocol.KEY_OUTPUT_TRANSFORM, outputTransform)
                .coerceIn(0, 3)
        if (
            scale == outputScale &&
                density == outputDensityDpi &&
                transform == outputTransform
        ) {
            return
        }
        outputScale = scale
        outputDensityDpi = density
        outputTransform = transform
        if (nativeStarted.get()) applyOutputConfig()
    }

    private fun applyOutputConfig() {
        if (!nativeStarted.get()) return
        if (
            appliedOutputScale == outputScale &&
                appliedOutputDensityDpi == outputDensityDpi &&
                appliedOutputTransform == outputTransform
        ) {
            return
        }
        val applied =
            WaylandNativeBridge.nativeSetOutputConfig(
                outputScale,
                outputDensityDpi,
                outputTransform,
            )
        if (!applied) {
            Log.w(TAG, "Could not apply Wayland output config")
            return
        }
        appliedOutputScale = outputScale
        appliedOutputDensityDpi = outputDensityDpi
        appliedOutputTransform = outputTransform
    }

    private fun prepareRuntime(
        runtimeDirectory: File,
        xkbRoot: File,
    ) {
        val filesRoot = filesDir.canonicalFile
        val runtime = runtimeDirectory.canonicalFile
        require(
            runtime.path == filesRoot.path ||
                runtime.path.startsWith(filesRoot.path + File.separator),
        ) {
            "Wayland runtime directory must stay in app-private storage"
        }
        check(runtime.isDirectory || runtime.mkdirs()) {
            "Could not create the Wayland runtime directory"
        }
        Os.chmod(runtime.absolutePath, 0x1c0) // 0700
        require(xkbRoot.isDirectory) {
            "XKB data is missing at ${xkbRoot.absolutePath}"
        }
        val clipboard =
            File(runtime, WaylandRuntimePaths.CLIPBOARD_DIRECTORY)
        clipboard.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        check(clipboard.isDirectory || clipboard.mkdirs()) {
            "Could not create the shared clipboard directory"
        }
        Os.chmod(clipboard.absolutePath, 0x1c0) // 0700
        val socket = File(runtime, WaylandRuntimePaths.SOCKET_NAME)
        if (socket.exists() && !socket.delete()) {
            error("Could not remove the stale Wayland socket")
        }
        Os.setenv("XDG_RUNTIME_DIR", runtime.absolutePath, true)
        Os.setenv("XKB_CONFIG_ROOT", xkbRoot.canonicalPath, true)
        Os.setenv("WAYLAND_DISPLAY", WaylandRuntimePaths.SOCKET_NAME, true)
    }

    private fun handleSurface(message: Message) {
        @Suppress("DEPRECATION")
        val updated = message.data.getParcelable<Surface>(WaylandServerProtocol.KEY_SURFACE)
        surface = updated
        surfaceWidth = message.data.getInt(WaylandServerProtocol.KEY_WIDTH, surfaceWidth)
        surfaceHeight = message.data.getInt(WaylandServerProtocol.KEY_HEIGHT, surfaceHeight)
        runCatching { startNativeIfReady() }
            .onFailure { error ->
                Log.e(TAG, "Could not attach Wayland surface", error)
                stopNativeLocked(notifyState = false)
                reply(
                    statusClient,
                    WaylandServerProtocol.STATE_FAILED,
                    error.message ?: error.javaClass.simpleName,
                    bootId = bootId,
                )
            }
    }

    private fun handleGeometry(message: Message) {
        val width = message.data.getInt(WaylandServerProtocol.KEY_WIDTH, surfaceWidth)
        val height = message.data.getInt(WaylandServerProtocol.KEY_HEIGHT, surfaceHeight)
        if (width == surfaceWidth && height == surfaceHeight) return
        surfaceWidth = width
        surfaceHeight = height
        runCatching { startNativeIfReady() }
            .onFailure { error ->
                Log.e(TAG, "Could not resize Wayland surface", error)
                stopNativeLocked(notifyState = false)
                reply(
                    statusClient,
                    WaylandServerProtocol.STATE_FAILED,
                    error.message ?: error.javaClass.simpleName,
                    bootId = bootId,
                )
            }
    }

    private fun startNativeIfReady() {
        val config = startConfig ?: return
        val width = surfaceWidth
        val height = surfaceHeight
        if (nativeStarted.get()) {
            val current = surface?.takeIf { it.isValid }
            if (current == null) {
                if (activeSurface != null) {
                    WaylandNativeBridge.nativeUpdateSurface(null, 0, 0)
                    activeSurface = null
                    activeWidth = 0
                    activeHeight = 0
                }
                return
            }
            if (width <= 0 || height <= 0) return
            val sameSurface = activeSurface === current
            if (sameSurface && activeWidth == width && activeHeight == height) return
            val updated =
                if (sameSurface) {
                    WaylandNativeBridge.nativeResizeSurface(width, height)
                } else {
                    WaylandNativeBridge.nativeUpdateSurface(current, width, height)
                }
            if (!updated) {
                error("libudroid_wayland rejected the display resize")
            }
            activeSurface = current
            activeWidth = width
            activeHeight = height
            return
        }
        val currentSurface = surface ?: return
        if (!currentSurface.isValid) return
        if (width <= 0 || height <= 0) return
        WaylandNativeBridge.ensureLoaded(this)
        Os.setenv("UDROID_OUTPUT_SCALE", outputScale.toString(), true)
        Os.setenv("UDROID_OUTPUT_DENSITY_DPI", outputDensityDpi.toString(), true)
        Os.setenv("UDROID_OUTPUT_TRANSFORM", outputTransform.toString(), true)
        val started =
            WaylandNativeBridge.nativeStart(
                currentSurface,
                width,
                height,
                config.refresh,
                WaylandRuntimePaths.SOCKET_NAME,
            )
        if (!started) {
            error("libudroid_wayland rejected the display configuration")
        }
        nativeStarted.set(true)
        activeSurface = currentSurface
        activeWidth = width
        activeHeight = height
        applyOutputConfig()

        val socket = WaylandRuntimePaths.displaySocket(this)
        var waited = 0
        while (!socket.exists() && waited < 3000) {
            Thread.sleep(50)
            waited += 50
        }
        if (!socket.exists()) {
            stopNativeLocked(notifyState = false)
            error("Wayland socket did not appear at ${socket.absolutePath}")
        }
        reply(
            statusClient,
            WaylandServerProtocol.STATE_READY,
            "Wayland display is ready",
            socket.absolutePath,
            bootId,
        )
    }

    private fun stopNativeLocked(notifyState: Boolean) {
        if (nativeStarted.compareAndSet(true, false)) {
            runCatching { WaylandNativeBridge.nativeStop() }
                .onFailure { Log.w(TAG, "Could not stop Wayland display", it) }
            activeSurface = null
            activeWidth = 0
            activeHeight = 0
            appliedOutputScale = 0
            appliedOutputDensityDpi = 0
            appliedOutputTransform = -1
            runCatching {
                val socket = WaylandRuntimePaths.displaySocket(this)
                if (socket.exists()) socket.delete()
            }
        }
        if (notifyState) {
            reply(
                statusClient,
                WaylandServerProtocol.STATE_STOPPING,
                "Stopping Wayland display",
                bootId = bootId,
            )
        }
    }

    private fun handleStop(message: Message) {
        stopNativeLocked(notifyState = true)
        val target = message.replyTo ?: statusClient
        if (target !== statusClient) {
            reply(
                target,
                WaylandServerProtocol.STATE_STOPPING,
                "Stopping Wayland display",
                bootId = bootId,
            )
        }
        mainHandler.postDelayed(::stopSelf, STOP_EXIT_DELAY_MILLIS)
    }

    private fun handlePointerMotion(message: Message) {
        if (!nativeStarted.get()) return
        val dx = message.data.getDouble(WaylandServerProtocol.KEY_DELTA_X, 0.0)
        val dy = message.data.getDouble(WaylandServerProtocol.KEY_DELTA_Y, 0.0)
        WaylandNativeBridge.nativePointerMotionRelative(dx, dy)
    }

    private fun handlePointerMotionAbsolute(message: Message) {
        if (!nativeStarted.get()) return
        val x = message.data.getDouble(WaylandServerProtocol.KEY_X, 0.0)
        val y = message.data.getDouble(WaylandServerProtocol.KEY_Y, 0.0)
        WaylandNativeBridge.nativePointerMotionAbsolute(x, y)
    }

    private fun handlePointerAxis(message: Message) {
        if (!nativeStarted.get()) return
        val dx = message.data.getDouble(WaylandServerProtocol.KEY_AXIS_X, 0.0)
        val dy = message.data.getDouble(WaylandServerProtocol.KEY_AXIS_Y, 0.0)
        val source = message.data.getInt(WaylandServerProtocol.KEY_SOURCE, 1)
        val discreteX = message.data.getBoolean(WaylandServerProtocol.KEY_DISCRETE_X, false)
        val stepsX = message.data.getInt(WaylandServerProtocol.KEY_STEPS_X, 0)
        val discreteY = message.data.getBoolean(WaylandServerProtocol.KEY_DISCRETE_Y, false)
        val stepsY = message.data.getInt(WaylandServerProtocol.KEY_STEPS_Y, 0)
        WaylandNativeBridge.nativePointerAxis(
            dx,
            dy,
            source,
            discreteX,
            stepsX,
            discreteY,
            stepsY,
        )
    }

    private fun handleTouchDown(message: Message) {
        if (!nativeStarted.get()) return
        WaylandNativeBridge.nativeTouchDown(
            message.data.getDouble(WaylandServerProtocol.KEY_X, 0.0),
            message.data.getDouble(WaylandServerProtocol.KEY_Y, 0.0),
            message.data.getInt(WaylandServerProtocol.KEY_POINTER_ID, 0),
        )
    }

    private fun handleTouchMotion(message: Message) {
        if (!nativeStarted.get()) return
        WaylandNativeBridge.nativeTouchMotion(
            message.data.getDouble(WaylandServerProtocol.KEY_X, 0.0),
            message.data.getDouble(WaylandServerProtocol.KEY_Y, 0.0),
            message.data.getInt(WaylandServerProtocol.KEY_POINTER_ID, 0),
        )
    }

    private fun handleTouchUp(message: Message) {
        if (!nativeStarted.get()) return
        WaylandNativeBridge.nativeTouchUp(
            message.data.getInt(WaylandServerProtocol.KEY_POINTER_ID, 0),
        )
    }

    private fun handleTextCommand(message: Message, action: (String) -> Unit) {
        if (!nativeStarted.get()) return
        action(message.data.getString(WaylandServerProtocol.KEY_TEXT).orEmpty())
    }

    private fun handleTextPreedit(message: Message) {
        if (!nativeStarted.get()) return
        val text = message.data.getString(WaylandServerProtocol.KEY_TEXT).orEmpty()
        val cursorBytes =
            message.data.getInt(WaylandServerProtocol.KEY_CURSOR_BYTES, 0)
        WaylandNativeBridge.nativeTextInputPreedit(text, cursorBytes)
    }

    private fun handleTextDelete(message: Message) {
        if (!nativeStarted.get()) return
        val before =
            message.data.getInt(WaylandServerProtocol.KEY_BEFORE_LENGTH, 0)
        val after =
            message.data.getInt(WaylandServerProtocol.KEY_AFTER_LENGTH, 0)
        WaylandNativeBridge.nativeTextInputDelete(before, after)
    }

    private fun handleTextAction(message: Message) {
        if (!nativeStarted.get()) return
        val action = message.data.getInt(WaylandServerProtocol.KEY_ACTION, 0)
        WaylandNativeBridge.nativeTextInputAction(action)
    }

    private fun handleClipboardSet(message: Message) {
        if (!nativeStarted.get()) return
        val data = message.data
        WaylandNativeBridge.nativeSetClipboardContent(
            data.getString(WaylandServerProtocol.KEY_TEXT),
            data.getString(WaylandServerProtocol.KEY_HTML),
            data.getString(WaylandServerProtocol.KEY_URI_LIST),
            data.getString(WaylandServerProtocol.KEY_IMAGE_PATH),
            data.getString(WaylandServerProtocol.KEY_IMAGE_MIME),
            data.getString(WaylandServerProtocol.KEY_FALLBACK_IMAGE_PATH),
            data.getString(WaylandServerProtocol.KEY_FALLBACK_IMAGE_MIME),
        )
    }

    private fun handleDragBegin(message: Message) {
        if (!nativeStarted.get()) return
        WaylandNativeBridge.nativeDragBegin(
            message.data.getString(WaylandServerProtocol.KEY_DRAG_MIMES).orEmpty(),
            message.data.getDouble(WaylandServerProtocol.KEY_X, 0.0),
            message.data.getDouble(WaylandServerProtocol.KEY_Y, 0.0),
        )
    }

    private fun handleDragMove(message: Message) {
        if (!nativeStarted.get()) return
        WaylandNativeBridge.nativeDragMove(
            message.data.getDouble(WaylandServerProtocol.KEY_X, 0.0),
            message.data.getDouble(WaylandServerProtocol.KEY_Y, 0.0),
        )
    }

    private fun handleDragDrop(message: Message) {
        if (!nativeStarted.get()) return
        val data = message.data
        WaylandNativeBridge.nativeDragDrop(
            data.getDouble(WaylandServerProtocol.KEY_X, 0.0),
            data.getDouble(WaylandServerProtocol.KEY_Y, 0.0),
            data.getString(WaylandServerProtocol.KEY_TEXT),
            data.getString(WaylandServerProtocol.KEY_HTML),
            data.getString(WaylandServerProtocol.KEY_URI_LIST),
            data.getString(WaylandServerProtocol.KEY_IMAGE_PATH),
            data.getString(WaylandServerProtocol.KEY_IMAGE_MIME),
            data.getString(WaylandServerProtocol.KEY_FALLBACK_IMAGE_PATH),
            data.getString(WaylandServerProtocol.KEY_FALLBACK_IMAGE_MIME),
        )
    }

    private fun handleDragCancel() {
        if (!nativeStarted.get()) return
        WaylandNativeBridge.nativeDragCancel()
    }

    private fun handlePointerButton(message: Message) {
        if (!nativeStarted.get()) return
        val button = message.data.getInt(WaylandServerProtocol.KEY_BUTTON, 272)
        val pressed = message.data.getBoolean(WaylandServerProtocol.KEY_PRESSED, false)
        WaylandNativeBridge.nativePointerButton(button, pressed)
    }

    private fun handleKey(message: Message) {
        if (!nativeStarted.get()) return
        val keycode = message.data.getInt(WaylandServerProtocol.KEY_KEYCODE, 0)
        val pressed = message.data.getBoolean(WaylandServerProtocol.KEY_PRESSED, false)
        WaylandNativeBridge.nativeKey(keycode, pressed)
    }

    private fun sendEvent(
        eventType: String,
        populate: Bundle.() -> Unit = {},
    ) {
        val client = statusClient ?: return
        val bundle =
            Bundle().apply {
                putString(WaylandServerProtocol.KEY_EVENT_TYPE, eventType)
                populate()
            }
        val response =
            Message.obtain(null, WaylandServerProtocol.MESSAGE_EVENT).apply {
                arg1 = WaylandServerProtocol.VERSION
                data = bundle
            }
        runCatching { client.send(response) }
            .onFailure { Log.w(TAG, "Could not send Wayland event", it) }
    }

    private fun reply(
        client: Messenger?,
        state: String,
        detail: String,
        socketPath: String? = null,
        bootId: String? = null,
    ) {
        if (client == null) return
        val response =
            Message.obtain(null, WaylandServerProtocol.MESSAGE_STATUS).apply {
                arg1 = WaylandServerProtocol.VERSION
                data =
                    Bundle().apply {
                        putString(WaylandServerProtocol.KEY_STATE, state)
                        putString(WaylandServerProtocol.KEY_DETAIL, detail)
                        putString(WaylandServerProtocol.KEY_BOOT_ID, bootId)
                        if (socketPath != null) {
                            putString(WaylandServerProtocol.KEY_SOCKET_PATH, socketPath)
                        }
                    }
            }
        runCatching { client.send(response) }
            .onFailure { Log.w(TAG, "Could not send Wayland state", it) }
    }

    private data class StartConfig(
        val width: Int,
        val height: Int,
        val refresh: Int,
    )

    private fun imageExtension(mime: String?): String =
        when (mime?.lowercase()) {
            "image/png" -> "png"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> "bin"
        }

    private companion object {
        const val TAG = "uDroid-WaylandService"
        const val STOP_EXIT_DELAY_MILLIS = 100L
    }
}
