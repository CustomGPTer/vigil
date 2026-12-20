// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Looks, once a day, at whether a newer version of Vigil has been released, in the signed list of apps on
 * torusapps.com (the signature is checked with the key built into the app). Only that list is fetched;
 * nothing about the phone or the user is sent, and nothing is downloaded or installed by the app.
 */
object Updates {
    const val DOWNLOAD_PAGE = uk.jj.vigil.TorusLinks.PAGE
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** "v1.2.0" → [1, 2, 0]. Anything that is not a number is ignored. */
    fun numbers(version: String): List<Int> =
        version.trim().removePrefix("v").removePrefix("V").split('.', '-', '+', ' ').mapNotNull { it.toIntOrNull() }

    /** Whether [latest] is a later version than [current]. Pure, unit tested. */
    fun isNewer(latest: String, current: String): Boolean {
        val a = numbers(latest)
        val b = numbers(current)
        if (a.isEmpty()) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** The version name from GitHub's "latest release" reply. */
    fun parseLatest(reply: String): String? = runCatching {
        Json { ignoreUnknownKeys = true }.parseToJsonElement(reply).jsonObject["tag_name"]?.jsonPrimitive?.content
    }.getOrNull()?.takeIf { numbers(it).isNotEmpty() }

    /**
     * Checks if a day has passed since the last look (or straight away with [force]).
     * @return true if the check ran and got an answer
     */
    suspend fun check(settings: Settings, currentVersion: String, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!force && now - settings.updateCheckedMs() < DAY_MS) return false
        val latest = withContext(Dispatchers.IO) { uk.jj.vigil.TorusLinks.latestVersionNow() } ?: return false
        settings.setUpdateResult(latest, now)
        return true
    }
}
