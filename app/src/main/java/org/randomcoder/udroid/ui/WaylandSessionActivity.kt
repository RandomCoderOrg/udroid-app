package org.randomcoder.udroid.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import org.randomcoder.udroid.runtime.RuntimeSupervisorService
import org.randomcoder.udroid.wayland.WaylandDisplayView
import org.randomcoder.udroid.wayland.WaylandEventListener

class WaylandSessionActivity : ComponentActivity(), WaylandEventListener {
    private lateinit var displayView: WaylandDisplayView
    private lateinit var statusView: TextView
    private lateinit var modeButton: Button
    private lateinit var cursorView: View
    private var cursorSize = 0
    private lateinit var clipboardManager: ClipboardManager
    private var runtimeService: RuntimeSupervisorService? = null
    private var bound = false
    private var rootfsName = ""
    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var startRequested = false
    private var waylandReady = false
    private var waylandRuntimePath: String = ""
    private var lastClipboardText: String? = null

    private val clipboardListener =
        ClipboardManager.OnPrimaryClipChangedListener { onAndroidClipboardChanged() }

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val service = (binder as? RuntimeSupervisorService.RuntimeBinder)?.service()
                runtimeService = service
                service?.setWaylandEventListener(this@WaylandSessionActivity)
                if (surface != null && surfaceWidth > 0 && surfaceHeight > 0) {
                    service?.updateWaylandSurface(surface, surfaceWidth, surfaceHeight)
                    ensureStarted()
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                runtimeService = null
                waylandReady = false
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rootfsName = intent.getStringExtra(EXTRA_ROOTFS_NAME).orEmpty()
        if (rootfsName.isBlank()) {
            finish()
            return
        }
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finish()
                }
            },
        )
        cursorSize = dp(22)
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
            View(this).apply {
                background =
                    LayerDrawable(
                        arrayOf(
                            GradientDrawable().apply {
                                shape = GradientDrawable.OVAL
                                setColor(Color.TRANSPARENT)
                                setStroke(dp(3).coerceAtLeast(2), Color.argb(170, 0, 0, 0))
                            },
                            GradientDrawable().apply {
                                shape = GradientDrawable.OVAL
                                setColor(Color.TRANSPARENT)
                                setStroke(dp(1).coerceAtLeast(1), Color.argb(220, 255, 255, 255))
                            },
                        ),
                    )
                visibility = View.GONE
                elevation = dp(4).toFloat()
            }
        container.addView(cursorView, FrameLayout.LayoutParams(cursorSize, cursorSize))
        val header =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.argb(150, 0, 0, 0))
                setPadding(dp(12), dp(6), dp(8), dp(6))
            }
        statusView =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                text = "Preparing Wayland preview for $rootfsName…"
            }
        modeButton =
            Button(this).apply {
                isAllCaps = false
                text = "Touch"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener { toggleTouchMode() }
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
                    surface = updatedSurface
                    surfaceWidth = width
                    surfaceHeight = height
                    runtimeService?.updateWaylandSurface(updatedSurface, width, height)
                    ensureStarted()
                    if (waylandReady) updateStatusText()
                }

                override fun onWaylandSurfaceDestroyed() {
                    surface = null
                    displayView.onSurfaceDetached()
                    cursorView.visibility = View.GONE
                    runtimeService?.updateWaylandSurface(null, 0, 0)
                }

                override fun onWaylandPointerMotion(dx: Double, dy: Double) {
                    runtimeService?.waylandPointerMotion(dx, dy)
                }

                override fun onWaylandPointerMotionAbsolute(x: Double, y: Double) {
                    runtimeService?.waylandPointerMotionAbsolute(x, y)
                }

                override fun onWaylandPointerAxis(dx: Double, dy: Double) {
                    runtimeService?.waylandPointerAxis(dx, dy)
                }

                override fun onWaylandPointerButton(button: Int, pressed: Boolean) {
                    runtimeService?.waylandPointerButton(button, pressed)
                }

                override fun onWaylandKey(keycode: Int, pressed: Boolean) {
                    runtimeService?.waylandKey(keycode, pressed)
                }

                override fun onWaylandPointerPosition(x: Double, y: Double, visible: Boolean) {
                    if (!visible) {
                        cursorView.visibility = View.GONE
                        return
                    }
                    cursorView.visibility = View.VISIBLE
                    cursorView.translationX = (x - cursorSize / 2.0).toFloat()
                    cursorView.translationY = (y - cursorSize / 2.0).toFloat()
                }

                override fun onWaylandTextCommit(text: String) {
                    runtimeService?.waylandTextCommit(text)
                }

                override fun onWaylandTextPreedit(text: String) {
                    runtimeService?.waylandTextPreedit(text)
                }

                override fun onWaylandTextDelete(beforeBytes: Int, afterBytes: Int) {
                    runtimeService?.waylandTextDelete(beforeBytes, afterBytes)
                }

                override fun onWaylandTextAction(action: Int) {
                    runtimeService?.waylandTextAction(action)
                }
            },
        )
    }

    override fun onTextInputState(
        enabled: Boolean,
        contentHint: Int,
        contentPurpose: Int,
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
            surroundingText,
            cursor,
            anchor,
            cursorX,
            cursorY,
            cursorWidth,
            cursorHeight,
        )
    }

    override fun onGuestClipboardText(text: String) {
        if (text.isEmpty() || text == lastClipboardText) return
        lastClipboardText = text
        runCatching {
            clipboardManager.setPrimaryClip(ClipData.newPlainText("Wayland", text))
        }
    }

    override fun onStart() {
        super.onStart()
        displayView.requestFocus()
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
        if (hasFocus) displayView.requestFocus()
    }

    override fun onStop() {
        runtimeService?.setWaylandEventListener(null)
        displayView.hideSoftKeyboard()
        runtimeService?.waylandPointerButton(272, false)
        runtimeService?.updateWaylandSurface(null, 0, 0)
        runtimeService?.stopWaylandSession()
        if (bound) {
            unbindService(connection)
            bound = false
        }
        runCatching { clipboardManager.removePrimaryClipChangedListener(clipboardListener) }
        runtimeService = null
        startRequested = false
        waylandReady = false
        super.onStop()
    }

    private fun toggleTouchMode() {
        val next =
            if (displayView.touchMode == WaylandDisplayView.TouchMode.DIRECT) {
                WaylandDisplayView.TouchMode.TRACKPAD
            } else {
                WaylandDisplayView.TouchMode.DIRECT
            }
        displayView.touchMode = next
        modeButton.text =
            if (next == WaylandDisplayView.TouchMode.DIRECT) "Touch" else "Trackpad"
        displayView.requestFocus()
    }

    private fun onAndroidClipboardChanged() {
        val text =
            clipboardManager.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
                .orEmpty()
        if (text == lastClipboardText) return
        lastClipboardText = text
        if (waylandReady) {
            runtimeService?.waylandSetClipboardText(text)
        }
    }

    private fun pushAndroidClipboard() {
        val text =
            clipboardManager.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
                .orEmpty()
        if (text.isEmpty()) return
        lastClipboardText = text
        runtimeService?.waylandSetClipboardText(text)
    }

    private fun ensureStarted() {
        if (startRequested) return
        val service = runtimeService ?: return
        if (surface == null || surfaceWidth <= 0 || surfaceHeight <= 0) return
        startRequested = true
        service.startWaylandSession(rootfsName, surfaceWidth, surfaceHeight) { result ->
            runOnUiThread {
                result.fold(
                    onSuccess = { directory ->
                        waylandReady = true
                        waylandRuntimePath = directory.absolutePath
                        updateStatusText()
                        pushAndroidClipboard()
                        displayView.requestFocus()
                    },
                    onFailure = { error ->
                        startRequested = false
                        waylandReady = false
                        statusView.text = error.message ?: "Could not start Wayland preview"
                    },
                )
            }
        }
    }

    private fun updateStatusText() {
        val pathSuffix =
            if (waylandRuntimePath.isNotBlank()) "\n$waylandRuntimePath" else ""
        statusView.text = "Wayland preview · ${surfaceWidth}×${surfaceHeight}$pathSuffix"
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value.toFloat(),
                resources.displayMetrics,
            )
            .toInt()

    companion object {
        const val EXTRA_ROOTFS_NAME = "rootfs-name"

        fun intent(context: Context, rootfsName: String): Intent =
            Intent(context, WaylandSessionActivity::class.java)
                .putExtra(EXTRA_ROOTFS_NAME, rootfsName)
    }
}
