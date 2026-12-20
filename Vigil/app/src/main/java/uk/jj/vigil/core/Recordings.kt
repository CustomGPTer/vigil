// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import uk.jj.vigil.drive.DriveFile

/** One recorded event as a viewer sees it: a clip in Drive, with its thumbnail if there is one. */
data class Clip(
    val eventId: String,
    val fileId: String,
    val thumbId: String?,
    val startMs: Long,
    val endMs: Long,
    val types: Set<EventType>,
    val sizeBytes: Long,
    val starred: Boolean,
    /** A one-line description from the optional AI helper. */
    val note: String? = null,
    /** True when the file was sealed on the camera phone and needs the passphrase to open. */
    val encrypted: Boolean = false,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0)
    val headline: EventType get() = EventType.headline(types)
}

/** Everything recorded by one camera on one day. */
data class DayRecordings(
    val day: String,
    /** Newest first. */
    val clips: List<Clip>,
    val timelapseId: String? = null,
    val timelapseBytes: Long = 0,
    val timelapseEncrypted: Boolean = false,
) {
    val anyEncrypted: Boolean get() = timelapseEncrypted || clips.any { it.encrypted }
}

/** Ways to narrow the day's list. */
enum class ClipFilter(val label: String) {
    ALL("All"), PEOPLE("People"), VEHICLES("Vehicles"), ANIMALS("Animals"), SOUNDS("Sounds"), KEPT("Starred");

    fun matches(clip: Clip): Boolean = when (this) {
        ALL -> true
        PEOPLE -> EventType.PERSON in clip.types || EventType.LINGER in clip.types
        VEHICLES -> EventType.VEHICLE in clip.types
        ANIMALS -> EventType.PET in clip.types || EventType.DOG_BARK in clip.types
        SOUNDS -> clip.types.any { it.isSound }
        KEPT -> clip.starred
    }
}

/** Pure rules for the recordings screen. Unit tested. */
object Recordings {
    const val DAY_MS = 24L * 60 * 60 * 1000

    /** Builds a day's recordings from the Drive files that carry that camera and day. */
    fun assemble(day: String, files: List<DriveFile>): DayRecordings {
        val thumbs = HashMap<String, String>()
        for (file in files) {
            if (file.properties["vigil"] == "thumb") file.properties["eventId"]?.let { thumbs[it] = file.id }
        }
        val clips = files.mapNotNull { file ->
            if (file.properties["vigil"] != "clip") return@mapNotNull null
            val eventId = file.properties["eventId"] ?: return@mapNotNull null
            val start = file.properties["startMs"]?.toLongOrNull() ?: return@mapNotNull null
            Clip(
                eventId = eventId,
                fileId = file.id,
                thumbId = thumbs[eventId],
                startMs = start,
                endMs = file.properties["endMs"]?.toLongOrNull() ?: start,
                types = Modes.typesFromLabel(file.properties["types"]),
                sizeBytes = file.sizeBytes,
                starred = file.starred,
                note = file.properties["note"]?.takeIf { it.isNotBlank() },
                encrypted = file.properties["enc"] == "1",
            )
        }.distinctBy { it.eventId }.sortedByDescending { it.startMs }
        // If a day was sent twice, the newest film wins.
        val film = files.filter { it.properties["vigil"] == "timelapse" }.maxByOrNull { it.modifiedMs }
        return DayRecordings(day, clips, film?.id, film?.sizeBytes ?: 0, film?.properties?.get("enc") == "1")
    }

    /** Where a moment falls across the day's strip, 0 at midnight to 1 at the next midnight. */
    fun fraction(timeMs: Long, dayStartMs: Long): Float = ((timeMs - dayStartMs).toFloat() / DAY_MS).coerceIn(0f, 1f)

    /** The clip nearest to a tap at [fraction] across the strip, if one is within [toleranceMs]. */
    fun nearest(clips: List<Clip>, fraction: Float, dayStartMs: Long, toleranceMs: Long = 20L * 60 * 1000): Clip? {
        val tapped = dayStartMs + (fraction.coerceIn(0f, 1f) * DAY_MS).toLong()
        fun distance(clip: Clip): Long = when {
            tapped < clip.startMs -> clip.startMs - tapped
            tapped > clip.endMs -> tapped - clip.endMs
            else -> 0
        }
        return clips.minByOrNull { distance(it) }?.takeIf { distance(it) <= toleranceMs }
    }

    /** "45s", "1m 20s". */
    fun duration(ms: Long): String {
        val seconds = (ms / 1000).coerceAtLeast(1)
        return if (seconds < 60) "${seconds}s" else "${seconds / 60}m ${seconds % 60}s"
    }

    /** "1.2 MB", "340 KB". */
    fun size(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
        bytes > 0 -> "${(bytes / 1024).coerceAtLeast(1)} KB"
        else -> ""
    }
}
