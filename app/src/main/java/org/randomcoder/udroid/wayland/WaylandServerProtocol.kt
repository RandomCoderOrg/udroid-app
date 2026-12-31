package org.randomcoder.udroid.wayland

internal object WaylandServerProtocol {
    const val VERSION = 2

    const val MESSAGE_START = 1
    const val MESSAGE_STOP = 2
    const val MESSAGE_STATUS = 3
    const val MESSAGE_SURFACE = 4
    const val MESSAGE_GEOMETRY = 5
    const val MESSAGE_POINTER_MOTION = 6
    const val MESSAGE_POINTER_BUTTON = 7
    const val MESSAGE_KEY = 8
    const val MESSAGE_POINTER_MOTION_ABSOLUTE = 9
    const val MESSAGE_POINTER_AXIS = 10
    const val MESSAGE_TEXT_COMMIT = 11
    const val MESSAGE_TEXT_PREEDIT = 12
    const val MESSAGE_TEXT_DELETE = 13
    const val MESSAGE_TEXT_ACTION = 14
    const val MESSAGE_CLIPBOARD_SET = 15
    const val MESSAGE_EVENT = 16

    const val KEY_RUNTIME_DIRECTORY = "runtime-directory"
    const val KEY_XKB_ROOT = "xkb-root"
    const val KEY_BOOT_ID = "boot-id"
    const val KEY_WIDTH = "width"
    const val KEY_HEIGHT = "height"
    const val KEY_REFRESH = "refresh"
    const val KEY_SURFACE = "surface"
    const val KEY_STATE = "state"
    const val KEY_DETAIL = "detail"
    const val KEY_SOCKET_PATH = "socket-path"
    const val KEY_DELTA_X = "delta-x"
    const val KEY_DELTA_Y = "delta-y"
    const val KEY_X = "x"
    const val KEY_Y = "y"
    const val KEY_AXIS_X = "axis-x"
    const val KEY_AXIS_Y = "axis-y"
    const val KEY_BUTTON = "button"
    const val KEY_PRESSED = "pressed"
    const val KEY_KEYCODE = "keycode"
    const val KEY_TEXT = "text"
    const val KEY_BEFORE_LENGTH = "before-length"
    const val KEY_AFTER_LENGTH = "after-length"
    const val KEY_ACTION = "action"
    const val KEY_EVENT_TYPE = "event-type"
    const val KEY_ENABLED = "enabled"
    const val KEY_CONTENT_HINT = "content-hint"
    const val KEY_CONTENT_PURPOSE = "content-purpose"
    const val KEY_SURROUNDING_TEXT = "surrounding-text"
    const val KEY_CURSOR = "cursor"
    const val KEY_ANCHOR = "anchor"
    const val KEY_CURSOR_X = "cursor-x"
    const val KEY_CURSOR_Y = "cursor-y"
    const val KEY_CURSOR_WIDTH = "cursor-width"
    const val KEY_CURSOR_HEIGHT = "cursor-height"

    const val STATE_STARTING = "starting"
    const val STATE_READY = "ready"
    const val STATE_FAILED = "failed"
    const val STATE_STOPPING = "stopping"

    const val EVENT_TEXT_INPUT_STATE = "text-input-state"
    const val EVENT_CLIPBOARD_TEXT = "clipboard-text"
}
