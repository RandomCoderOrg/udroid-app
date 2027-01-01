package org.randomcoder.udroid.wayland

import org.junit.Assert.assertEquals
import org.junit.Test

class WaylandOutputScaleTest {
    @Test
    fun mapsAndroidDensityBucketsToIntegerWaylandScale() {
        assertEquals(1, WaylandOutputScale.scaleForDensityDpi(0))
        assertEquals(1, WaylandOutputScale.scaleForDensityDpi(160))
        assertEquals(1, WaylandOutputScale.scaleForDensityDpi(213))
        assertEquals(2, WaylandOutputScale.scaleForDensityDpi(240))
        assertEquals(2, WaylandOutputScale.scaleForDensityDpi(300))
        assertEquals(2, WaylandOutputScale.scaleForDensityDpi(320))
        assertEquals(3, WaylandOutputScale.scaleForDensityDpi(400))
        assertEquals(3, WaylandOutputScale.scaleForDensityDpi(420))
        assertEquals(3, WaylandOutputScale.scaleForDensityDpi(480))
        assertEquals(4, WaylandOutputScale.scaleForDensityDpi(560))
        assertEquals(4, WaylandOutputScale.scaleForDensityDpi(640))
        assertEquals(4, WaylandOutputScale.scaleForDensityDpi(1000))
    }

    @Test
    fun desktopProfileDefaultsTo1xWithUnknownPhysicalSize() {
        assertEquals(
            WaylandOutputProfile(scale = 1, densityDpi = 0, fractionalScale = 1.0),
            WaylandOutputScale.profileFor(WaylandOutputMode.DESKTOP, 300),
        )
        assertEquals(
            WaylandOutputProfile(scale = 1, densityDpi = 0, fractionalScale = 1.0),
            WaylandOutputScale.profileFor(WaylandOutputMode.DESKTOP, 640),
        )
        assertEquals(0, WaylandOutputScale.millimetersForPixels(720, 0))
        assertEquals(WaylandOutputMode.DESKTOP, WaylandOutputMode.fromStorage(null))
        assertEquals(WaylandOutputMode.DESKTOP, WaylandOutputMode.fromStorage("unknown"))
    }

    @Test
    fun mobileProfileMatchesAndroidDensityAndPhysicalSize() {
        assertEquals(
            WaylandOutputProfile(scale = 2, densityDpi = 300, fractionalScale = 1.875),
            WaylandOutputScale.profileFor(WaylandOutputMode.MOBILE, 300),
        )
        assertEquals(
            WaylandOutputProfile(scale = 3, densityDpi = 420, fractionalScale = 2.625),
            WaylandOutputScale.profileFor(WaylandOutputMode.MOBILE, 420),
        )
        assertEquals(1.0, WaylandOutputScale.fractionalScaleForDensityDpi(0), 0.00001)
        assertEquals(1.33125, WaylandOutputScale.fractionalScaleForDensityDpi(213), 0.00001)
        assertEquals("1.875", WaylandOutputScale.formatScale(1.875))
        assertEquals("2.625", WaylandOutputScale.formatScale(2.625))
        assertEquals("1", WaylandOutputScale.formatScale(1.0))
        assertEquals(WaylandOutputMode.MOBILE, WaylandOutputMode.fromStorage("mobile"))
        assertEquals(114, WaylandOutputScale.millimetersForPixels(720, 160))
        assertEquals(241, WaylandOutputScale.millimetersForPixels(1519, 160))
        assertEquals(61, WaylandOutputScale.millimetersForPixels(720, 300))
        assertEquals(129, WaylandOutputScale.millimetersForPixels(1519, 300))
        assertEquals(44, WaylandOutputScale.millimetersForPixels(720, 420))
        assertEquals(92, WaylandOutputScale.millimetersForPixels(1519, 420))
        assertEquals(0, WaylandOutputScale.millimetersForPixels(0, 300))
    }

    @Test
    fun documentsNonDivisibleModeCoverageForPadding() {
        assertEquals(360, WaylandOutputScale.logicalSizeForPixels(720, 2))
        assertEquals(759, WaylandOutputScale.logicalSizeForPixels(1519, 2))
        assertEquals(720, WaylandOutputScale.coveredPixelsForLogical(360, 2))
        assertEquals(1518, WaylandOutputScale.coveredPixelsForLogical(759, 2))
        assertEquals(1519 - 1518, 1519 - WaylandOutputScale.coveredPixelsForLogical(759, 2))
    }
}
