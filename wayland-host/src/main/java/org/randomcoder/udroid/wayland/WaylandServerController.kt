package org.randomcoder.udroid.wayland

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import android.view.Surface
import java.io.File

class WaylandServerController(
    private val context: Context,
    private val journal: WaylandHostJournal = NoOpWaylandHostJournal,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val replyMessenger =
        Messenger(
            Handler(Looper.getMainLooper()) { message ->
                when (message.what) {
                    WaylandServerProtocol.MESSAGE_STATUS -> {
                        recordStatus(message.data)
                        true
                    }
                    WaylandServerProtocol.MESSAGE_EVENT -> {
                        recordEvent(message.data)
                        true
                    }
                    else -> false
                }
            },
        )
    private var server: Messenger? = null
    private var bound = false
    private var pendingStart: StartRequest? = null
    private var ready = false
    private var readyRuntimeDirectory: File? = null
    private var pendingSurface: Surface? = null
    private var pendingWidth = 0
    private var pendingHeight = 0
    private var pendingOutputScale = 1
    private var pendingOutputDensityDpi = 0
    private var pendingOutputTransform = 0
    private val readyCallbacks = mutableListOf<(File?) -> Unit>()
    var failureDetail: String? = null
        private set
    var eventListener: WaylandEventListener? = null
    private var stoppingForBootId: String? = null

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                binder: IBinder,
            ) {
                Log.d(TAG, "Wayland service connected")
                server = Messenger(binder)
                pendingStart?.let(::sendStart)
                sendSurfaceIfReady()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                server = null
                bound = false
                fail("Embedded Wayland process disconnected")
            }

            override fun onBindingDied(name: ComponentName) {
                onServiceDisconnected(name)
                stop(pendingStart?.bootId)
            }
        }

    fun start(
        rootfs: File,
        bootId: String,
        width: Int,
        height: Int,
    ): File {
        val runtimeDirectory = WaylandRuntimePaths.runtimeDirectory(context)
        check(runtimeDirectory.mkdirs() || runtimeDirectory.isDirectory) {
            "Could not prepare the Wayland runtime directory"
        }
        val xkbRoot = WaylandRuntimePaths.xkbRoot(context, rootfs)
        val request = StartRequest(runtimeDirectory, xkbRoot, width, height, bootId)
        pendingStart = request
        ready = false
        readyRuntimeDirectory = null
        failureDetail = null
        stoppingForBootId = null
        journal.append(
            component = "wayland",
            severity = "info",
            event = "server_start_requested",
            message = "Requesting Wayland display",
            bootId = bootId,
            fields =
                mapOf(
                    "protocol_version" to WaylandServerProtocol.VERSION,
                    "socket" to WaylandRuntimePaths.displaySocket(context).absolutePath,
                ),
        )
        if (server != null) {
            sendStart(request)
            sendSurfaceIfReady()
        } else if (!bound) {
            bound =
                context.bindService(
                    Intent(context, WaylandServerService::class.java),
                    connection,
                    Context.BIND_AUTO_CREATE,
                )
            check(bound) { "Android rejected the embedded Wayland service binding" }
        }
        return runtimeDirectory
    }

    private fun sendMessage(
        what: Int,
        populate: Bundle.() -> Unit,
    ) {
        val target = server ?: return
        runCatching {
            target.send(
                Message.obtain(null, what).apply {
                    arg1 = WaylandServerProtocol.VERSION
                    data = Bundle().apply(populate)
                },
            )
        }
    }

    fun pointerMotion(dx: Double, dy: Double) {
        sendMessage(WaylandServerProtocol.MESSAGE_POINTER_MOTION) {
            putDouble(WaylandServerProtocol.KEY_DELTA_X, dx)
            putDouble(WaylandServerProtocol.KEY_DELTA_Y, dy)
        }
    }

    fun pointerMotionAbsolute(x: Double, y: Double) {
        sendMessage(WaylandServerProtocol.MESSAGE_POINTER_MOTION_ABSOLUTE) {
            putDouble(WaylandServerProtocol.KEY_X, x)
            putDouble(WaylandServerProtocol.KEY_Y, y)
        }
    }

    fun pointerAxis(
        dx: Double,
        dy: Double,
        source: Int,
        discreteX: Boolean,
        stepsX: Int,
        discreteY: Boolean,
        stepsY: Int,
    ) {
        sendMessage(WaylandServerProtocol.MESSAGE_POINTER_AXIS) {
            putDouble(WaylandServerProtocol.KEY_AXIS_X, dx)
            putDouble(WaylandServerProtocol.KEY_AXIS_Y, dy)
            putInt(WaylandServerProtocol.KEY_SOURCE, source)
            putBoolean(WaylandServerProtocol.KEY_DISCRETE_X, discreteX)
            putInt(WaylandServerProtocol.KEY_STEPS_X, stepsX)
            putBoolean(WaylandServerProtocol.KEY_DISCRETE_Y, discreteY)
            putInt(WaylandServerProtocol.KEY_STEPS_Y, stepsY)
        }
    }

    fun pointerButton(button: Int, pressed: Boolean) {
        sendMessage(WaylandServerProtocol.MESSAGE_POINTER_BUTTON) {
            putInt(WaylandServerProtocol.KEY_BUTTON, button)
            putBoolean(WaylandServerProtocol.KEY_PRESSED, pressed)
        }
    }

    fun key(keycode: Int, pressed: Boolean) {
        sendMessage(WaylandServerProtocol.MESSAGE_KEY) {
            putInt(WaylandServerProtocol.KEY_KEYCODE, keycode)
            putBoolean(WaylandServerProtocol.KEY_PRESSED, pressed)
        }
    }

    fun touchDown(x: Double, y: Double, pointerId: Int) {
        sendMessage(WaylandServerProtocol.MESSAGE_TOUCH_DOWN) {
            putDouble(WaylandServerProtocol.KEY_X, x)
            putDouble(WaylandServerProtocol.KEY_Y, y)
            putInt(WaylandServerProtocol.KEY_POINTER_ID, pointerId)
        }
    }

    fun touchMotion(x: Double, y: Double, pointerId: Int) {
        sendMessage(WaylandServerProtocol.MESSAGE_TOUCH_MOTION) {
            putDouble(WaylandServerProtocol.KEY_X, x)
            putDouble(WaylandServerProtocol.KEY_Y, y)
            putInt(WaylandServerProtocol.KEY_POINTER_ID, pointerId)
        }
    }

    fun touchUp(pointerId: Int) {
        sendMessage(WaylandServerProtocol.MESSAGE_TOUCH_UP) {
            putInt(WaylandServerProtocol.KEY_POINTER_ID, pointerId)
        }
    }

    fun touchFrame() {
        sendMessage(WaylandServerProtocol.MESSAGE_TOUCH_FRAME) {}
    }

    fun touchCancel() {
        sendMessage(WaylandServerProtocol.MESSAGE_TOUCH_CANCEL) {}
    }

    fun gestureSwipeBegin(fingers: Int) {
        sendMessage(WaylandServerProtocol.MESSAGE_GESTURE_SWIPE_BEGIN) {
            putInt(WaylandServerProtocol.KEY_FINGERS, fingers)
        }
    }

    fun gestureSwipeUpdate(dx: Double, dy: Double) {
        sendMessage(WaylandServerProtocol.MESSAGE_GESTURE_SWIPE_UPDATE) {
            putDouble(WaylandServerProtocol.KEY_DELTA_X, dx)
            putDouble(WaylandServerProtocol.KEY_DELTA_Y, dy)
        }
    }

    fun gestureSwipeEnd(cancelled: Boolean) {
        sendMessage(WaylandServerProtocol.MESSAGE_GESTURE_SWIPE_END) {
            putBoolean(WaylandServerProtocol.KEY_CANCELLED, cancelled)
        }
    }

    fun gesturePinchBegin(fingers: Int) {
        sendMessage(WaylandServerProtocol.MESSAGE_GESTURE_PINCH_BEGIN) {
            putInt(WaylandServerProtocol.KEY_FINGERS, fingers)
        }
    }

    fun gesturePinchUpdate(dx: Double, dy: Double, scale: Double, rotation: Double) {
        sendMessage(WaylandServerProtocol.MESSAGE_GESTURE_PINCH_UPDATE) {
            putDouble(WaylandServerProtocol.KEY_DELTA_X, dx)
            putDouble(WaylandServerProtocol.KEY_DELTA_Y, dy)
            putDouble(WaylandServerProtocol.KEY_SCALE, scale)
            putDouble(WaylandServerProtocol.KEY_ROTATION, rotation)
        }
    }

    fun gesturePinchEnd(cancelled: Boolean) {
        sendMessage(WaylandServerProtocol.MESSAGE_GESTURE_PINCH_END) {
            putBoolean(WaylandServerProtocol.KEY_CANCELLED, cancelled)
        }
    }

    fun gestureHoldBegin(fingers: Int) {
        sendMessage(WaylandServerProtocol.MESSAGE_GESTURE_HOLD_BEGIN) {
            putInt(WaylandServerProtocol.KEY_FINGERS, fingers)
        }
    }

    fun gestureHoldEnd(cancelled: Boolean) {
        sendMessage(WaylandServerProtocol.MESSAGE_GESTURE_HOLD_END) {
            putBoolean(WaylandServerProtocol.KEY_CANCELLED, cancelled)
        }
    }

    fun textCommit(text: String) {
        sendMessage(WaylandServerProtocol.MESSAGE_TEXT_COMMIT) {
            putString(WaylandServerProtocol.KEY_TEXT, text)
        }
    }

    fun textPreedit(text: String, cursorBytes: Int) {
        sendMessage(WaylandServerProtocol.MESSAGE_TEXT_PREEDIT) {
            putString(WaylandServerProtocol.KEY_TEXT, text)
            putInt(WaylandServerProtocol.KEY_CURSOR_BYTES, cursorBytes)
        }
    }

    fun textDelete(beforeLength: Int, afterLength: Int) {
        sendMessage(WaylandServerProtocol.MESSAGE_TEXT_DELETE) {
            putInt(WaylandServerProtocol.KEY_BEFORE_LENGTH, beforeLength)
            putInt(WaylandServerProtocol.KEY_AFTER_LENGTH, afterLength)
        }
    }

    fun textAction(action: Int) {
        sendMessage(WaylandServerProtocol.MESSAGE_TEXT_ACTION) {
            putInt(WaylandServerProtocol.KEY_ACTION, action)
        }
    }

    fun setClipboardContent(
        plain: String?,
        html: String?,
        uriList: String?,
        imagePath: String?,
        imageMime: String?,
        fallbackImagePath: String? = null,
        fallbackImageMime: String? = null,
    ) {
        sendMessage(WaylandServerProtocol.MESSAGE_CLIPBOARD_SET) {
            putString(WaylandServerProtocol.KEY_TEXT, plain)
            putString(WaylandServerProtocol.KEY_HTML, html)
            putString(WaylandServerProtocol.KEY_URI_LIST, uriList)
            putString(WaylandServerProtocol.KEY_IMAGE_PATH, imagePath)
            putString(WaylandServerProtocol.KEY_IMAGE_MIME, imageMime)
            putString(WaylandServerProtocol.KEY_FALLBACK_IMAGE_PATH, fallbackImagePath)
            putString(WaylandServerProtocol.KEY_FALLBACK_IMAGE_MIME, fallbackImageMime)
        }
    }

    fun dragBegin(
        mimeTypes: String,
        x: Double,
        y: Double,
    ) {
        sendMessage(WaylandServerProtocol.MESSAGE_DRAG_BEGIN) {
            putString(WaylandServerProtocol.KEY_DRAG_MIMES, mimeTypes)
            putDouble(WaylandServerProtocol.KEY_X, x)
            putDouble(WaylandServerProtocol.KEY_Y, y)
        }
    }

    fun dragMove(
        x: Double,
        y: Double,
    ) {
        sendMessage(WaylandServerProtocol.MESSAGE_DRAG_MOVE) {
            putDouble(WaylandServerProtocol.KEY_X, x)
            putDouble(WaylandServerProtocol.KEY_Y, y)
        }
    }

    fun dragDrop(
        x: Double,
        y: Double,
        plain: String?,
        html: String?,
        uriList: String?,
        imagePath: String?,
        imageMime: String?,
        fallbackImagePath: String?,
        fallbackImageMime: String?,
    ) {
        sendMessage(WaylandServerProtocol.MESSAGE_DRAG_DROP) {
            putDouble(WaylandServerProtocol.KEY_X, x)
            putDouble(WaylandServerProtocol.KEY_Y, y)
            putString(WaylandServerProtocol.KEY_TEXT, plain)
            putString(WaylandServerProtocol.KEY_HTML, html)
            putString(WaylandServerProtocol.KEY_URI_LIST, uriList)
            putString(WaylandServerProtocol.KEY_IMAGE_PATH, imagePath)
            putString(WaylandServerProtocol.KEY_IMAGE_MIME, imageMime)
            putString(WaylandServerProtocol.KEY_FALLBACK_IMAGE_PATH, fallbackImagePath)
            putString(WaylandServerProtocol.KEY_FALLBACK_IMAGE_MIME, fallbackImageMime)
        }
    }

    fun dragCancel() {
        sendMessage(WaylandServerProtocol.MESSAGE_DRAG_CANCEL) {}
    }

    fun updateSurface(
        surface: Surface?,
        width: Int,
        height: Int,
    ) {
        val sameSurface = surface != null && pendingSurface === surface
        pendingWidth = width
        pendingHeight = height
        if (sameSurface) {
            sendGeometryIfReady()
            return
        }
        pendingSurface = surface
        sendSurfaceIfReady()
    }

    fun resizeSurface(width: Int, height: Int) {
        pendingWidth = width
        pendingHeight = height
        sendGeometryIfReady()
    }

    fun configureOutput(scale: Int, densityDpi: Int, transform: Int = 0) {
        val normalizedScale = WaylandOutputScale.normalizeScale(scale)
        val normalizedDensity = WaylandOutputScale.normalizeDensityDpi(densityDpi)
        val normalizedTransform = transform.coerceIn(0, 3)
        pendingOutputScale = normalizedScale
        pendingOutputDensityDpi = normalizedDensity
        pendingOutputTransform = normalizedTransform
        if (server == null || pendingStart == null) return
        sendMessage(WaylandServerProtocol.MESSAGE_OUTPUT_CONFIG) {
            putInt(WaylandServerProtocol.KEY_OUTPUT_SCALE, normalizedScale)
            putInt(WaylandServerProtocol.KEY_DENSITY_DPI, normalizedDensity)
            putInt(WaylandServerProtocol.KEY_OUTPUT_TRANSFORM, normalizedTransform)
        }
    }

    private fun sendGeometryIfReady() {
        if (server == null || pendingStart == null) return
        sendMessage(WaylandServerProtocol.MESSAGE_GEOMETRY) {
            putInt(WaylandServerProtocol.KEY_WIDTH, pendingWidth)
            putInt(WaylandServerProtocol.KEY_HEIGHT, pendingHeight)
        }
    }

    fun stop(bootId: String?) {
        stoppingForBootId = bootId
        server?.let { target ->
            runCatching {
                target.send(
                    Message.obtain(null, WaylandServerProtocol.MESSAGE_STOP).apply {
                        arg1 = WaylandServerProtocol.VERSION
                        replyTo = replyMessenger
                        data =
                            Bundle().apply {
                                putString(WaylandServerProtocol.KEY_BOOT_ID, bootId)
                            }
                    },
                )
            }
        }
        if (bound) {
            runCatching { context.unbindService(connection) }
            bound = false
        }
        server = null
        pendingStart = null
        ready = false
        readyRuntimeDirectory = null
        pendingSurface = null
        pendingWidth = 0
        pendingHeight = 0
        val callbacks = readyCallbacks.toList()
        readyCallbacks.clear()
        callbacks.forEach { it(null) }
    }

    fun whenReady(callback: (File?) -> Unit) {
        if (ready) {
            val directory = readyRuntimeDirectory?.takeIf { it.isDirectory }
            callback(directory)
            return
        }
        val detail = failureDetail
        if (detail != null && server == null) {
            callback(null)
            return
        }
        readyCallbacks += callback
    }

    fun activeRuntimeDirectory(): File? =
        readyRuntimeDirectory?.takeIf { ready && it.isDirectory }

    private fun sendStart(request: StartRequest) {
        val target = server ?: return
        runCatching {
            target.send(
                Message.obtain(null, WaylandServerProtocol.MESSAGE_START).apply {
                    arg1 = WaylandServerProtocol.VERSION
                    replyTo = replyMessenger
                    data =
                        Bundle().apply {
                            putString(
                                WaylandServerProtocol.KEY_RUNTIME_DIRECTORY,
                                request.runtimeDirectory.absolutePath,
                            )
                            putString(
                                WaylandServerProtocol.KEY_XKB_ROOT,
                                request.xkbRoot.absolutePath,
                            )
                            putString(WaylandServerProtocol.KEY_BOOT_ID, request.bootId)
                            putInt(WaylandServerProtocol.KEY_WIDTH, request.width)
                            putInt(WaylandServerProtocol.KEY_HEIGHT, request.height)
                            putInt(WaylandServerProtocol.KEY_REFRESH, 60_000)
                            putInt(WaylandServerProtocol.KEY_OUTPUT_SCALE, pendingOutputScale)
                            putInt(WaylandServerProtocol.KEY_DENSITY_DPI, pendingOutputDensityDpi)
                            putInt(WaylandServerProtocol.KEY_OUTPUT_TRANSFORM, pendingOutputTransform)
                        }
                },
            )
        }.onFailure { fail("Could not request Wayland display start", error = it) }
    }

    private fun sendSurfaceIfReady() {
        val target = server ?: return
        if (pendingStart == null) return
        runCatching {
            target.send(
                Message.obtain(null, WaylandServerProtocol.MESSAGE_SURFACE).apply {
                    arg1 = WaylandServerProtocol.VERSION
                    data =
                        Bundle().apply {
                            putParcelable(WaylandServerProtocol.KEY_SURFACE, pendingSurface)
                            putInt(WaylandServerProtocol.KEY_WIDTH, pendingWidth)
                            putInt(WaylandServerProtocol.KEY_HEIGHT, pendingHeight)
                        }
                },
            )
        }.onFailure { fail("Could not update Wayland surface", error = it) }
    }

    private fun recordEvent(data: Bundle) {
        val listener = eventListener ?: return
        when (data.getString(WaylandServerProtocol.KEY_EVENT_TYPE)) {
            WaylandServerProtocol.EVENT_TEXT_INPUT_STATE -> {
                listener.onTextInputState(
                    enabled = data.getBoolean(WaylandServerProtocol.KEY_ENABLED, false),
                    contentHint = data.getInt(WaylandServerProtocol.KEY_CONTENT_HINT, 0),
                    contentPurpose = data.getInt(WaylandServerProtocol.KEY_CONTENT_PURPOSE, 0),
                    availableActions = data.getInt(WaylandServerProtocol.KEY_AVAILABLE_ACTIONS, 0),
                    surroundingText =
                        data.getString(WaylandServerProtocol.KEY_SURROUNDING_TEXT).orEmpty(),
                    cursor = data.getInt(WaylandServerProtocol.KEY_CURSOR, 0),
                    anchor = data.getInt(WaylandServerProtocol.KEY_ANCHOR, 0),
                    cursorX = data.getInt(WaylandServerProtocol.KEY_CURSOR_X, 0),
                    cursorY = data.getInt(WaylandServerProtocol.KEY_CURSOR_Y, 0),
                    cursorWidth = data.getInt(WaylandServerProtocol.KEY_CURSOR_WIDTH, 0),
                    cursorHeight = data.getInt(WaylandServerProtocol.KEY_CURSOR_HEIGHT, 0),
                )
            }
            WaylandServerProtocol.EVENT_TEXT_INPUT_PANEL -> {
                listener.onTextInputPanel(data.getBoolean(WaylandServerProtocol.KEY_SHOW))
            }
            WaylandServerProtocol.EVENT_CLIPBOARD_CONTENT -> {
                listener.onGuestClipboardContent(
                    plain = data.getString(WaylandServerProtocol.KEY_TEXT),
                    html = data.getString(WaylandServerProtocol.KEY_HTML),
                    uriList = data.getString(WaylandServerProtocol.KEY_URI_LIST),
                    imagePath = data.getString(WaylandServerProtocol.KEY_IMAGE_PATH),
                    imageMime = data.getString(WaylandServerProtocol.KEY_IMAGE_MIME),
                )
            }
            WaylandServerProtocol.EVENT_DRAG_CONTENT -> {
                listener.onGuestDragContent(
                    plain = data.getString(WaylandServerProtocol.KEY_TEXT),
                    html = data.getString(WaylandServerProtocol.KEY_HTML),
                    uriList = data.getString(WaylandServerProtocol.KEY_URI_LIST),
                    imagePath = data.getString(WaylandServerProtocol.KEY_IMAGE_PATH),
                    imageMime = data.getString(WaylandServerProtocol.KEY_IMAGE_MIME),
                )
            }
            WaylandServerProtocol.EVENT_CURSOR_VISIBLE -> {
                listener.onPointerCursorVisible(data.getBoolean(WaylandServerProtocol.KEY_VISIBLE))
            }
            WaylandServerProtocol.EVENT_CURSOR_SHAPE -> {
                listener.onPointerCursorShape(data.getInt(WaylandServerProtocol.KEY_SHAPE))
            }
        }
    }

    private fun recordStatus(data: Bundle) {
        val state = data.getString(WaylandServerProtocol.KEY_STATE).orEmpty()
        val detail = data.getString(WaylandServerProtocol.KEY_DETAIL).orEmpty()
        val socketPath = data.getString(WaylandServerProtocol.KEY_SOCKET_PATH)
        when (state) {
            WaylandServerProtocol.STATE_STARTING -> {
                failureDetail = null
                ready = false
            }
            WaylandServerProtocol.STATE_READY -> {
                val socket = socketPath?.let(::File)
                val directory =
                    socket?.parentFile?.takeIf { it.isDirectory }
                        ?: WaylandRuntimePaths.runtimeDirectory(context)
                ready = true
                readyRuntimeDirectory = directory
                failureDetail = null
                journal.append(
                    component = "wayland",
                    severity = "info",
                    event = "server_ready",
                    message = detail.ifBlank { "Wayland display is ready" },
                    bootId = pendingStart?.bootId,
                    fields =
                        mapOf(
                            "socket" to (socketPath ?: WaylandRuntimePaths.displaySocket(context).absolutePath),
                        ),
                )
                val callbacks = readyCallbacks.toList()
                readyCallbacks.clear()
                callbacks.forEach { it(directory) }
            }
            WaylandServerProtocol.STATE_FAILED -> fail(detail.ifBlank { "Wayland display failed" })
            WaylandServerProtocol.STATE_STOPPING -> {
                ready = false
                readyRuntimeDirectory = null
            }
        }
    }

    private fun fail(
        detail: String,
        error: Throwable? = null,
    ) {
        failureDetail = detail
        ready = false
        readyRuntimeDirectory = null
        journal.append(
            component = "wayland",
            severity = "error",
            event = "server_failed",
            message = detail,
            bootId = pendingStart?.bootId,
            fields =
                error?.let { mapOf("exception" to it.javaClass.name) }
                    ?: emptyMap(),
        )
        val callbacks = readyCallbacks.toList()
        readyCallbacks.clear()
        mainHandler.post { callbacks.forEach { it(null) } }
    }

    private companion object {
        const val TAG = "uDroid-WaylandController"
    }

    private data class StartRequest(
        val runtimeDirectory: File,
        val xkbRoot: File,
        val width: Int,
        val height: Int,
        val bootId: String,
    )
}
