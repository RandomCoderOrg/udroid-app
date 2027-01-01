package org.randomcoder.udroid.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class WaylandClipboardMimeTest {
    @Test
    fun knownFileExtensionsMapToReceiverFriendlyMimes() {
        assertEquals("text/plain", WaylandClipboardProvider.mimeForName("notes.txt"))
        assertEquals("text/markdown", WaylandClipboardProvider.mimeForName("note.md"))
        assertEquals("text/html", WaylandClipboardProvider.mimeForName("page.htm"))
        assertEquals("application/pdf", WaylandClipboardProvider.mimeForName("doc.pdf"))
        assertEquals("image/gif", WaylandClipboardProvider.mimeForName("anim.gif"))
    }

    @Test
    fun extensionForMimeCoversClipboardMediaFormats() {
        assertEquals("png", WaylandClipboardProvider.extensionForMime("image/png"))
        assertEquals("gif", WaylandClipboardProvider.extensionForMime("IMAGE/GIF"))
        assertEquals("webp", WaylandClipboardProvider.extensionForMime("image/webp"))
        assertEquals("bin", WaylandClipboardProvider.extensionForMime("text/plain"))
    }
}
