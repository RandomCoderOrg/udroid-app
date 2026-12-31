package org.randomcoder.udroid.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import org.randomcoder.udroid.runtime.RuntimeSupervisorService
import org.randomcoder.udroid.wayland.WaylandDisplayView

class WaylandSessionActivity : ComponentActivity() {
    private lateinit var displayView: WaylandDisplayView
    private lateinit var statusView: TextView
    private var runtimeService: RuntimeSupervisorService? = null
    private var bound = false
    private var rootfsName = ""
    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var startRequested = false

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val service = (binder as? RuntimeSupervisorService.RuntimeBinder)?.service()
                runtimeService = service
                if (surface != null && surfaceWidth > 0 && surfaceHeight > 0) {
                    service?.updateWaylandSurface(surface, surfaceWidth, surfaceHeight)
                    ensureStarted()
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                runtimeService = null
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rootfsName = intent.getStringExtra(EXTRA_ROOTFS_NAME).orEmpty()
        if (rootfsName.isBlank()) {
            finish()
            return
        }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finish()
                }
            },
        )
        val container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        displayView = WaylandDisplayView(this)
        container.addView(
            displayView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        statusView =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(150, 0, 0, 0))
                setPadding(24, 16, 24, 16)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                text = "Preparing Wayland preview for $rootfsName…"
            }
        container.addView(
            statusView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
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
                }

                override fun onWaylandSurfaceDestroyed() {
                    surface = null
                    runtimeService?.updateWaylandSurface(null, 0, 0)
                }

                override fun onWaylandPointerMotion(dx: Double, dy: Double) {
                    runtimeService?.waylandPointerMotion(dx, dy)
                }

                override fun onWaylandPointerButton(button: Int, pressed: Boolean) {
                    runtimeService?.waylandPointerButton(button, pressed)
                }

                override fun onWaylandKey(keycode: Int, pressed: Boolean) {
                    runtimeService?.waylandKey(keycode, pressed)
                }
            },
        )
    }

    override fun onStart() {
        super.onStart()
        displayView.requestFocus()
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
        runtimeService?.waylandPointerButton(272, false)
        runtimeService?.updateWaylandSurface(null, 0, 0)
        runtimeService?.stopWaylandSession()
        if (bound) {
            unbindService(connection)
            bound = false
        }
        runtimeService = null
        startRequested = false
        super.onStop()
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
                        statusView.text =
                            "Wayland preview · ${surfaceWidth}×${surfaceHeight}\n${directory.absolutePath}"
                    },
                    onFailure = { error ->
                        startRequested = false
                        statusView.text = error.message ?: "Could not start Wayland preview"
                    },
                )
            }
        }
    }

    companion object {
        const val EXTRA_ROOTFS_NAME = "rootfs-name"

        fun intent(context: Context, rootfsName: String): Intent =
            Intent(context, WaylandSessionActivity::class.java)
                .putExtra(EXTRA_ROOTFS_NAME, rootfsName)
    }
}
