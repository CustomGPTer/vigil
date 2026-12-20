// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A notice from a camera that something has happened, sent the moment it starts. */
@Serializable
data class Alert(
    val id: String,
    val cameraId: String,
    val cameraName: String,
    val types: Set<EventType>,
    val atMs: Long,
    /** Drive id of a still picture taken at the moment of the alert, if there is one. */
    val pictureFileId: String? = null,
    /** True when one of the types is on the camera's "sound even on silent" list. */
    val critical: Boolean = false,
    /** A one-line description from the optional AI helper, added a few seconds after the alert. */
    val note: String? = null,
) {
    val headline: EventType get() = EventType.headline(types)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun encode(alert: Alert): String = json.encodeToString(alert)
        fun decode(text: String): Alert? = runCatching { json.decodeFromString<Alert>(text) }.getOrNull()
    }
}

/** Which detections become alerts. Pure rules, unit tested. */
object AlertRules {
    /** The types from this event the user wants to be told about. Empty means stay quiet. */
    fun alertable(config: CameraConfig, types: Set<EventType>): Set<EventType> = types.intersect(config.alertTypes)

    fun isCritical(config: CameraConfig, types: Set<EventType>): Boolean = types.any { it in config.criticalTypes && it in config.alertTypes }

    /**
     * Whether an alert already sent for an event should be sent again because the event turned out to
     * be more important (movement that became a person, say).
     */
    fun escalated(config: CameraConfig, sent: Set<EventType>, now: Set<EventType>): Boolean {
        val before = alertable(config, sent)
        val after = alertable(config, now)
        if (after.isEmpty() || after == before) return false
        if (before.isEmpty()) return true
        return EventType.headline(after).ordinal < EventType.headline(before).ordinal
    }
}

/**
 * Groups alerts on the viewer so a busy minute produces one notification per camera, not a string of
 * them. A critical alert always makes itself heard, even in the middle of a group.
 */
class AlertBundler(private val windowMs: Long = 60_000) {

    data class Bundle(
        val cameraId: String,
        val cameraName: String,
        val types: Set<EventType>,
        val count: Int,
        val latest: Alert,
        /** True when the notification should make its sound again; false to update it quietly. */
        val announce: Boolean,
        val critical: Boolean,
    ) {
        val title: String
            get() = if (count == 1) "${EventType.headline(types).label} · $cameraName"
            else "$count events · $cameraName"

        val text: String
            get() = latest.note?.takeIf { count == 1 } ?: types.sortedBy { it.ordinal }.joinToString(", ") { it.label }
    }

    private class Open(var startedMs: Long, val ids: HashSet<String>, val types: LinkedHashSet<EventType>, var critical: Boolean)

    private val open = HashMap<String, Open>()

    fun add(alert: Alert): Bundle {
        val current = open[alert.cameraId]
        val joins = current != null && alert.atMs - current.startedMs in 0..windowMs
        if (current == null || !joins) {
            val fresh = Open(alert.atMs, hashSetOf(alert.id), LinkedHashSet(alert.types), alert.critical)
            open[alert.cameraId] = fresh
            return Bundle(alert.cameraId, alert.cameraName, fresh.types.toSet(), 1, alert, announce = true, critical = alert.critical)
        }
        // The same event sent again (it escalated) updates the group but is not counted twice.
        current.ids += alert.id
        current.types += alert.types
        val newlyCritical = alert.critical && !current.critical
        current.critical = current.critical || alert.critical
        return Bundle(
            alert.cameraId, alert.cameraName, current.types.toSet(), current.ids.size, alert,
            announce = newlyCritical, critical = current.critical,
        )
    }
}
