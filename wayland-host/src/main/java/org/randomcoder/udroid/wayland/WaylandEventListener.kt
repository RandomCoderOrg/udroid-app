package org.randomcoder.udroid.wayland

interface WaylandEventListener {
    fun onTextInputState(
        enabled: Boolean,
        contentHint: Int,
        contentPurpose: Int,
        availableActions: Int,
        surroundingText: String,
        cursor: Int,
        anchor: Int,
        cursorX: Int,
        cursorY: Int,
        cursorWidth: Int,
        cursorHeight: Int,
    )

    fun onTextInputPanel(show: Boolean)

    fun onGuestClipboardContent(
        plain: String?,
        html: String?,
        uriList: String?,
        imagePath: String?,
        imageMime: String?,
    )

    fun onGuestDragContent(
        plain: String?,
        html: String?,
        uriList: String?,
        imagePath: String?,
        imageMime: String?,
    )

    fun onPointerCursorVisible(visible: Boolean)

    fun onPointerCursorShape(shape: Int)
}
