package org.randomcoder.udroid.zerocopy

import kotlin.math.floor
import kotlin.math.max

/** Pure geometry contract shared by the zero-copy presenter probe and its unit tests. */
object ZeroCopyProbeGeometry {
    enum class Corner {
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT,
    }

    fun normalizeScale(value: Float): Float =
        if (!value.isFinite() || value < 1f) 1f else value.coerceAtMost(4f)

    fun normalizeTransform(value: Int): Int = if (value in 0..3) value else 0

    fun isTransposed(transform: Int): Boolean {
        val normalized = normalizeTransform(transform)
        return normalized == 1 || normalized == 3
    }

    fun sourceDimensions(outputWidth: Int, outputHeight: Int, transform: Int): Pair<Int, Int> =
        if (isTransposed(transform)) {
            outputHeight to outputWidth
        } else {
            outputWidth to outputHeight
        }

    fun logicalPixels(sourcePixels: Int, scale: Float): Int {
        val normalizedScale = normalizeScale(scale).toDouble()
        return max(1, floor(sourcePixels / normalizedScale).toInt())
    }

    /** Source-image corner expected at [destinationCorner] after output transform [transform]. */
    fun sourceCornerFor(destinationCorner: Corner, transform: Int): Corner {
        val u = if (destinationCorner == Corner.TOP_RIGHT ||
            destinationCorner == Corner.BOTTOM_RIGHT
        ) {
            1
        } else {
            0
        }
        val vTop =
            if (destinationCorner == Corner.BOTTOM_LEFT ||
                destinationCorner == Corner.BOTTOM_RIGHT
            ) {
                1
            } else {
                0
            }
        val (su, svTop) =
            when (normalizeTransform(transform)) {
                1 -> vTop to (1 - u)
                2 -> (1 - u) to (1 - vTop)
                3 -> (1 - vTop) to u
                else -> u to vTop
            }
        return when {
            su == 0 && svTop == 0 -> Corner.TOP_LEFT
            su == 1 && svTop == 0 -> Corner.TOP_RIGHT
            su == 0 && svTop == 1 -> Corner.BOTTOM_LEFT
            else -> Corner.BOTTOM_RIGHT
        }
    }

}
