package org.randomcoder.udroid.runtime

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

enum class RuntimeBootstrapPhase {
    IDLE,
    DOWNLOADING,
    VERIFYING,
    EXTRACTING,
    READY,
    FAILED,
    UNAVAILABLE,
}

data class RuntimeBootstrapState(
    val phase: RuntimeBootstrapPhase = RuntimeBootstrapPhase.IDLE,
    val completedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val message: String = "Preparing Linux runtime",
    val error: String? = null,
    val version: String? = null,
    val logs: List<String> = emptyList(),
) {
    val percentage: Int
        get() =
            if (totalBytes > 0L) {
                ((completedBytes.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt()
            } else {
                0
            }
}

class RuntimeBootstrapStateStore(context: Context) {
    private val preferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun current(): RuntimeBootstrapState =
        synchronized(LOCK) {
            preferences.getString(KEY_STATE, null)
                ?.let { encoded -> runCatching { decode(encoded) }.getOrNull() }
                ?: RuntimeBootstrapState()
        }

    fun save(state: RuntimeBootstrapState): RuntimeBootstrapState =
        synchronized(LOCK) {
            check(preferences.edit().putString(KEY_STATE, encode(state)).commit()) {
                "Could not persist runtime bootstrap state"
            }
            state
        }

    private fun encode(state: RuntimeBootstrapState): String =
        JSONObject()
            .put("phase", state.phase.name)
            .put("completed_bytes", state.completedBytes)
            .put("total_bytes", state.totalBytes)
            .put("message", state.message)
            .put("error", state.error ?: JSONObject.NULL)
            .put("version", state.version ?: JSONObject.NULL)
            .put("logs", JSONArray(state.logs))
            .toString()

    private fun decode(raw: String): RuntimeBootstrapState {
        val json = JSONObject(raw)
        val phase =
            RuntimeBootstrapPhase.entries.firstOrNull {
                it.name == json.optString("phase")
            } ?: RuntimeBootstrapPhase.IDLE
        return RuntimeBootstrapState(
            phase = phase,
            completedBytes = json.optLong("completed_bytes", 0L),
            totalBytes = json.optLong("total_bytes", -1L),
            message = json.optString("message", "Preparing Linux runtime"),
            error = json.optStringOrNull("error"),
            version = json.optStringOrNull("version"),
            logs =
                json.optJSONArray("logs")?.let { array ->
                    (0 until array.length())
                        .mapNotNull { index ->
                            array.optString(index).takeIf(String::isNotBlank)
                        }
                } ?: emptyList(),
        )
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf(String::isNotBlank)

    private companion object {
        const val PREFERENCES_NAME = "runtime-bootstrap-state"
        const val KEY_STATE = "state"
        val LOCK = Any()
    }
}

private const val MAX_RUNTIME_LOG_LINES = 80
private val LOG_TIME_FORMATTER =
    DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

internal fun RuntimeBootstrapState.withLog(message: String): RuntimeBootstrapState {
    val line = "${LOG_TIME_FORMATTER.format(Instant.now())}  $message"
    if (logs.lastOrNull()?.endsWith(message) == true) return this
    return copy(logs = (logs + line).takeLast(MAX_RUNTIME_LOG_LINES))
}
