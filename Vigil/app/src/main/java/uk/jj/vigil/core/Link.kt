// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * The small messages Vigil's phones exchange. In the default set-up they travel as tiny files in the
 * user's own Google Drive; once two phones are linked directly they travel over that link instead.
 */

/** A camera's "I am here" note, rewritten about once a minute while it is watching. */
@Serializable
data class CameraBeacon(
    val id: String,
    val name: String,
    val placement: Placement = Placement.INDOOR,
    val armed: Boolean = true,
    val watching: Boolean = true,
    val lastSeenMs: Long = 0,
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val pictureWidth: Int = 0,
    val pictureHeight: Int = 0,
    val recording: Boolean = false,
    val appVersion: String = "",
    /** Drive id of this camera's latest still picture, for tiles and the snapshot fallback. */
    val snapshotFileId: String? = null,
    /** Key for the same-Wi-Fi shortcut. Readable only by the user's own phones, through their Drive. */
    val lanKey: String? = null,
    /** The camera's full settings, so a viewer can show and change them. */
    val config: CameraConfig? = null,
    /** True when a PIN protects the camera phone's own screen. */
    val pinSet: Boolean = false,
    /** True while "pause when home" has stopped all recording. */
    val paused: Boolean = false,
) {
    /** A camera counts as online while its note is fresh. */
    fun isOnline(nowMs: Long): Boolean = watching && nowMs - lastSeenMs in 0..ONLINE_WINDOW_MS

    companion object {
        /** Three missed one-minute notes and a little slack. */
        const val ONLINE_WINDOW_MS = 3L * 60 * 1000 + 30_000
    }
}

/** The viewer's request to start a direct link, and the camera's reply. */
@Serializable
data class SignalOffer(val session: String, val sdp: String, val createdMs: Long, val wantsTalk: Boolean = false) {
    fun isStale(nowMs: Long): Boolean = nowMs - createdMs > MAX_AGE_MS || createdMs - nowMs > MAX_AGE_MS

    companion object {
        /** Generous, because the two phones' clocks may not agree exactly. */
        const val MAX_AGE_MS = 3L * 60 * 1000
    }
}

@Serializable
data class SignalAnswer(val session: String, val sdp: String)

/** A short instruction sent over the direct link once it is up. */
@Serializable
data class LiveMessage(
    val type: String,
    val text: String? = null,
    val on: Boolean? = null,
    /** The viewer phone that sent it. Absent from the web viewer. */
    val from: String? = null,
) {
    companion object {
        const val PING = "ping"
        const val SAY = "say"
        const val TORCH = "torch"
        const val SWITCH_LENS = "lens"
        const val ARM = "arm"
        const val SIREN = "siren"
        const val FLASH = "flash"
        /** Play the camera's warning: the user's own recording if there is one, else the spoken text. */
        const val WARN = "warn"
        const val STATE = "state"
    }
}

/** Labels Vigil puts on its Drive files so each phone can find the ones meant for it. */
object LinkLabels {
    const val KIND = "vigil"
    const val CAMERA_ID = "cameraId"
    /** Short-lived messages addressed to a camera carry its id under this label. */
    const val TO = "to"
    const val CREATED = "createdMs"
    const val SESSION = "session"

    const val KIND_CAMERA = "camera"
    const val KIND_SNAPSHOT = "snapshot"
    const val KIND_OFFER = "offer"
    const val KIND_ANSWER = "answer"
    const val KIND_SNAPSHOT_REQUEST = "snapreq"
    const val KIND_COMMAND = "command"
    const val KIND_CONFIG = "config"
    const val KIND_PRESENCE = "presence"
    const val KIND_ALERT = "alert"
    const val KIND_ALERT_PICTURE = "alertpic"
    const val KIND_PHONE = "phone"
    /** The user's own recorded warning, on its way to a camera. */
    const val KIND_VOICE = "voice"
    /** Which viewer phone left a note, so a camera can check that phone's role. */
    const val FROM = "from"
}

object LinkJson {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(value: CameraBeacon): String = json.encodeToString(value)
    fun encode(value: SignalOffer): String = json.encodeToString(value)
    fun encode(value: SignalAnswer): String = json.encodeToString(value)
    fun encode(value: LiveMessage): String = json.encodeToString(value)

    fun beacon(text: String): CameraBeacon? = runCatching { json.decodeFromString<CameraBeacon>(text) }.getOrNull()
    fun offer(text: String): SignalOffer? = runCatching { json.decodeFromString<SignalOffer>(text) }.getOrNull()
    fun answer(text: String): SignalAnswer? = runCatching { json.decodeFromString<SignalAnswer>(text) }.getOrNull()
    fun message(text: String): LiveMessage? = runCatching { json.decodeFromString<LiveMessage>(text) }.getOrNull()

    fun encode(value: CameraConfig): String = json.encodeToString(value)
    fun config(text: String): CameraConfig? = runCatching { json.decodeFromString<CameraConfig>(text) }.getOrNull()
}

/**
 * When the camera should send still pictures. Pure rules, unit tested.
 *
 * Stills are sent quickly while a viewer has asked for them (the fallback when a direct link cannot
 * be made) and otherwise only occasionally, to keep the tiles on the viewer's home screen fresh
 * without using much data.
 */
class SnapshotSchedule(
    private val fastIntervalMs: Long = 3_000,
    private val idleIntervalMs: Long = 5L * 60 * 1000,
) {
    private var wantedUntilMs = 0L
    private var lastSentMs = Long.MIN_VALUE / 2

    /** A viewer wants stills until [untilMs]. Requests far in the future are capped. */
    fun request(untilMs: Long, nowMs: Long) {
        val capped = minOf(untilMs, nowMs + MAX_REQUEST_MS)
        if (capped > wantedUntilMs) wantedUntilMs = capped
    }

    fun isFast(nowMs: Long): Boolean = nowMs < wantedUntilMs

    fun isDue(nowMs: Long): Boolean {
        val interval = if (isFast(nowMs)) fastIntervalMs else idleIntervalMs
        return nowMs - lastSentMs >= interval
    }

    fun markSent(nowMs: Long) { lastSentMs = nowMs }

    companion object {
        const val MAX_REQUEST_MS = 2L * 60 * 1000
    }
}
