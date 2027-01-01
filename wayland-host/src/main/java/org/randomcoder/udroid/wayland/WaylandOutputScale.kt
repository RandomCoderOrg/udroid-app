package org.randomcoder.udroid.wayland

import java.util.Locale

/** Output scaling profile for the embedded Wayland display. */
enum class WaylandOutputMode(val storageValue: String) {
    DESKTOP("desktop"),
    MOBILE("mobile"),
    ;

    companion object {
        fun fromStorage(value: String?): WaylandOutputMode =
            entries.firstOrNull { it.storageValue == value } ?: DESKTOP
    }
}

data class WaylandOutputProfile(
    val scale: Int,
    val densityDpi: Int,
    val fractionalScale: Double,
)

/** Maps the selected output profile to Wayland output scale and physical metadata. */
object WaylandOutputScale {
    const val MIN_SCALE = 1
    const val MAX_SCALE = 4
    const val REFERENCE_DENSITY_DPI = 160

    fun normalizeScale(scale: Int): Int = scale.coerceIn(MIN_SCALE, MAX_SCALE)

    /** Density 0 means the client should use its desktop DPI fallback. */
    fun normalizeDensityDpi(densityDpi: Int): Int = densityDpi.coerceAtLeast(0)

    fun profileFor(mode: WaylandOutputMode, densityDpi: Int): WaylandOutputProfile =
        when (mode) {
            WaylandOutputMode.DESKTOP -> WaylandOutputProfile(MIN_SCALE, 0, 1.0)
            WaylandOutputMode.MOBILE -> {
                val dpi = normalizeDensityDpi(densityDpi)
                WaylandOutputProfile(
                    scaleForDensityDpi(dpi),
                    dpi,
                    fractionalScaleForDensityDpi(dpi),
                )
            }
        }

    fun fractionalScaleForDensityDpi(densityDpi: Int): Double {
        if (densityDpi <= 0) return 1.0
        return (densityDpi.toDouble() / REFERENCE_DENSITY_DPI)
            .coerceIn(1.0, MAX_SCALE.toDouble())
    }

    fun formatScale(scale: Double): String =
        String.format(Locale.US, "%.3f", scale)
            .trimEnd('0')
            .trimEnd('.')
            .takeIf { it.isNotEmpty() } ?: "1"

    fun scaleForDensityDpi(densityDpi: Int): Int {
        val dpi = normalizeDensityDpi(densityDpi)
        return ((dpi + REFERENCE_DENSITY_DPI / 2) / REFERENCE_DENSITY_DPI)
            .coerceIn(MIN_SCALE, MAX_SCALE)
    }

    /** Physical output size reported through wl_output.geometry; 0 means unknown. */
    fun millimetersForPixels(pixels: Int, densityDpi: Int): Int {
        if (pixels <= 0 || densityDpi <= 0) return 0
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
