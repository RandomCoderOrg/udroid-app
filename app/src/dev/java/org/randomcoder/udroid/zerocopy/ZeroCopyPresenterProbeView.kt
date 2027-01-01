package org.randomcoder.udroid.zerocopy

import android.content.Context
import android.util.AttributeSet
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.Keep
import org.randomcoder.udroid.zerocopy.ZeroCopyProbeGeometry.normalizeScale
import org.randomcoder.udroid.zerocopy.ZeroCopyProbeGeometry.normalizeTransform

/** Dev-only SurfaceView for the standalone AHardwareBuffer zero-copy presenter probe. */
@Keep
class ZeroCopyPresenterProbeView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        scale: Float = 1f,
        transform: Int = 0,
        socketPath: String = "",
        externalProducer: Boolean = false,
    ) : SurfaceView(context, attrs), SurfaceHolder.Callback, AutoCloseable {
        var onSurfaceSizeChanged: ((Int, Int) -> Unit)? = null
        private var nativeHandle: Long =
            nativeCreate(
                normalizeScale(scale),
                normalizeTransform(transform),
                socketPath,
                externalProducer,
            )
        private var frameCallbackPosted = false
        private val frameCallback =
            object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    frameCallbackPosted = false
                    val handle = nativeHandle
                    if (handle == 0L || !holder.surface.isValid) return
                    nativeDoFrame(handle, frameTimeNanos)
                    startFrameCallbacks()
                }
            }

        init {
            holder.addCallback(this)
            keepScreenOn = true
            setWillNotDraw(true)
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            if (nativeHandle != 0L && holder.surface.isValid) {
                nativeSetSurface(nativeHandle, holder.surface)
                startFrameCallbacks()
            }
        }

        override fun surfaceChanged(
            holder: SurfaceHolder,
            format: Int,
            width: Int,
            height: Int,
        ) {
            if (nativeHandle != 0L && holder.surface.isValid) {
                nativeSurfaceResized(nativeHandle)
            }
            onSurfaceSizeChanged?.invoke(width, height)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            stopFrameCallbacks()
            if (nativeHandle != 0L) nativeSetSurface(nativeHandle, null)
        }

        fun configure(scale: Float, transform: Int) {
            if (nativeHandle == 0L) return
            nativeConfigure(nativeHandle, normalizeScale(scale), normalizeTransform(transform))
        }

        fun stats(): String =
            if (nativeHandle == 0L) {
                "zero-copy probe failed during EGL initialization"
            } else {
                nativeGetStats(nativeHandle)
            }

        override fun close() {
            val handle = nativeHandle
            if (handle == 0L) return
            stopFrameCallbacks()
            holder.removeCallback(this)
            nativeSetSurface(handle, null)
            nativeDestroy(handle)
            nativeHandle = 0L
        }

        private fun startFrameCallbacks() {
            if (frameCallbackPosted || nativeHandle == 0L || !holder.surface.isValid) return
            frameCallbackPosted = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }

        private fun stopFrameCallbacks() {
            if (!frameCallbackPosted) return
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            frameCallbackPosted = false
        }

        private external fun nativeCreate(
            scale: Float,
            transform: Int,
            socketPath: String,
            externalProducer: Boolean,
        ): Long

        private external fun nativeSetSurface(handle: Long, surface: Surface?)

        private external fun nativeSurfaceResized(handle: Long)

        private external fun nativeConfigure(handle: Long, scale: Float, transform: Int)

        private external fun nativeDoFrame(handle: Long, frameTimeNanos: Long): Boolean

        private external fun nativeGetStats(handle: Long): String

        private external fun nativeDestroy(handle: Long)

        companion object {
            init {
                System.loadLibrary("udroid_ahb_presenter")
            }
        }
    }
