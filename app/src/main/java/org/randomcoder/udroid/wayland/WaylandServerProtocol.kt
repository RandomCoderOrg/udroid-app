package org.randomcoder.udroid.wayland

internal object WaylandServerProtocol {
    const val VERSION = 1

    const val MESSAGE_START = 1
    const val MESSAGE_STOP = 2
    const val MESSAGE_STATUS = 3
    const val MESSAGE_SURFACE = 4
    const val MESSAGE_GEOMETRY = 5
    const val MESSAGE_POINTER_MOTION = 6
    const val MESSAGE_POINTER_BUTTON = 7
    const val MESSAGE_KEY = 8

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
    const val KEY_BUTTON = "button"
    const val KEY_PRESSED = "pressed"
    const val KEY_KEYCODE = "keycode"

    const val STATE_STARTING = "starting"
    const val STATE_READY = "ready"
    const val STATE_FAILED = "failed"
    const val STATE_STOPPING = "stopping"
}
