package org.randomcoder.udroid.wayland

interface WaylandEventListener {
    fun onTextInputState(
        enabled: Boolean,
        contentHint: Int,
        contentPurpose: Int,
        surroundingText: String,
        cursor: Int,
        anchor: Int,
        cursorX: Int,
        cursorY: Int,
        cursorWidth: Int,
        cursorHeight: Int,
    )

    fun onGuestClipboardText(text: String)
}
