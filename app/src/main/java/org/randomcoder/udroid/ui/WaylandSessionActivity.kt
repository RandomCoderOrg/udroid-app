package org.randomcoder.udroid.ui

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import org.randomcoder.udroid.BuildConfig
import org.randomcoder.udroid.linuxapps.DesktopApplicationScanner
import org.randomcoder.udroid.linuxapps.LinuxApplication
import org.randomcoder.udroid.runtime.InstalledRootfsResolver
import org.randomcoder.udroid.runtime.RuntimeSupervisorService
import org.randomcoder.udroid.wayland.WaylandDisplayView
import org.randomcoder.udroid.wayland.WaylandDragMime
import org.randomcoder.udroid.wayland.WaylandEventListener
import org.randomcoder.udroid.wayland.WaylandOutputMode
import org.randomcoder.udroid.wayland.WaylandOutputModeStore
import org.randomcoder.udroid.wayland.WaylandOutputScale
import org.randomcoder.udroid.wayland.WaylandRuntimePaths
import java.io.File

class WaylandSessionActivity : ComponentActivity(), WaylandEventListener {
    private lateinit var displayView: WaylandDisplayView
    private lateinit var statusView: TextView
    private lateinit var modeButton: Button
    private lateinit var appsButton: Button
    private lateinit var keysButton: Button
    private lateinit var moreButton: Button
    private lateinit var cursorView: WaylandCursorOverlayView
    private var cursorSize = 0
    private lateinit var clipboardManager: ClipboardManager
    private var runtimeService: RuntimeSupervisorService? = null
    private var bound = false
    private var rootfsName = ""
    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var outputDensityDpi = 0
    private var outputScale = 1
    private var outputFractionalScale = 1.0
    private var outputTransform = 0
    private var outputMode = WaylandOutputMode.DESKTOP
    private val outputModeStore by lazy { WaylandOutputModeStore(this) }
    private var startRequested = false
    private var waylandReady = false
    private var pendingApplication: LinuxApplication? = null
    private var dragMimeList: String? = null
    private var dragDropped = false
    private var lastClipboardSignature: Int? = null
    private var suppressClipboardUntil = 0L
    private var applicationsLoading = false
    private var probeReceiver: BroadcastReceiver? = null

    private var pointerOverlayX = 0.0
    private var pointerOverlayY = 0.0
    private var pointerPositionVisible = false
    private var clientCursorVisible = false
    private var cursorShape = 1

    private val clipboardListener =
        ClipboardManager.OnPrimaryClipChangedListener { onAndroidClipboardChanged() }

    private val displayListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    updateOutputConfig(resources.configuration)
                }
            }
        }

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val service = (binder as? RuntimeSupervisorService.RuntimeBinder)?.service()
                runtimeService = service
                service?.setWaylandEventListener(this@WaylandSessionActivity)
                service?.configureWaylandOutput(
                    outputScale,
                    outputDensityDpi,
                    outputTransform,
                )
                if (surface != null && surfaceWidth > 0 && surfaceHeight > 0) {
                    service?.updateWaylandSurface(surface, surfaceWidth, surfaceHeight)
                    ensureStarted()
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                runtimeService = null
                waylandReady = false
                if (::appsButton.isInitialized) appsButton.isEnabled = false
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        outputMode = outputModeStore.load()
        updateOutputConfig(resources.configuration)
        rootfsName = intent.getStringExtra(EXTRA_ROOTFS_NAME).orEmpty()
        if (rootfsName.isBlank()) {
            finish()
            return
        }
        pendingApplication = applicationFromIntent(intent)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        if (BuildConfig.DEBUG) registerProbeReceiver()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finish()
                }
            },
        )
        cursorSize = dp(28)
        val container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        displayView = WaylandDisplayView(this)
        container.addView(
            displayView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        cursorView =
            WaylandCursorOverlayView(this).apply {
                visibility = View.GONE
                elevation = dp(4).toFloat()
            }
        container.addView(cursorView, FrameLayout.LayoutParams(cursorSize, cursorSize))
        val header =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.argb(150, 0, 0, 0))
                setPadding(dp(10), dp(6), dp(6), dp(6))
            }
        statusView =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                text = "Preparing Wayland preview for $rootfsName…"
            }
        modeButton =
            Button(this).apply {
                isAllCaps = false
                text = "Touch"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(6), dp(3), dp(6), dp(3))
                setOnClickListener { cycleTouchMode() }
            }
        appsButton =
            Button(this).apply {
                isAllCaps = false
                text = "Apps"
                isEnabled = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(6), dp(3), dp(6), dp(3))
                setOnClickListener { showWaylandApps() }
            }
        keysButton =
            Button(this).apply {
                isAllCaps = false
                text = "Keys"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(6), dp(3), dp(6), dp(3))
                setOnClickListener {
                    displayView.toggleSoftKeyboard()
                    displayView.requestFocus()
                }
            }
        header.addView(
            statusView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(
            modeButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        header.addView(
            appsButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        moreButton =
            Button(this).apply {
                isAllCaps = false
                text = "More"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(6), dp(3), dp(6), dp(3))
                setOnClickListener { showSessionMenu() }
            }
        header.addView(
            keysButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        header.addView(
            moreButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        container.addView(
            header,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ),
        )
        setContentView(container)
        displayView.requestFocus()
        displayView.setListener(
            object : WaylandDisplayView.Listener {
                override fun onWaylandSurfaceChanged(
                    updatedSurface: Surface,
                    width: Int,
                    height: Int,
                ) {
                    val sameSurface = updatedSurface === surface
                    surface = updatedSurface
                    surfaceWidth = width
                    surfaceHeight = height
                    if (sameSurface) {
                        runtimeService?.resizeWaylandSurface(width, height)
                    } else {
                        runtimeService?.updateWaylandSurface(updatedSurface, width, height)
                    }
                    ensureStarted()
                    if (waylandReady) updateStatusText()
                }

                override fun onWaylandSurfaceDestroyed() {
                    surface = null
                    displayView.onSurfaceDetached()
                    pointerPositionVisible = false
                    updateCursorOverlay()
                    runtimeService?.updateWaylandSurface(null, 0, 0)
                }

                override fun onWaylandPointerMotion(dx: Double, dy: Double) {
                    runtimeService?.waylandPointerMotion(dx, dy)
                }

                override fun onWaylandPointerMotionAbsolute(x: Double, y: Double) {
                    runtimeService?.waylandPointerMotionAbsolute(x, y)
                }

                override fun onWaylandPointerAxis(
                    dx: Double,
                    dy: Double,
                    source: Int,
                    discreteX: Boolean,
                    stepsX: Int,
                    discreteY: Boolean,
                    stepsY: Int,
                ) {
                    runtimeService?.waylandPointerAxis(
                        dx,
                        dy,
                        source,
                        discreteX,
                        stepsX,
                        discreteY,
                        stepsY,
                    )
                }

                override fun onWaylandPointerButton(button: Int, pressed: Boolean) {
                    runtimeService?.waylandPointerButton(button, pressed)
                }

                override fun onWaylandKey(keycode: Int, pressed: Boolean) {
                    runtimeService?.waylandKey(keycode, pressed)
                }

                override fun onWaylandPointerPosition(x: Double, y: Double, visible: Boolean) {
                    pointerOverlayX = x
                    pointerOverlayY = y
                    pointerPositionVisible = visible
                    updateCursorOverlay()
                }

                override fun onWaylandTouchDown(x: Double, y: Double, pointerId: Int) {
                    runtimeService?.waylandTouchDown(x, y, pointerId)
                }

                override fun onWaylandTouchMotion(x: Double, y: Double, pointerId: Int) {
                    runtimeService?.waylandTouchMotion(x, y, pointerId)
                }

                override fun onWaylandTouchUp(pointerId: Int) {
                    runtimeService?.waylandTouchUp(pointerId)
                }

                override fun onWaylandTouchFrame() {
                    runtimeService?.waylandTouchFrame()
                }

                override fun onWaylandTouchCancel() {
                    runtimeService?.waylandTouchCancel()
                }

                override fun onWaylandGestureSwipeBegin(fingers: Int) {
                    runtimeService?.waylandGestureSwipeBegin(fingers)
                }

                override fun onWaylandGestureSwipeUpdate(dx: Double, dy: Double) {
                    runtimeService?.waylandGestureSwipeUpdate(dx, dy)
                }

                override fun onWaylandGestureSwipeEnd(cancelled: Boolean) {
                    runtimeService?.waylandGestureSwipeEnd(cancelled)
                }

                override fun onWaylandGesturePinchBegin(fingers: Int) {
                    runtimeService?.waylandGesturePinchBegin(fingers)
                }

                override fun onWaylandGesturePinchUpdate(
                    dx: Double,
                    dy: Double,
                    scale: Double,
                    rotation: Double,
                ) {
                    runtimeService?.waylandGesturePinchUpdate(dx, dy, scale, rotation)
                }

                override fun onWaylandGesturePinchEnd(cancelled: Boolean) {
                    runtimeService?.waylandGesturePinchEnd(cancelled)
                }

                override fun onWaylandGestureHoldBegin(fingers: Int) {
                    runtimeService?.waylandGestureHoldBegin(fingers)
                }

                override fun onWaylandGestureHoldEnd(cancelled: Boolean) {
                    runtimeService?.waylandGestureHoldEnd(cancelled)
                }

                override fun onWaylandTextCommit(text: String) {
                    runtimeService?.waylandTextCommit(text)
                }

                override fun onWaylandTextPreedit(text: String, cursorBytes: Int) {
                    runtimeService?.waylandTextPreedit(text, cursorBytes)
                }

                override fun onWaylandTextDelete(beforeBytes: Int, afterBytes: Int) {
                    runtimeService?.waylandTextDelete(beforeBytes, afterBytes)
                }

                override fun onWaylandTextAction(action: Int) {
                    runtimeService?.waylandTextAction(action)
                }

                override fun onWaylandImeContent(
                    imagePath: String,
                    imageMime: String,
                    fallbackImagePath: String?,
                    fallbackImageMime: String?,
                ) {
                    val service = runtimeService ?: return
                    clearSharedClipboardMedia()
                    val staged =
                        stageMedia(
                            baseName = "ime",
                            sourcePath = imagePath,
                            mime = imageMime,
                            fallbackSourcePath = fallbackImagePath,
                            fallbackMime = fallbackImageMime,
                        )
                    if (staged != null) {
                        service.waylandSetClipboardContent(
                            null,
                            null,
                            staged.guestFileUri + "\r\n",
                            staged.imagePath,
                            staged.imageMime,
                            staged.fallbackImagePath,
                            staged.fallbackImageMime,
                        )
                    } else {
                        service.waylandSetClipboardContent(
                            null,
                            null,
                            null,
                            imagePath,
                            imageMime,
                            fallbackImagePath,
                            fallbackImageMime,
                        )
                    }
                    service.waylandKey(29, true)
                    service.waylandKey(47, true)
                    service.waylandKey(47, false)
                    service.waylandKey(29, false)
                }

                override fun onWaylandDragStarted(description: ClipDescription): Boolean {
                    if (!waylandReady) return false
                    val offered =
                        (0 until description.mimeTypeCount)
                            .mapNotNull { description.getMimeType(it) }
                            .distinct()
                    val mimes = WaylandDragMime.advertisedMimes(offered)
                    dragMimeList = mimes.joinToString("\n")
                    dragDropped = false
                    return true
                }

                override fun onWaylandDragEntered(x: Double, y: Double) {
                    val mimes = dragMimeList ?: return
                    runtimeService?.waylandDragBegin(mimes, x, y)
                }

                override fun onWaylandDragLocation(x: Double, y: Double) {
                    runtimeService?.waylandDragMove(x, y)
                }

                override fun onWaylandDragDrop(x: Double, y: Double, clipData: ClipData) {
                    val payload =
                        runCatching { buildDragPayload(clipData) }.getOrNull()
                    if (payload == null) {
                        runtimeService?.waylandDragCancel()
                        return
                    }
                    dragDropped = true
                    runtimeService?.waylandDragDrop(
                        x,
                        y,
                        payload.plain,
                        payload.html,
                        payload.uriList,
                        payload.imagePath,
                        payload.imageMime,
                        payload.fallbackImagePath,
                        payload.fallbackImageMime,
                    )
                }

                override fun onWaylandDragExited() = Unit

                override fun onWaylandDragEnded(successful: Boolean) {
                    if (!dragDropped) runtimeService?.waylandDragCancel()
                    dragMimeList = null
                    dragDropped = false
                }
            },
        )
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
        displayView.onTextInputState(
            enabled,
            contentHint,
            contentPurpose,
            availableActions,
            surroundingText,
            cursor,
            anchor,
            cursorX,
            cursorY,
            cursorWidth,
            cursorHeight,
        )
    }

    override fun onTextInputPanel(show: Boolean) {
        displayView.onTextInputPanel(show)
    }

    override fun onPointerCursorVisible(visible: Boolean) {
        clientCursorVisible = visible
        if (BuildConfig.DEBUG) Log.d(PROBE_LOG_TAG, "cursor_visible=$visible")
        updateCursorOverlay()
    }

    override fun onPointerCursorShape(shape: Int) {
        cursorShape = shape
        if (BuildConfig.DEBUG) Log.d(PROBE_LOG_TAG, "cursor_shape=$shape")
        cursorView.setCursorShape(shape)
        updateCursorOverlay()
    }

    override fun onGuestClipboardContent(
        plain: String?,
        html: String?,
        uriList: String?,
        imagePath: String?,
        imageMime: String?,
    ) {
        var finalImagePath = imagePath
        var finalImageMime = imageMime
        importGuestImageFromUriList(uriList)?.let { (file, mime) ->
            finalImagePath = file.absolutePath
            finalImageMime = mime
        }
        val content = ClipboardContent(plain, html, uriList, finalImagePath, finalImageMime)
        if (content.isEmpty()) return
        val clip = buildClipData(content) ?: return
        lastClipboardSignature = signature(content)
        suppressClipboardUntil = SystemClock.uptimeMillis() + 350L
        runCatching { clipboardManager.setPrimaryClip(clip) }
    }

    override fun onGuestDragContent(
        plain: String?,
        html: String?,
        uriList: String?,
        imagePath: String?,
        imageMime: String?,
    ) {
        if (!waylandReady) return
        val clip = buildGuestDragClipData(plain, html, uriList, imagePath, imageMime) ?: return
        val started = displayView.startGuestDrag(clip)
        if (BuildConfig.DEBUG) {
            Log.d(
                PROBE_LOG_TAG,
                "guest_drag started=$started plain=${plain.orEmpty()}",
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateOutputConfig(newConfig)
    }

    private fun updateOutputConfig(configuration: Configuration) {
        val density =
            configuration.densityDpi.takeIf { it > 0 }
                ?: resources.displayMetrics.densityDpi
        val profile = WaylandOutputScale.profileFor(outputMode, density)
        outputScale = profile.scale
        outputDensityDpi = profile.densityDpi
        outputFractionalScale = profile.fractionalScale
        outputTransform = currentOutputTransform()
        runtimeService?.configureWaylandOutput(
            outputScale,
            outputDensityDpi,
            outputTransform,
        )
    }

    @Suppress("DEPRECATION")
    private fun currentOutputTransform(): Int =
        when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 1
            Surface.ROTATION_180 -> 2
            Surface.ROTATION_270 -> 3
            else -> 0
        }

    private fun syncOutputModeFromStore() {
        val stored = outputModeStore.load()
        if (stored == outputMode) return
        outputMode = stored
        updateOutputConfig(resources.configuration)
        if (waylandReady) updateStatusText()
    }

    private fun outputProfileLabel(): String =
        when (outputMode) {
            WaylandOutputMode.DESKTOP -> "Desktop"
            WaylandOutputMode.MOBILE ->
                "Mobile ${WaylandOutputScale.formatScale(outputFractionalScale)}×"
        }

    override fun onResume() {
        super.onResume()
        syncOutputModeFromStore()
    }

    override fun onStart() {
        super.onStart()
        displayView.requestFocus()
        getSystemService(DisplayManager::class.java)
            .registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        clipboardManager.addPrimaryClipChangedListener(clipboardListener)
        bound =
            bindService(
                Intent(this, RuntimeSupervisorService::class.java),
                connection,
                Context.BIND_AUTO_CREATE,
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            displayView.requestFocus()
            if (waylandReady) onAndroidClipboardChanged()
        }
    }

    override fun onDestroy() {
        probeReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        probeReceiver = null
        super.onDestroy()
    }

    private fun registerProbeReceiver() {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.getStringExtra("op")) {
                        "ime_commit" -> {
                            val text = intent.getStringExtra("text").orEmpty()
                            runtimeService?.waylandTextCommit(text)
                            Log.d(PROBE_LOG_TAG, "probe_ime_commit text=$text")
                        }
                        "ime_preedit" -> {
                            val text = intent.getStringExtra("text").orEmpty()
                            if (text.isEmpty()) {
                                runtimeService?.waylandTextPreedit("", 0)
                            } else {
                                runtimeService?.waylandTextPreedit(
                                    text,
                                    text.toByteArray(Charsets.UTF_8).size,
                                )
                            }
                            Log.d(PROBE_LOG_TAG, "probe_ime_preedit text=$text")
                        }
                        "ime_delete" -> {
                            val before = intent.getIntExtra("before", 0).coerceAtLeast(0)
                            val after = intent.getIntExtra("after", 0).coerceAtLeast(0)
                            runtimeService?.waylandTextDelete(before, after)
                            Log.d(PROBE_LOG_TAG, "probe_ime_delete before=$before after=$after")
                        }
                        "clipboard_set" -> {
                            val text = intent.getStringExtra("text").orEmpty()
                            val clip = ClipData.newPlainText("uDroid Wayland probe", text)
                            runCatching { clipboardManager.setPrimaryClip(clip) }
                            suppressClipboardUntil = 0L
                            lastClipboardSignature = null
                            pushAndroidClipboard()
                            Log.d(PROBE_LOG_TAG, "probe_clipboard_set text=$text")
                        }
                        "clipboard_get" -> {
                            val content = readAndroidClipboardContent()
                            val output =
                                buildString {
                                    append("plain=")
                                    append(content.plain.orEmpty())
                                    append("\nhtml=")
                                    append(content.html.orEmpty())
                                    append("\nuri=")
                                    append(content.uriList.orEmpty())
                                    append("\n")
                                }
                            runCatching {
                                File(cacheDir, PROBE_CLIPBOARD_FILE).writeText(output)
                            }
                            Log.d(PROBE_LOG_TAG, "probe_clipboard_get")
                        }
                        "drag_begin" -> {
                            val mimeTypes = intent.getStringExtra("mime_types").orEmpty()
                            val x = intent.getStringExtra("x")?.toDoubleOrNull() ?: 0.0
                            val y = intent.getStringExtra("y")?.toDoubleOrNull() ?: 0.0
                            runtimeService?.waylandDragBegin(mimeTypes, x, y)
                            Log.d(PROBE_LOG_TAG, "probe_drag_begin x=$x y=$y")
                        }
                        "drag_move" -> {
                            val x = intent.getStringExtra("x")?.toDoubleOrNull() ?: 0.0
                            val y = intent.getStringExtra("y")?.toDoubleOrNull() ?: 0.0
                            runtimeService?.waylandDragMove(x, y)
                            Log.d(PROBE_LOG_TAG, "probe_drag_move x=$x y=$y")
                        }
                        "drag_drop" -> {
                            val x = intent.getStringExtra("x")?.toDoubleOrNull() ?: 0.0
                            val y = intent.getStringExtra("y")?.toDoubleOrNull() ?: 0.0
                            val text = intent.getStringExtra("text").orEmpty()
                            runtimeService?.waylandDragDrop(
                                x,
                                y,
                                text,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                            )
                            Log.d(PROBE_LOG_TAG, "probe_drag_drop x=$x y=$y")
                        }
                        "drag_cancel" -> {
                            runtimeService?.waylandDragCancel()
                            Log.d(PROBE_LOG_TAG, "probe_drag_cancel")
                        }
                        "cancel_android_drag" -> {
                            displayView.cancelDragAndDrop()
                            Log.d(PROBE_LOG_TAG, "probe_cancel_android_drag")
                        }
                        "hide_keyboard" -> {
                            displayView.hideSoftKeyboard()
                            Log.d(PROBE_LOG_TAG, "probe_hide_keyboard")
                        }
                        "output_mode" -> {
                            val mode =
                                WaylandOutputMode.fromStorage(intent.getStringExtra("mode"))
                            runCatching { outputModeStore.save(mode) }
                            outputMode = mode
                            updateOutputConfig(resources.configuration)
                            if (waylandReady) updateStatusText()
                            Log.d(PROBE_LOG_TAG, "probe_output_mode mode=${mode.storageValue}")
                        }
                    }
                }
            }
        val filter = IntentFilter(PROBE_ACTION)
        runCatching {
                ContextCompat.registerReceiver(
                    this,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED,
                )
            }
            .onSuccess { probeReceiver = receiver }
            .onFailure { Log.w(PROBE_LOG_TAG, "Could not register probe receiver", it) }
    }

    override fun onStop() {
        runtimeService?.waylandDragCancel()
        dragMimeList = null
        dragDropped = false
        runtimeService?.setWaylandEventListener(null)
        displayView.hideSoftKeyboard()
        runtimeService?.waylandPointerButton(272, false)
        runtimeService?.updateWaylandSurface(null, 0, 0)
        if (bound) {
            unbindService(connection)
            bound = false
        }
        getSystemService(DisplayManager::class.java)
            .unregisterDisplayListener(displayListener)
        runCatching { clipboardManager.removePrimaryClipChangedListener(clipboardListener) }
        runtimeService = null
        startRequested = false
        waylandReady = false
        if (::appsButton.isInitialized) appsButton.isEnabled = false
        pointerPositionVisible = false
        updateCursorOverlay()
        super.onStop()
    }

    private fun cycleTouchMode() {
        val next =
            when (displayView.touchMode) {
                WaylandDisplayView.TouchMode.DIRECT -> WaylandDisplayView.TouchMode.TRACKPAD
                WaylandDisplayView.TouchMode.TRACKPAD ->
                    WaylandDisplayView.TouchMode.TOUCHSCREEN
                WaylandDisplayView.TouchMode.TOUCHSCREEN ->
                    WaylandDisplayView.TouchMode.DIRECT
            }
        displayView.touchMode = next
        modeButton.text =
            when (next) {
                WaylandDisplayView.TouchMode.DIRECT -> "Touch"
                WaylandDisplayView.TouchMode.TRACKPAD -> "Trackpad"
                WaylandDisplayView.TouchMode.TOUCHSCREEN -> "Screen"
            }
        pointerPositionVisible = next == WaylandDisplayView.TouchMode.TRACKPAD
        updateCursorOverlay()
        displayView.requestFocus()
    }

    private fun updateCursorOverlay() {
        if (!pointerPositionVisible || clientCursorVisible) {
            cursorView.visibility = View.GONE
            return
        }
        cursorView.visibility = View.VISIBLE
        cursorView.setCursorShape(cursorShape)
        cursorView.translationX = (pointerOverlayX - cursorSize / 2.0).toFloat()
        cursorView.translationY = (pointerOverlayY - cursorSize / 2.0).toFloat()
    }

    private fun clipboardDirectory(): File =
        File(cacheDir, WaylandClipboardProvider.DIRECTORY).apply { mkdirs() }

    private fun sharedClipboardDirectory(): File =
        WaylandRuntimePaths.clipboardDirectory(this).apply { mkdirs() }

    private fun clearSharedClipboardMedia() {
        sharedClipboardDirectory().listFiles()?.forEach { runCatching { it.deleteRecursively() } }
    }

    private fun copyFileCapped(source: File, destination: File): Boolean {
        if (!source.isFile) return false
        if (runCatching { source.canonicalPath == destination.canonicalPath }.getOrDefault(false)) {
            return true
        }
        return try {
            source.inputStream().use { input ->
                destination.parentFile?.mkdirs()
                destination.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_CLIPBOARD_BYTES) {
                            throw IllegalStateException("Clipboard media exceeds size cap")
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
            true
        } catch (_: Exception) {
            destination.delete()
            false
        }
    }

    private fun createPngFallback(source: File, destination: File): Boolean {
        val bitmap =
            runCatching { BitmapFactory.decodeFile(source.absolutePath) }.getOrNull()
                ?: return false
        return try {
            destination.parentFile?.mkdirs()
            val saved =
                destination.outputStream().use { output ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                }
            if (!saved) destination.delete()
            saved
        } catch (_: Exception) {
            destination.delete()
            false
        } finally {
            bitmap.recycle()
        }
    }

    private fun stageMedia(
        baseName: String,
        sourcePath: String?,
        mime: String?,
        fallbackSourcePath: String?,
        fallbackMime: String?,
    ): StagedMedia? {
        val source = sourcePath?.let(::File)?.takeIf { it.isFile } ?: return null
        val resolvedMime =
            mime?.takeIf { it.isNotBlank() }
                ?: WaylandClipboardProvider.mimeForName(source.name)
        val directory = sharedClipboardDirectory()
        val extension =
            WaylandClipboardProvider.extensionForMime(resolvedMime).let { extension ->
                if (extension == "bin") {
                    source.extension.takeIf { it.isNotBlank() } ?: "bin"
                } else {
                    extension
                }
            }
        val destination = File(directory, "$baseName.$extension")
        if (!copyFileCapped(source, destination)) return null
        var fallbackFile: File? = null
        var fallbackOutMime: String? = null
        if (!resolvedMime.equals("image/png", ignoreCase = true)) {
            val fallbackDestination = File(directory, "$baseName.png")
            val candidate = fallbackSourcePath?.let(::File)?.takeIf { it.isFile }
            if (candidate != null && copyFileCapped(candidate, fallbackDestination)) {
                fallbackFile = fallbackDestination
                fallbackOutMime = fallbackMime?.takeIf { it.isNotBlank() } ?: "image/png"
            } else if (createPngFallback(destination, fallbackDestination)) {
                fallbackFile = fallbackDestination
                fallbackOutMime = "image/png"
            }
        }
        return StagedMedia(
            imagePath = destination.absolutePath,
            imageMime = resolvedMime,
            fallbackImagePath = fallbackFile?.absolutePath,
            fallbackImageMime = fallbackOutMime,
            guestFileUri =
                "file://${WaylandRuntimePaths.GUEST_CLIPBOARD_DIRECTORY}/${destination.name}",
        )
    }

    private fun existingGuestFile(base: File, relative: String): File? {
        val canonicalBase = runCatching { base.canonicalFile }.getOrNull() ?: return null
        val target = runCatching { File(canonicalBase, relative).canonicalFile }.getOrNull()
            ?: return null
        val basePath = canonicalBase.path
        if (target.path != basePath && !target.path.startsWith(basePath + File.separator)) {
            return null
        }
        if (!target.isFile || target.length() <= 0L || target.length() > MAX_CLIPBOARD_BYTES) {
            return null
        }
        return target
    }

    private fun resolveGuestFileUri(entry: String): File? {
        val uri = runCatching { Uri.parse(entry) }.getOrNull() ?: return null
        if (!uri.scheme.equals("file", ignoreCase = true)) return null
        val path = uri.path ?: return null
        if (!path.startsWith("/")) return null
        val runtimePrefix = WaylandRuntimePaths.GUEST_RUNTIME_DIRECTORY + "/"
        if (path.startsWith(runtimePrefix)) {
            val relative = path.removePrefix(runtimePrefix)
            if (relative.isBlank()) return null
            return existingGuestFile(WaylandRuntimePaths.runtimeDirectory(this), relative)
        }
        val relative = path.removePrefix("/")
        if (relative.isBlank()) return null
        val candidates = mutableListOf<File>()
        runCatching { InstalledRootfsResolver.resolve(this, rootfsName) }
            .getOrNull()
            ?.let(candidates::add)
        File(filesDir, "rootfs").listFiles()?.filter { it.isDirectory }?.forEach { directory ->
            val alreadyIncluded =
                candidates.any { candidate ->
                    runCatching { candidate.canonicalPath == directory.canonicalPath }
                        .getOrDefault(false)
                }
            if (!alreadyIncluded) candidates.add(directory)
        }
        for (base in candidates) {
            existingGuestFile(base, relative)?.let { return it }
        }
        return null
    }

    private fun importGuestImageFromUriList(uriList: String?): Pair<File, String>? {
        if (uriList.isNullOrBlank()) return null
        for (entry in uriList.split(Regex("\\s+"))) {
            if (entry.isBlank() || entry.startsWith("#")) continue
            val file = resolveGuestFileUri(entry) ?: continue
            val mime = WaylandClipboardProvider.mimeForName(file.name)
            if (!mime.startsWith("image/")) continue
            val extension = WaylandClipboardProvider.extensionForMime(mime)
            val destination = File(clipboardDirectory(), "incoming.$extension")
            if (copyFileCapped(file, destination)) return destination to mime
        }
        return null
    }

    private fun clearSharedDragMedia() {
        sharedClipboardDirectory()
            .listFiles()
            ?.filter { it.name.startsWith("drag.") || it.name.startsWith("drag-") }
            ?.forEach { runCatching { it.deleteRecursively() } }
    }

    private fun guestFileUri(name: String): String =
        "file://" + Uri.encode("${WaylandRuntimePaths.GUEST_CLIPBOARD_DIRECTORY}/$name", "/")

    private fun dragFileName(uri: Uri, index: Int, mime: String?): String {
        var displayName: String? = null
        if (uri.scheme.equals("content", ignoreCase = true)) {
            runCatching {
                contentResolver
                    .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (column >= 0) displayName = cursor.getString(column)
                        }
                    }
            }
        }
        if (displayName.isNullOrBlank()) {
            displayName = uri.lastPathSegment?.substringAfterLast('/')
        }
        var name =
            displayName
                .orEmpty()
                .replace(Regex("[^A-Za-z0-9._-]+"), "_")
                .trim('.', '_')
                .take(80)
                .ifBlank { "file" }
        if (!name.contains('.')) {
            val extension = WaylandClipboardProvider.extensionForMime(mime.orEmpty())
            if (extension.isNotBlank() && extension != "bin") name = "$name.$extension"
        }
        return "drag-$index-$name"
    }

    private fun buildDragPayload(clipData: ClipData): DragPayload? {
        clearSharedDragMedia()
        val directory = sharedClipboardDirectory()
        var plain: String? = null
        var html: String? = null
        var imagePath: String? = null
        var imageMime: String? = null
        var fallbackImagePath: String? = null
        var fallbackImageMime: String? = null
        val guestUris = mutableListOf<String>()
        val seenUris = mutableSetOf<String>()
        for (i in 0 until clipData.itemCount) {
            val item = clipData.getItemAt(i)
            if (html.isNullOrEmpty()) {
                item.htmlText?.takeIf { it.isNotEmpty() }?.let { html = it }
            }
            val uri = item.uri
            if (plain.isNullOrEmpty()) {
                val text = item.text?.toString()?.takeIf { it.isNotEmpty() }
                if (text != null && (uri == null || text != uri.toString())) {
                    plain = text
                } else if (uri == null && item.intent == null) {
                    val coerced = runCatching { item.coerceToText(this)?.toString() }.getOrNull()
                    if (!coerced.isNullOrEmpty()) plain = coerced
                }
            }
            if (uri == null) continue
            val mime =
                runCatching { contentResolver.getType(uri) }.getOrNull()?.takeIf { it.isNotBlank() }
            val fileName = dragFileName(uri, i, mime)
            val destination = File(directory, fileName)
            if (!copyUriToFile(uri, destination)) continue
            val guestUri = guestFileUri(fileName)
            if (seenUris.add(guestUri)) guestUris.add(guestUri)
            if (imagePath == null && mime != null && mime.startsWith("image/", ignoreCase = true)) {
                imagePath = destination.absolutePath
                imageMime = mime
                if (!mime.equals("image/png", ignoreCase = true)) {
                    val fallback = File(directory, "drag-$i-fallback.png")
                    if (createPngFallback(destination, fallback)) {
                        fallbackImagePath = fallback.absolutePath
                        fallbackImageMime = "image/png"
                    }
                }
            }
        }
        val uriList = guestUris.takeIf { it.isNotEmpty() }?.joinToString("\r\n")
        if (plain.isNullOrEmpty() &&
            html.isNullOrEmpty() &&
            uriList == null &&
            imagePath == null &&
            fallbackImagePath == null
        ) {
            return null
        }
        return DragPayload(
            plain = plain,
            html = html,
            uriList = uriList,
            imagePath = imagePath,
            imageMime = imageMime,
            fallbackImagePath = fallbackImagePath,
            fallbackImageMime = fallbackImageMime,
        )
    }

    private fun clearGuestDragFiles() {
        clipboardDirectory()
            .listFiles()
            ?.filter { it.name.startsWith("drag-out-") }
            ?.forEach { runCatching { it.deleteRecursively() } }
    }

    private fun buildGuestDragClipData(
        plain: String?,
        html: String?,
        uriList: String?,
        imagePath: String?,
        imageMime: String?,
    ): ClipData? {
        clearGuestDragFiles()
        val stagedUris = mutableListOf<Pair<Uri, String>>()
        val seenUris = mutableSetOf<String>()
        fun addGuestFile(source: File, fallbackMime: String? = null) {
            if (!source.isFile) return
            val safeName =
                source.name
                    .replace(Regex("[^A-Za-z0-9._-]+"), "_")
                    .trim('.', '_')
                    .take(80)
                    .ifBlank { "file" }
            val destinationName = "drag-out-${stagedUris.size}-$safeName"
            val destination = File(clipboardDirectory(), destinationName)
            if (!copyFileCapped(source, destination)) return
            val detectedMime =
                fallbackMime?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                    ?: WaylandClipboardProvider.mimeForName(destinationName)
            val uri = WaylandClipboardProvider.uriFor(this, destinationName)
            if (seenUris.add(uri.toString())) stagedUris.add(uri to detectedMime)
        }
        uriList
            ?.split(Regex("\\s+"))
            ?.filter { it.isNotBlank() && !it.startsWith("#") }
            ?.forEach { entry ->
                resolveGuestFileUri(entry)?.let { addGuestFile(it) }
            }
        if (!imagePath.isNullOrBlank() &&
            stagedUris.none { it.second.startsWith("image/", ignoreCase = true) }
        ) {
            addGuestFile(File(imagePath), imageMime)
        }

        val plainText = plain?.takeIf { it.isNotEmpty() }
        val htmlText = html?.takeIf { it.isNotEmpty() }
        val items = mutableListOf<ClipData.Item>()
        val mimes = mutableListOf<String>()
        var uriStart = 0
        if (plainText != null || htmlText != null) {
            val firstUri = stagedUris.firstOrNull()
            items.add(ClipData.Item(plainText ?: "", htmlText, null, firstUri?.first))
            if (plainText != null) mimes.add(ClipDescription.MIMETYPE_TEXT_PLAIN)
            if (htmlText != null) mimes.add(ClipDescription.MIMETYPE_TEXT_HTML)
            if (firstUri != null) {
                if (firstUri.second.isNotBlank() && !mimes.contains(firstUri.second)) {
                    mimes.add(firstUri.second)
                }
                if (!mimes.contains(ClipDescription.MIMETYPE_TEXT_URILIST)) {
                    mimes.add(ClipDescription.MIMETYPE_TEXT_URILIST)
                }
                uriStart = 1
            }
        }
        for (index in uriStart until stagedUris.size) {
            val (uri, mime) = stagedUris[index]
            items.add(ClipData.Item(uri))
            if (mime.isNotBlank() && !mimes.contains(mime)) mimes.add(mime)
            if (!mimes.contains(ClipDescription.MIMETYPE_TEXT_URILIST)) {
                mimes.add(ClipDescription.MIMETYPE_TEXT_URILIST)
            }
        }
        if (stagedUris.isNotEmpty() && !mimes.contains(ClipDescription.MIMETYPE_TEXT_URILIST)) {
            mimes.add(ClipDescription.MIMETYPE_TEXT_URILIST)
        }
        if (items.isEmpty()) return null
        if (mimes.isEmpty()) mimes.add(ClipDescription.MIMETYPE_TEXT_PLAIN)
        val clip = ClipData(ClipDescription("Wayland", mimes.toTypedArray()), items[0])
        for (index in 1 until items.size) clip.addItem(items[index])
        return clip
    }

    private fun sendClipboardToWayland(content: ClipboardContent) {
        clearSharedClipboardMedia()
        val staged =
            stageMedia(
                baseName = "outgoing",
                sourcePath = content.imagePath,
                mime = content.imageMime,
                fallbackSourcePath = null,
                fallbackMime = null,
            )
        val uris =
            buildList {
                staged?.let { add(it.guestFileUri) }
                content.uriList
                    ?.split(Regex("\\s+"))
                    ?.filter { it.isNotBlank() && !it.startsWith("#") }
                    ?.forEach { add(it) }
            }
        runtimeService?.waylandSetClipboardContent(
            content.plain,
            content.html,
            uris.takeIf { it.isNotEmpty() }?.joinToString("\r\n"),
            staged?.imagePath ?: content.imagePath,
            staged?.imageMime ?: content.imageMime,
            staged?.fallbackImagePath,
            staged?.fallbackImageMime,
        )
    }

    private fun readAndroidClipboardContent(): ClipboardContent {
        val clip = clipboardManager.primaryClip ?: return ClipboardContent(null, null, null, null, null)
        return readClipData(clip, "outgoing")
    }

    private fun readClipData(
        clip: ClipData,
        imagePrefix: String,
    ): ClipboardContent {
        var plain: String? = null
        var html: String? = null
        var imagePath: String? = null
        var imageMime: String? = null
        val uris = mutableListOf<String>()
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            if (html.isNullOrEmpty()) {
                item.htmlText?.takeIf { it.isNotEmpty() }?.let { html = it }
            }
            if (plain.isNullOrEmpty()) {
                val text = item.text?.toString()?.takeIf { it.isNotEmpty() }
                if (text != null) {
                    plain = text
                } else if (item.uri == null && item.intent == null) {
                    val coerced = runCatching { item.coerceToText(this)?.toString() }.getOrNull()
                    if (!coerced.isNullOrEmpty()) plain = coerced
                }
            }
            val uri = item.uri
            if (uri != null) {
                val mime = runCatching { contentResolver.getType(uri) }.getOrNull()
                val imageUri = mime != null && mime.startsWith("image/")
                if (imagePath == null && imageUri) {
                    val extension = WaylandClipboardProvider.extensionForMime(mime)
                    val destination = File(clipboardDirectory(), "$imagePrefix.$extension")
                    if (copyUriToFile(uri, destination)) {
                        imagePath = destination.absolutePath
                        imageMime = mime
                    }
                }
                if (!imageUri) {
                    uris.add(uri.toString())
                }
            }
        }
        val uriList = if (uris.isNotEmpty()) uris.joinToString("\r\n") else null
        return ClipboardContent(
            plain?.takeIf { it.isNotEmpty() },
            html?.takeIf { it.isNotEmpty() },
            uriList,
            imagePath,
            imageMime,
        )
    }

    private fun copyUriToFile(uri: Uri, destination: File): Boolean {
        return runCatching {
            val input = contentResolver.openInputStream(uri) ?: return false
            input.use { stream ->
                destination.parentFile?.mkdirs()
                destination.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_CLIPBOARD_BYTES) return false
                        output.write(buffer, 0, read)
                    }
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun onAndroidClipboardChanged() {
        if (SystemClock.uptimeMillis() < suppressClipboardUntil) return
        val content = readAndroidClipboardContent()
        val currentSignature = signature(content)
        if (currentSignature == lastClipboardSignature) return
        lastClipboardSignature = currentSignature
        if (waylandReady) sendClipboardToWayland(content)
    }

    private fun pushAndroidClipboard() {
        val content = readAndroidClipboardContent()
        lastClipboardSignature = signature(content)
        if (!content.isEmpty()) sendClipboardToWayland(content)
    }

    private fun buildClipData(content: ClipboardContent): ClipData? {
        val items = mutableListOf<ClipData.Item>()
        val mimes = mutableListOf<String>()
        val uris =
            content.uriList
                ?.split(Regex("\\s+"))
                ?.filter { it.isNotBlank() && !it.startsWith("#") }
                ?.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
                ?.filter { it.scheme == "content" }
                .orEmpty()
        val hasText = !content.plain.isNullOrEmpty() || !content.html.isNullOrEmpty()
        val firstUri = uris.firstOrNull()
        if (hasText || firstUri != null) {
            val text = content.plain ?: ""
            val html = content.html?.takeIf { it.isNotEmpty() }
            items.add(ClipData.Item(text, html, null, firstUri))
            if (!content.plain.isNullOrEmpty() || html != null) {
                mimes.add(ClipDescription.MIMETYPE_TEXT_PLAIN)
            }
            if (html != null) mimes.add(ClipDescription.MIMETYPE_TEXT_HTML)
            if (uris.isNotEmpty()) {
                if (!mimes.contains(ClipDescription.MIMETYPE_TEXT_URILIST)) {
                    mimes.add(ClipDescription.MIMETYPE_TEXT_URILIST)
                }
                for (uri in uris.drop(1)) {
                    items.add(ClipData.Item(uri))
                }
            }
        }
        val imagePath = content.imagePath
        if (imagePath != null) {
            val source = File(imagePath)
            if (source.isFile) {
                val directory = clipboardDirectory()
                val destination = File(directory, source.name)
                if (source.canonicalPath != destination.canonicalPath) {
                    runCatching { source.copyTo(destination, overwrite = true) }
                }
                if (destination.isFile) {
                    val imageUri = WaylandClipboardProvider.uriFor(this, destination.name)
                    items.add(ClipData.Item(imageUri))
                    val imageMime =
                        content.imageMime
                            ?: WaylandClipboardProvider.mimeForName(destination.name)
                    if (!mimes.contains(imageMime)) mimes.add(imageMime)
                    if (!mimes.contains(ClipDescription.MIMETYPE_TEXT_URILIST)) {
                        mimes.add(ClipDescription.MIMETYPE_TEXT_URILIST)
                    }
                }
            }
        }
        if (items.isEmpty()) return null
        if (mimes.isEmpty()) mimes.add(ClipDescription.MIMETYPE_TEXT_PLAIN)
        val clip = ClipData(ClipDescription("Wayland", mimes.toTypedArray()), items[0])
        for (i in 1 until items.size) clip.addItem(items[i])
        return clip
    }

    private fun signature(content: ClipboardContent): Int {
        var hash = (content.plain ?: "").hashCode()
        hash = 31 * hash + (content.html ?: "").hashCode()
        hash = 31 * hash + (content.uriList ?: "").hashCode()
        hash = 31 * hash + (content.imageMime ?: "").hashCode()
        val imagePath = content.imagePath
        if (imagePath != null) {
            val file = File(imagePath)
            if (file.isFile) {
                hash = 31 * hash + file.length().toInt()
                hash = 31 * hash + runCatching { file.readBytes().contentHashCode() }.getOrDefault(0)
            }
        }
        return hash
    }

    private fun showWaylandApps() {
        if (!waylandReady || applicationsLoading) return
        val rootfs =
            runCatching { InstalledRootfsResolver.resolve(this, rootfsName) }.getOrNull()
        if (rootfs == null) {
            statusView.text = "Linux system $rootfsName is unavailable"
            return
        }
        applicationsLoading = true
        appsButton.isEnabled = false
        Thread(
                {
                    val result = runCatching { DesktopApplicationScanner().scan(rootfs) }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        applicationsLoading = false
                        appsButton.isEnabled = waylandReady
                        result.fold(
                            onSuccess = { scan -> showWaylandAppPicker(scan.applications, rootfs) },
                            onFailure = { error ->
                                statusView.text =
                                    error.message ?: "Could not scan applications in $rootfsName"
                            },
                        )
                    }
                },
                "wayland-app-scan",
            )
            .start()
    }

    private fun showWaylandAppPicker(
        applications: List<LinuxApplication>,
        rootfs: File,
    ) {
        val entries = applications.toMutableList()
        testClientApplication(rootfs)?.let(entries::add)
        val builder =
            AlertDialog.Builder(this)
                .setNeutralButton("Custom command…") { _, _ -> showWaylandCommandDialog() }
                .setNegativeButton("Cancel", null)
        if (entries.isNotEmpty()) {
            val labels = entries.map { it.name }.toTypedArray()
            builder
                .setTitle("Launch in Wayland")
                .setItems(labels) { _, which -> launchWaylandApplication(entries[which]) }
        } else {
            builder
                .setTitle("Launch in Wayland")
                .setMessage("No .desktop applications were found in $rootfsName.")
        }
        builder.show()
    }

    private fun testClientApplication(rootfs: File): LinuxApplication? {
        val executable =
            listOf("/usr/bin/weston-simple-shm", "/usr/local/bin/weston-simple-shm")
                .firstOrNull { File(rootfs, it.removePrefix("/")).isFile }
                ?: return null
        return LinuxApplication(
            id = "udroid-wayland-test-client",
            name = "Weston test client",
            genericName = null,
            comment = "Embedded Wayland diagnostic SHM client",
            executable = executable,
            arguments = emptyList(),
            iconName = null,
            iconPath = null,
            desktopFilePath = "",
            desktopFileGuestPath = "",
            workingDirectory = "/root",
            categories = emptyList(),
            terminal = false,
        )
    }

    private fun showWaylandCommandDialog() {
        val input =
            EditText(this).apply {
                hint = "Command (run with /bin/sh -c)"
                setSingleLine(false)
            }
        AlertDialog.Builder(this)
            .setTitle("Run Wayland command")
            .setView(input)
            .setPositiveButton("Run") { _, _ ->
                val command = input.text?.toString()?.trim().orEmpty()
                if (command.isNotEmpty()) {
                    launchWaylandApplication(
                        LinuxApplication(
                            id = "udroid-wayland-command",
                            name = "Command",
                            genericName = null,
                            comment = null,
                            executable = "/bin/sh",
                            arguments = listOf("-c", command),
                            iconName = null,
                            iconPath = null,
                            desktopFilePath = "",
                            desktopFileGuestPath = "",
                            workingDirectory = "/root",
                            categories = emptyList(),
                            terminal = false,
                        ),
                    )
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchWaylandApplication(application: LinuxApplication) {
        val service = runtimeService
        if (service == null || !waylandReady) return
        statusView.text = "Launching ${application.name}…"
        service.launchWaylandApplication(rootfsName, application) { result ->
            runOnUiThread {
                result.fold(
                    onSuccess = {
                        updateStatusText()
                        displayView.requestFocus()
                    },
                    onFailure = { error ->
                        statusView.text = error.message ?: "Could not launch ${application.name}"
                    },
                )
            }
        }
    }

    private fun ensureStarted() {
        if (startRequested) return
        val service = runtimeService ?: return
        if (surface == null || surfaceWidth <= 0 || surfaceHeight <= 0) return
        startRequested = true
        val initialApplication = pendingApplication
        service.startWaylandSession(
            rootfsName,
            surfaceWidth,
            surfaceHeight,
            initialApplication,
        ) { result ->
            runOnUiThread {
                result.fold(
                    onSuccess = {
                        waylandReady = true
                        pendingApplication = null
                        appsButton.isEnabled = true
                        updateStatusText()
                        pushAndroidClipboard()
                        displayView.requestFocus()
                    },
                    onFailure = { error ->
                        startRequested = false
                        waylandReady = false
                        appsButton.isEnabled = false
                        statusView.text = error.message ?: "Could not start Wayland preview"
                    },
                )
            }
        }
    }

    private fun updateStatusText() {
        statusView.text = "Wayland · ${surfaceWidth}×${surfaceHeight} · ${outputProfileLabel()}"
    }

    private fun applicationFromIntent(intent: Intent?): LinuxApplication? {
        val executable =
            intent?.getStringExtra(EXTRA_APP_EXECUTABLE)?.takeIf(String::isNotBlank)
                ?: return null
        val arguments =
            intent.getStringArrayExtra(EXTRA_APP_ARGUMENTS)?.toList() ?: emptyList()
        val workingDirectory =
            intent.getStringExtra(EXTRA_APP_WORKING_DIRECTORY)
                ?.takeIf { it.startsWith("/") }
                ?: "/root"
        return LinuxApplication(
            id = intent.getStringExtra(EXTRA_APP_ID)?.takeIf(String::isNotBlank) ?: "wayland-app",
            name = intent.getStringExtra(EXTRA_APP_NAME)?.takeIf(String::isNotBlank) ?: "Wayland app",
            genericName = null,
            comment = null,
            executable = executable,
            arguments = arguments,
            iconName = null,
            iconPath = null,
            desktopFilePath = "",
            desktopFileGuestPath = "",
            workingDirectory = workingDirectory,
            categories = emptyList(),
            terminal = false,
        )
    }

    private fun showSessionMenu() {
        val actions =
            arrayOf(
                "Restart guest app",
                "Close preview (keep session running)",
                "Stop Wayland session",
            )
        AlertDialog.Builder(this)
            .setTitle("Wayland session · ${outputProfileLabel()}")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> restartWaylandGuest()
                    1 -> finish()
                    2 -> stopWaylandSession()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun restartWaylandGuest() {
        val service = runtimeService ?: return
        if (!waylandReady) {
            statusView.text = "Wayland preview is still starting…"
            return
        }
        statusView.text = "Restarting guest app…"
        service.restartWaylandGuest(rootfsName) { result ->
            runOnUiThread {
                result.fold(
                    onSuccess = {
                        updateStatusText()
                        displayView.requestFocus()
                    },
                    onFailure = { error ->
                        statusView.text = error.message ?: "Could not restart the guest app"
                    },
                )
            }
        }
    }

    private fun stopWaylandSession() {
        runtimeService?.stopWaylandSession()
        finish()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value.toFloat(),
                resources.displayMetrics,
            )
            .toInt()

    private data class StagedMedia(
        val imagePath: String,
        val imageMime: String,
        val fallbackImagePath: String?,
        val fallbackImageMime: String?,
        val guestFileUri: String,
    )

    private data class DragPayload(
        val plain: String?,
        val html: String?,
        val uriList: String?,
        val imagePath: String?,
        val imageMime: String?,
        val fallbackImagePath: String?,
        val fallbackImageMime: String?,
    )

    private data class ClipboardContent(
        val plain: String?,
        val html: String?,
        val uriList: String?,
        val imagePath: String?,
        val imageMime: String?,
    ) {
        fun isEmpty(): Boolean =
            plain.isNullOrEmpty() &&
                html.isNullOrEmpty() &&
                uriList.isNullOrEmpty() &&
                imagePath.isNullOrEmpty()
    }

    companion object {
        const val EXTRA_ROOTFS_NAME = "rootfs-name"
        const val EXTRA_APP_ID = "app-id"
        const val EXTRA_APP_NAME = "app-name"
        const val EXTRA_APP_EXECUTABLE = "app-executable"
        const val EXTRA_APP_ARGUMENTS = "app-arguments"
        const val EXTRA_APP_WORKING_DIRECTORY = "app-working-directory"
        private const val MAX_CLIPBOARD_BYTES = 8 * 1024 * 1024
        private const val PROBE_ACTION = "org.randomcoder.udroid.action.WAYLAND_PROBE"
        private const val PROBE_LOG_TAG = "uDroid-WaylandProbe"
        private const val PROBE_CLIPBOARD_FILE = "wayland-probe-clipboard.txt"

        fun intent(
            context: Context,
            rootfsName: String,
            application: LinuxApplication? = null,
        ): Intent =
            Intent(context, WaylandSessionActivity::class.java)
                .putExtra(EXTRA_ROOTFS_NAME, rootfsName)
                .apply {
                    if (application != null) {
                        putExtra(EXTRA_APP_ID, application.id)
                        putExtra(EXTRA_APP_NAME, application.name)
                        putExtra(EXTRA_APP_EXECUTABLE, application.executable)
                        putExtra(EXTRA_APP_ARGUMENTS, application.arguments.toTypedArray())
                        putExtra(EXTRA_APP_WORKING_DIRECTORY, application.workingDirectory)
                    }
                }
    }
}
