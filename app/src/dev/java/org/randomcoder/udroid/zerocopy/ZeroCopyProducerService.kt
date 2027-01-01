package org.randomcoder.udroid.zerocopy

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

/** Same-UID producer process used by the external zero-copy transport probe. */
class ZeroCopyProducerService : Service() {
    private var producerHandle = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopProducer()
        val socketPath = intent?.getStringExtra(EXTRA_SOCKET_PATH).orEmpty()
        val width = intent?.getIntExtra(EXTRA_OUTPUT_WIDTH, 0) ?: 0
        val height = intent?.getIntExtra(EXTRA_OUTPUT_HEIGHT, 0) ?: 0
        val scale = intent?.getFloatExtra(EXTRA_SCALE, 1f) ?: 1f
        val transform = intent?.getIntExtra(EXTRA_TRANSFORM, 0) ?: 0
        if (socketPath.isEmpty() || width <= 0 || height <= 0) {
            Log.e(TAG, "invalid producer configuration")
            stopSelf()
            return START_NOT_STICKY
        }
        producerHandle =
            ZeroCopyProducer.nativeStart(
                socketPath,
                width,
                height,
                scale,
                transform,
            )
        if (producerHandle == 0L) {
            Log.e(TAG, "native producer failed to start")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopProducer()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopProducer() {
        val handle = producerHandle
        if (handle == 0L) return
        producerHandle = 0L
        ZeroCopyProducer.nativeStop(handle)
    }

    companion object {
        const val EXTRA_SOCKET_PATH = "socketPath"
        const val EXTRA_OUTPUT_WIDTH = "outputWidth"
        const val EXTRA_OUTPUT_HEIGHT = "outputHeight"
        const val EXTRA_SCALE = "scale"
        const val EXTRA_TRANSFORM = "transform"
        private const val TAG = "uDroid-ZeroCopyService"
    }
}
