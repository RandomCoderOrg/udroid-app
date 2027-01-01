package org.randomcoder.udroid.zerocopy

import org.junit.Assert.assertEquals
import org.junit.Test

class ZeroCopyProbeGeometryTest {
    @Test
    fun normalizesScaleAndTransform() {
        assertEquals(1f, ZeroCopyProbeGeometry.normalizeScale(0.25f), 0f)
        assertEquals(1.875f, ZeroCopyProbeGeometry.normalizeScale(1.875f), 0f)
        assertEquals(4f, ZeroCopyProbeGeometry.normalizeScale(8f), 0f)
        assertEquals(1f, ZeroCopyProbeGeometry.normalizeScale(Float.NaN), 0f)
        assertEquals(0, ZeroCopyProbeGeometry.normalizeTransform(-1))
        assertEquals(3, ZeroCopyProbeGeometry.normalizeTransform(3))
        assertEquals(0, ZeroCopyProbeGeometry.normalizeTransform(4))
    }

    @Test
    fun swapsSourceDimensionsForQuarterTurns() {
        assertEquals(
            720 to 1519,
            ZeroCopyProbeGeometry.sourceDimensions(720, 1519, 0),
        )
        assertEquals(
            1519 to 720,
            ZeroCopyProbeGeometry.sourceDimensions(720, 1519, 1),
        )
        assertEquals(
            720 to 1519,
            ZeroCopyProbeGeometry.sourceDimensions(720, 1519, 2),
        )
        assertEquals(
            1519 to 720,
            ZeroCopyProbeGeometry.sourceDimensions(720, 1519, 3),
        )
    }

    @Test
    fun derivesLogicalSizeFromFractionalScale() {
        assertEquals(720, ZeroCopyProbeGeometry.logicalPixels(720, 1f))
        assertEquals(384, ZeroCopyProbeGeometry.logicalPixels(720, 1.875f))
        assertEquals(810, ZeroCopyProbeGeometry.logicalPixels(1519, 1.875f))
        assertEquals(274, ZeroCopyProbeGeometry.logicalPixels(720, 2.625f))
    }

    @Test
    fun mapsDestinationCornersBackToSourcePatternCorners() {
        val expected =
            mapOf(
                0 to
                    listOf(
                        ZeroCopyProbeGeometry.Corner.TOP_LEFT,
                        ZeroCopyProbeGeometry.Corner.TOP_RIGHT,
                        ZeroCopyProbeGeometry.Corner.BOTTOM_LEFT,
                        ZeroCopyProbeGeometry.Corner.BOTTOM_RIGHT,
                    ),
                1 to
                    listOf(
                        ZeroCopyProbeGeometry.Corner.BOTTOM_LEFT,
                        ZeroCopyProbeGeometry.Corner.TOP_LEFT,
                        ZeroCopyProbeGeometry.Corner.BOTTOM_RIGHT,
                        ZeroCopyProbeGeometry.Corner.TOP_RIGHT,
                    ),
                2 to
                    listOf(
                        ZeroCopyProbeGeometry.Corner.BOTTOM_RIGHT,
                        ZeroCopyProbeGeometry.Corner.BOTTOM_LEFT,
                        ZeroCopyProbeGeometry.Corner.TOP_RIGHT,
                        ZeroCopyProbeGeometry.Corner.TOP_LEFT,
                    ),
                3 to
                    listOf(
                        ZeroCopyProbeGeometry.Corner.TOP_RIGHT,
                        ZeroCopyProbeGeometry.Corner.BOTTOM_RIGHT,
                        ZeroCopyProbeGeometry.Corner.TOP_LEFT,
                        ZeroCopyProbeGeometry.Corner.BOTTOM_LEFT,
                    ),
            )
        val destinations = ZeroCopyProbeGeometry.Corner.entries
        for ((transform, corners) in expected) {
            assertEquals(
                "transform $transform",
                corners,
                destinations.map { ZeroCopyProbeGeometry.sourceCornerFor(it, transform) },
            )
        }
    }
}
