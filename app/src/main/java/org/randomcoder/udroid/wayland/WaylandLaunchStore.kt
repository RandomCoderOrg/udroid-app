package org.randomcoder.udroid.wayland

import android.content.Context
import org.randomcoder.udroid.linuxapps.LinuxApplication
import java.nio.charset.StandardCharsets
import java.util.Base64

data class WaylandLaunchRecord(
    val id: String,
    val name: String,
    val executable: String,
    val arguments: List<String>,
    val workingDirectory: String,
) {
    fun toApplication(): LinuxApplication =
        LinuxApplication(
            id = id,
            name = name,
            genericName = null,
            comment = null,
            executable = executable,
            arguments = arguments,
            iconName = null,
            iconPath = null,
            desktopFilePath = "",
            desktopFileGuestPath = "",
            workingDirectory = workingDirectory,
            categories = emptyList(),
            terminal = false,
        )
}

class WaylandLaunchStore(context: Context) {
    private val preferences =
        context.applicationContext
            .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun save(
        rootfsName: String,
        application: LinuxApplication,
    ) {
        preferences
            .edit()
            .putString(key(rootfsName, FIELD_ID), application.id)
            .putString(key(rootfsName, FIELD_NAME), application.name)
            .putString(key(rootfsName, FIELD_EXECUTABLE), application.executable)
            .putString(key(rootfsName, FIELD_ARGUMENTS), encodeArguments(application.arguments))
            .putString(key(rootfsName, FIELD_WORKING_DIRECTORY), application.workingDirectory)
            .apply()
    }

    fun load(rootfsName: String): WaylandLaunchRecord? {
        val executable =
            preferences.getString(key(rootfsName, FIELD_EXECUTABLE), null)
                ?.takeIf(String::isNotBlank)
                ?: return null
        val name = preferences.getString(key(rootfsName, FIELD_NAME), null) ?: "Wayland app"
        val id = preferences.getString(key(rootfsName, FIELD_ID), null) ?: "wayland-app"
        val workingDirectory =
            preferences.getString(key(rootfsName, FIELD_WORKING_DIRECTORY), null)
                ?.takeIf { it.startsWith("/") }
                ?: "/root"
        return WaylandLaunchRecord(
            id = id,
            name = name,
            executable = executable,
            arguments = decodeArguments(preferences.getString(key(rootfsName, FIELD_ARGUMENTS), "")),
            workingDirectory = workingDirectory,
        )
    }

    fun clear(rootfsName: String) {
        val editor = preferences.edit()
        listOf(FIELD_ID, FIELD_NAME, FIELD_EXECUTABLE, FIELD_ARGUMENTS, FIELD_WORKING_DIRECTORY)
            .forEach { editor.remove(key(rootfsName, it)) }
        editor.apply()
    }

    private fun key(
        rootfsName: String,
        field: String,
    ): String = "$rootfsName.$field"

    private fun encodeArguments(arguments: List<String>): String =
        arguments.joinToString(".") { argument ->
            Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(argument.toByteArray(StandardCharsets.UTF_8))
        }

    private fun decodeArguments(value: String?): List<String> {
        if (value.isNullOrEmpty()) return emptyList()
        return value.split('.').map { encoded ->
            runCatching {
                String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8)
            }.getOrDefault("")
        }
    }

    private companion object {
        const val PREFERENCES_NAME = "wayland-launch-state"
        const val FIELD_ID = "id"
        const val FIELD_NAME = "name"
        const val FIELD_EXECUTABLE = "executable"
        const val FIELD_ARGUMENTS = "arguments"
        const val FIELD_WORKING_DIRECTORY = "working-directory"
    }
}
