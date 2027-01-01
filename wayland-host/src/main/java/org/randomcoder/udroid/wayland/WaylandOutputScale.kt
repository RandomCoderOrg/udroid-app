package org.randomcoder.udroid.wayland

/** Maps Android display density to the integer Wayland output scale. */
object WaylandOutputScale {
    const val MIN_SCALE = 1
    const val MAX_SCALE = 4
    const val REFERENCE_DENSITY_DPI = 160

    fun normalizeScale(scale: Int): Int = scale.coerceIn(MIN_SCALE, MAX_SCALE)

    fun normalizeDensityDpi(densityDpi: Int): Int =
        densityDpi.takeIf { it > 0 } ?: REFERENCE_DENSITY_DPI

    fun scaleForDensityDpi(densityDpi: Int): Int {
        val dpi = normalizeDensityDpi(densityDpi)
        return ((dpi + REFERENCE_DENSITY_DPI / 2) / REFERENCE_DENSITY_DPI)
            .coerceIn(MIN_SCALE, MAX_SCALE)
    }

    /** Physical output size reported through wl_output.geometry. */
    fun millimetersForPixels(pixels: Int, densityDpi: Int): Int {
        if (pixels <= 0) return 0
        val dpi = normalizeDensityDpi(densityDpi)
        return ((pixels.toDouble() * 25.4) / dpi + 0.5).toInt()
    }

    /** Weston divides physical mode dimensions by scale for wl_output logical pixels. */
    fun logicalSizeForPixels(pixels: Int, scale: Int): Int {
        if (pixels <= 0) return 0
        return pixels / normalizeScale(scale)
    }

    /** Physical pixels covered by the scaled logical output; tails are padded black. */
    fun coveredPixelsForLogical(logicalSize: Int, scale: Int): Int {
        if (logicalSize <= 0) return 0
        return logicalSize * normalizeScale(scale)
    }
}
