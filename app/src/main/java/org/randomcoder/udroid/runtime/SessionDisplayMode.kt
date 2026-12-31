package org.randomcoder.udroid.runtime

import android.content.Context

enum class SessionDisplayMode(
    val storageValue: String,
) {
    X11("x11"),
    WAYLAND("wayland"),
    ;

    companion object {
        fun fromStorage(value: String?): SessionDisplayMode =
            entries.firstOrNull { it.storageValue == value } ?: X11
    }
}

class SessionDisplayModeStore(context: Context) {
    private val preferences =
        context.applicationContext
            .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun load(rootfsName: String): SessionDisplayMode =
        SessionDisplayMode.fromStorage(
            preferences.getString(key(rootfsName), null),
        )

    fun save(
        rootfsName: String,
        mode: SessionDisplayMode,
    ) {
        check(
            preferences
                .edit()
                .putString(key(rootfsName), mode.storageValue)
                .commit(),
        ) {
            "Could not save the session display mode"
        }
    }

    fun remove(rootfsName: String) {
        preferences.edit().remove(key(rootfsName)).apply()
    }

    private fun key(rootfsName: String): String = "mode:$rootfsName"

    private companion object {
        const val PREFERENCES_NAME = "wayland-session-display"
    }
}
