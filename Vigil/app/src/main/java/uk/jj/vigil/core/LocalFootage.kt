// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One one-minute file of the non-stop recording kept on the camera phone. */
data class RollingFile(
    /** The day it was recorded, as `yyyy-MM-dd`. */
    val day: String,
    /** The time it starts, as `HH:mm:ss`. */
    val time: String,
    val path: String,
    val sizeBytes: Long,
    val modifiedMs: Long,
)

/**
 * The rules for listing what is stored on the camera phone itself. No Android types, so they are unit
 * tested.
 */
object LocalFootage {
    private val FILE_NAME = Regex("""(\d{2})-(\d{2})-(\d{2})\.mp4""")
    private val DAY_NAME = Regex("""\d{4}-\d{2}-\d{2}""")

    /** A file changed this recently is the one the camera is still writing, and cannot be played yet. */
    const val STILL_WRITING_MS = 4_000L

    fun isDay(folderName: String): Boolean = DAY_NAME.matches(folderName)

    /** `14-03-59.mp4` gives `14:03:59`; anything else gives null. */
    fun timeOf(fileName: String): String? =
        FILE_NAME.matchEntire(fileName)?.let { m -> "${m.groupValues[1]}:${m.groupValues[2]}:${m.groupValues[3]}" }

    /** The files that can be played now, in the order they were recorded. */
    fun playable(files: List<RollingFile>, nowMs: Long): List<RollingFile> =
        files.filter { it.sizeBytes > 0 && nowMs - it.modifiedMs >= STILL_WRITING_MS }.sortedBy { it.day + it.time }

    /** One day's files grouped by the hour they start in, earliest first: `"14:00"` to that hour's files. */
    fun byHour(files: List<RollingFile>): List<Pair<String, List<RollingFile>>> =
        files.sortedBy { it.time }.groupBy { it.time.take(2) + ":00" }.toList()

    /** Where a jump of [by] files lands, kept inside the list. */
    fun skip(index: Int, by: Int, size: Int): Int = if (size <= 0) 0 else (index + by).coerceIn(0, size - 1)

    /** "Today", "Yesterday", or a short date such as "Fri 13 Nov". */
    fun dayLabel(day: String, today: LocalDate): String {
        val date = runCatching { LocalDate.parse(day) }.getOrNull() ?: return day
        return when (date) {
            today -> "Today"
            today.minusDays(1) -> "Yesterday"
            else -> date.format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK))
        }
    }

    /** A file size in plain words: "640 KB", "12 MB", "1.3 GB". */
    fun sizeText(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.UK, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> "${bytes / (1024 * 1024)} MB"
        else -> "${(bytes / 1024).coerceAtLeast(1)} KB"
    }

    /** A length of time as minutes and seconds: "0:42", "8:05". */
    fun lengthText(ms: Long): String {
        val seconds = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(Locale.UK, seconds / 60, seconds % 60)
    }
}
