package org.randomcoder.udroid.wayland

import android.content.Context

class WaylandOutputModeStore(context: Context) {
    private val preferences =
        context.applicationContext
            .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun load(): WaylandOutputMode =
        WaylandOutputMode.fromStorage(preferences.getString(KEY_MODE, null))

    fun save(mode: WaylandOutputMode) {
        check(
            preferences
                .edit()
                .putString(KEY_MODE, mode.storageValue)
                .commit(),
        ) {
            "Could not save the Wayland output scaling mode"
        }
    }

    private companion object {
        const val PREFERENCES_NAME = "wayland-output-mode"
        const val KEY_MODE = "mode"
    }
}
