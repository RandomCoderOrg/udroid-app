package org.randomcoder.udroid.wayland

import org.junit.Assert.assertEquals
import org.junit.Test

class WaylandDragMimeTest {
    @Test
    fun samsungFilesTextPlainDragAlsoAdvertisesUriList() {
        assertEquals(
            listOf("text/plain", "text/plain;charset=utf-8", "text/uri-list"),
            WaylandDragMime.advertisedMimes(listOf("text/plain")),
        )
    }

    @Test
    fun htmlDragGetsBothAliasesAndUriList() {
        assertEquals(
            listOf("text/html", "text/html;charset=utf-8", "text/uri-list"),
            WaylandDragMime.advertisedMimes(listOf("text/html")),
        )
    }

    @Test
    fun imageDragKeepsConcreteImageMime() {
        assertEquals(
            listOf("image/gif", "text/uri-list"),
            WaylandDragMime.advertisedMimes(listOf("image/gif")),
        )
    }

    @Test
    fun genericFileDragAdvertisesUriListOnly() {
        assertEquals(
            listOf("text/uri-list"),
            WaylandDragMime.advertisedMimes(listOf("application/pdf")),
        )
    }

    @Test
    fun deduplicatesAndDropsBlankMimeTypes() {
        assertEquals(
            listOf("text/plain", "text/plain;charset=utf-8", "text/uri-list"),
            WaylandDragMime.advertisedMimes(
                listOf("", " text/plain ", "text/plain", "  "),
            ),
        )
    }
}
