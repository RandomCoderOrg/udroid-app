package org.randomcoder.udroid.wayland

/** Optional event sink for Wayland host lifecycle events. */
interface WaylandHostJournal {
    fun append(
        component: String,
        severity: String,
        event: String,
        message: String,
        bootId: String?,
        fields: Map<String, Any?> = emptyMap(),
    )
}

object NoOpWaylandHostJournal : WaylandHostJournal {
    override fun append(
        component: String,
        severity: String,
        event: String,
        message: String,
        bootId: String?,
        fields: Map<String, Any?>,
    ) = Unit
}
