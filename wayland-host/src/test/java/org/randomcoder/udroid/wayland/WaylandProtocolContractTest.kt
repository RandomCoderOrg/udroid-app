package org.randomcoder.udroid.wayland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaylandProtocolContractTest {
    @Test
    fun messageIdsStayUniqueAndContiguous() {
        val messages =
            listOf(
                WaylandServerProtocol.MESSAGE_START,
                WaylandServerProtocol.MESSAGE_STOP,
                WaylandServerProtocol.MESSAGE_STATUS,
                WaylandServerProtocol.MESSAGE_SURFACE,
                WaylandServerProtocol.MESSAGE_GEOMETRY,
                WaylandServerProtocol.MESSAGE_POINTER_MOTION,
                WaylandServerProtocol.MESSAGE_POINTER_BUTTON,
                WaylandServerProtocol.MESSAGE_KEY,
                WaylandServerProtocol.MESSAGE_POINTER_MOTION_ABSOLUTE,
                WaylandServerProtocol.MESSAGE_POINTER_AXIS,
                WaylandServerProtocol.MESSAGE_TEXT_COMMIT,
                WaylandServerProtocol.MESSAGE_TEXT_PREEDIT,
                WaylandServerProtocol.MESSAGE_TEXT_DELETE,
                WaylandServerProtocol.MESSAGE_TEXT_ACTION,
                WaylandServerProtocol.MESSAGE_CLIPBOARD_SET,
                WaylandServerProtocol.MESSAGE_EVENT,
                WaylandServerProtocol.MESSAGE_TOUCH_DOWN,
                WaylandServerProtocol.MESSAGE_TOUCH_MOTION,
                WaylandServerProtocol.MESSAGE_TOUCH_UP,
                WaylandServerProtocol.MESSAGE_TOUCH_FRAME,
                WaylandServerProtocol.MESSAGE_TOUCH_CANCEL,
                WaylandServerProtocol.MESSAGE_GESTURE_SWIPE_BEGIN,
                WaylandServerProtocol.MESSAGE_GESTURE_SWIPE_UPDATE,
                WaylandServerProtocol.MESSAGE_GESTURE_SWIPE_END,
                WaylandServerProtocol.MESSAGE_GESTURE_PINCH_BEGIN,
                WaylandServerProtocol.MESSAGE_GESTURE_PINCH_UPDATE,
                WaylandServerProtocol.MESSAGE_GESTURE_PINCH_END,
                WaylandServerProtocol.MESSAGE_GESTURE_HOLD_BEGIN,
                WaylandServerProtocol.MESSAGE_GESTURE_HOLD_END,
                WaylandServerProtocol.MESSAGE_DRAG_BEGIN,
                WaylandServerProtocol.MESSAGE_DRAG_MOVE,
                WaylandServerProtocol.MESSAGE_DRAG_DROP,
                WaylandServerProtocol.MESSAGE_DRAG_CANCEL,
                WaylandServerProtocol.MESSAGE_OUTPUT_CONFIG,
            )

        assertEquals((1..messages.size).toList(), messages)
        assertEquals(messages.size, messages.toSet().size)
        assertEquals(3, WaylandServerProtocol.VERSION)
    }

    @Test
    fun eventNamesAreUniqueAndCoverInputClipboardAndDrag() {
        val events =
            listOf(
                WaylandServerProtocol.EVENT_TEXT_INPUT_STATE,
                WaylandServerProtocol.EVENT_TEXT_INPUT_PANEL,
                WaylandServerProtocol.EVENT_CLIPBOARD_CONTENT,
                WaylandServerProtocol.EVENT_DRAG_CONTENT,
                WaylandServerProtocol.EVENT_CURSOR_VISIBLE,
                WaylandServerProtocol.EVENT_CURSOR_SHAPE,
            )

        assertEquals(events.size, events.toSet().size)
        assertTrue(WaylandServerProtocol.EVENT_CLIPBOARD_CONTENT.isNotBlank())
        assertTrue(WaylandServerProtocol.EVENT_DRAG_CONTENT.isNotBlank())
    }

    @Test
    fun inputAndDragKeysKeepTheirWireNames() {
        assertEquals("x", WaylandServerProtocol.KEY_X)
        assertEquals("y", WaylandServerProtocol.KEY_Y)
        assertEquals("pointer-id", WaylandServerProtocol.KEY_POINTER_ID)
        assertEquals("fingers", WaylandServerProtocol.KEY_FINGERS)
        assertEquals("drag-mimes", WaylandServerProtocol.KEY_DRAG_MIMES)
        assertEquals("text", WaylandServerProtocol.KEY_TEXT)
        assertEquals("html", WaylandServerProtocol.KEY_HTML)
        assertEquals("uri-list", WaylandServerProtocol.KEY_URI_LIST)
        assertEquals("image-path", WaylandServerProtocol.KEY_IMAGE_PATH)
        assertEquals("output-scale", WaylandServerProtocol.KEY_OUTPUT_SCALE)
        assertEquals("density-dpi", WaylandServerProtocol.KEY_DENSITY_DPI)
    }
}
