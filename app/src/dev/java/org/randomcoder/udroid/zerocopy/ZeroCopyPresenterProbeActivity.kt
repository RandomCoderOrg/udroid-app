package org.randomcoder.udroid.zerocopy

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Dev-only standalone AHardwareBuffer -> EGLImage -> GLES -> EGLSurface probe. */
class ZeroCopyPresenterProbeActivity : Activity() {
    private lateinit var probeView: ZeroCopyPresenterProbeView
    private lateinit var statsView: TextView
    private var showOverlay = true
    private val refreshStats =
        object : Runnable {
            override fun run() {
                if (isFinishing) return
                statsView.text = probeView.stats()
                statsView.postDelayed(this, 250L)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureFullscreen()
        showOverlay = intent.getBooleanExtra(EXTRA_OVERLAY, true)
        val scale =
            ZeroCopyProbeGeometry.normalizeScale(
                intent.getFloatExtra(EXTRA_SCALE, 1f),
            )
        val transform =
            ZeroCopyProbeGeometry.normalizeTransform(
                intent.getIntExtra(EXTRA_TRANSFORM, 0),
            )
        probeView =
            ZeroCopyPresenterProbeView(
                context = this,
                scale = scale,
                transform = transform,
            )
        statsView =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                setBackgroundColor(0xB0000000.toInt())
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(16, 10, 16, 10)
                movementMethod = ScrollingMovementMethod()
                visibility = if (showOverlay) TextView.VISIBLE else TextView.GONE
            }
        val root =
            FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                addView(
                    probeView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
                addView(
                    statsView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP,
                    ),
                )
            }
        setContentView(root)
        statsView.post(refreshStats)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val scale =
            ZeroCopyProbeGeometry.normalizeScale(
                intent.getFloatExtra(EXTRA_SCALE, 1f),
            )
        val transform =
            ZeroCopyProbeGeometry.normalizeTransform(
                intent.getIntExtra(EXTRA_TRANSFORM, 0),
            )
        probeView.configure(scale, transform)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        statsView.removeCallbacks(refreshStats)
        probeView.close()
        super.onDestroy()
    }

    private fun configureFullscreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes =
                window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    companion object {
        const val EXTRA_SCALE = "scale"
        const val EXTRA_TRANSFORM = "transform"
        const val EXTRA_OVERLAY = "overlay"
    }
}
