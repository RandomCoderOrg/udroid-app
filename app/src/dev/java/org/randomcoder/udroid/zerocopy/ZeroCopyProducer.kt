package org.randomcoder.udroid.zerocopy

import androidx.annotation.Keep

@Keep
object ZeroCopyProducer {
    init {
        System.loadLibrary("udroid_ahb_presenter")
    }

    external fun nativeStart(
        socketPath: String,
        width: Int,
        height: Int,
        scale: Float,
        transform: Int,
    ): Long

    external fun nativeStop(handle: Long)
}
