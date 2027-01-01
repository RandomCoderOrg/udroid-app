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
    fun derivesPhysicalOutputMillimetersFromDensity() {
        assertEquals(0, WaylandOutputScale.millimetersForPixels(0, 300))
        assertEquals(114, WaylandOutputScale.millimetersForPixels(720, 160))
        assertEquals(241, WaylandOutputScale.millimetersForPixels(1519, 160))
        assertEquals(61, WaylandOutputScale.millimetersForPixels(720, 300))
        assertEquals(129, WaylandOutputScale.millimetersForPixels(1519, 300))
        assertEquals(44, WaylandOutputScale.millimetersForPixels(720, 420))
        assertEquals(92, WaylandOutputScale.millimetersForPixels(1519, 420))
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
