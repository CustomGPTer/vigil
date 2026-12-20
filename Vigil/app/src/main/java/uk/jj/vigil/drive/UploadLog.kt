// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.drive

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A short running note of what the uploader has been doing, for the "Upload log" in this phone's
 * settings. It is there so that when clips are not reaching Drive, the reason can be read off the
 * phone. It is kept in memory only and holds no account names, file contents or locations.
 */
object UploadLog {
    private const val KEEP = 60
    private val mutable = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = mutable.asStateFlow()

    private var last = ""

    /** Adds a line with the time. The same line twice running is only recorded once. */
    @Synchronized
    fun add(text: String, nowMs: Long = System.currentTimeMillis()) {
        if (text == last) return
        last = text
        mutable.value = trimmed(mutable.value + "${TIME.format(Date(nowMs))}  $text", KEEP)
    }

    /** Kept apart so the rule can be unit tested. */
    fun trimmed(lines: List<String>, keep: Int): List<String> = if (lines.size <= keep) lines else lines.takeLast(keep)

    private val TIME = SimpleDateFormat("HH:mm:ss", Locale.UK)
}
