// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.drive

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.ClipCrypto
import uk.jj.vigil.core.EventRecord
import uk.jj.vigil.core.EventStore
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.Modes
import uk.jj.vigil.core.Settings
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

/** Recordings are encrypted but this phone has not been given the passphrase. */
class NeedsPassphraseException : java.io.IOException("The passphrase for these recordings has not been entered on this phone")

/** Where clip uploads stand, for the camera phone's screen. */
data class UploadStatus(
    val pending: Int = 0,
    val uploading: Boolean = false,
    val message: String? = null,
    /** Clips are being held because uploads are set to Wi-Fi only and the phone is not on Wi-Fi. */
    val waitingForWifi: Boolean = false,
    /** How much of the clip now being sent has gone, 0 to 100, or null when nothing is being sent. */
    val percent: Int? = null,
)

/** Pure wording for upload problems, kept apart from the network code so it can be unit tested. */
object UploadWords {
    /** How far through a file an upload is, as a whole number from 0 to 100. */
    fun percent(sent: Long, total: Long): Int = if (total <= 0) 0 else (sent * 100 / total).toInt().coerceIn(0, 100)

    /**
     * What to tell the user when Drive itself refused something. [code] is the HTTP status, [reason] is
     * Google's short word for it and [step] says what was being done, such as "sending a clip".
     */
    fun refused(code: Int, reason: String?, step: String): String = when {
        reason == "storageQuotaExceeded" || reason == "teamDriveFileLimitExceeded" ->
            "Google Drive is full. Clips are waiting on this phone"
        code == 429 || reason == "userRateLimitExceeded" || reason == "rateLimitExceeded" ->
            "Google Drive is busy. Trying again shortly"
        code >= 500 -> "Google Drive has a fault of its own (code $code). Trying again shortly"
        else -> "Google Drive refused while $step (code $code" + (reason?.let { ", $it" } ?: "") + ")"
    }
}

/** Pure rules for what to clear, kept apart from the network code so they can be unit tested. */
object Retention {
    private const val DAY_MS = 24L * 60 * 60 * 1000

    fun cutoffMs(nowMs: Long, days: Int): Long = nowMs - days.coerceAtLeast(1) * DAY_MS

    /** Index entries that have outlived the retention period (starred ones are kept). */
    fun expired(records: List<EventRecord>, nowMs: Long, days: Int): Set<String> {
        val cutoff = cutoffMs(nowMs, days)
        return records.filter { it.uploaded && !it.starred && it.startMs < cutoff }.mapTo(HashSet()) { it.id }
    }

    /**
     * Uploaded clips whose local copy can go, oldest first, to bring the local folder under [capBytes].
     * Clips not yet uploaded are never chosen.
     */
    fun localCopiesToDrop(records: List<EventRecord>, localSize: (EventRecord) -> Long, capBytes: Long): List<EventRecord> {
        var total = records.sumOf { localSize(it) }
        val out = ArrayList<EventRecord>()
        for (record in records.sortedBy { it.startMs }) {
            if (total <= capBytes) break
            if (!record.uploaded) continue
            val size = localSize(record)
            if (size <= 0) continue
            total -= size
            out += record
        }
        return out
    }

    /**
     * Clips that never reached Drive and have to go, oldest first, because together they take more than
     * [capBytes] on the phone. This only happens when a camera is left signed out, or kept off Wi-Fi with
     * uploads set to Wi-Fi only, for a long time; without it the phone would fill up and stop recording.
     */
    fun unsentToDrop(records: List<EventRecord>, localSize: (EventRecord) -> Long, capBytes: Long): List<EventRecord> {
        val unsent = records.filter { !it.uploaded }.sortedBy { it.startMs }
        var total = unsent.sumOf { localSize(it) }
        val out = ArrayList<EventRecord>()
        for (record in unsent) {
            if (total <= capBytes) break
            total -= localSize(record)
            out += record
        }
        return out
    }
}

/**
 * Sends finished event clips to the user's Google Drive and clears old ones.
 *
 * Folder layout: `Vigil / <camera name> / <yyyy-MM-dd> / <time> <what>.mp4`
 * Clips are plain MP4 files the user can open, share or star in Drive itself. Starred clips are
 * never deleted.
 */
class Uploader(
    private val account: DriveAccount,
    private val settings: Settings,
    private val store: EventStore,
    /** One-line descriptions from the optional AI helper, by event id. */
    private val notes: Map<String, String> = emptyMap(),
    /** Whether the phone is on Wi-Fi (or a cable) right now, for the Wi-Fi only setting. */
    private val onWifi: () -> Boolean = { true },
    /** Whether this phone is set up as a camera. A viewer phone has nothing to send and no folder of its own. */
    private val isCamera: suspend () -> Boolean = { true },
) {
    private var cryptoKey: Triple<String, String, javax.crypto.SecretKey>? = null

    /** The key for this camera's recordings, or null when encryption is off. Worked out once, then kept. */
    private suspend fun keyFor(cfg: CameraConfig): Pair<javax.crypto.SecretKey, ByteArray>? {
        if (!cfg.encryptClips) return null
        val salt = ClipCrypto.unhex(cfg.encSalt)?.takeIf { it.size == ClipCrypto.SALT_BYTES } ?: throw NeedsPassphraseException()
        val passphrase = settings.clipPassphrase(cfg.id) ?: throw NeedsPassphraseException()
        cryptoKey?.let { (p, s, key) -> if (p == passphrase && s == cfg.encSalt) return key to salt }
        val key = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { ClipCrypto.deriveKey(passphrase, salt) }
        cryptoKey = Triple(passphrase, cfg.encSalt, key)
        return key to salt
    }

    /** Uploads a file, sealed first if this camera's recordings are encrypted. */
    private suspend fun send(
        cfg: CameraConfig, file: java.io.File, name: String, mimeType: String, folder: String, labels: Map<String, String>,
        progress: (Long, Long) -> Unit = { _, _ -> },
    ): String {
        val crypto = keyFor(cfg) ?: return account.call { it.upload(file, name, mimeType, folder, labels, progress) }
        val sealed = java.io.File(file.parentFile, file.name + ".sealed")
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                file.inputStream().buffered().use { input ->
                    sealed.outputStream().buffered().use { output -> ClipCrypto.encrypt(input, output, crypto.first, crypto.second) }
                }
            }
            return account.call { it.upload(sealed, "$name.vigil", "application/octet-stream", folder, labels + ("enc" to "1"), progress) }
        } finally {
            sealed.delete()
        }
    }

    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val state = MutableStateFlow(UploadStatus())
    val status: StateFlow<UploadStatus> = state.asStateFlow()

    /** Only one thing talks to the clip folders at a time: an upload pass, or the day's time-lapse. */
    private val work = Mutex()
    private val running = java.util.concurrent.atomic.AtomicBoolean(false)

    private var cameraFolder: Pair<String, String>? = null
    private val dayFolders = HashMap<String, String>()
    private var retentionDay = ""
    /** What is being done right now, in words, so a failure can say where it happened. */
    @Volatile private var step = "getting ready"
    /** Clips Drive has refused outright, by id, and how many times. They are left alone after a few tries. */
    private val refusals = HashMap<String, Int>()

    /** Ask for an upload pass soon (a new clip is ready, the user signed in, or the network came back). */
    fun kick() { signals.trySend(Unit) }

    /**
     * Runs until cancelled. Wakes on [kick] and at least every five minutes.
     *
     * This runs for as long as the app is alive, not only while the camera is watching, so clips recorded
     * before sign-in go up as soon as the user signs in.
     */
    suspend fun run() {
        if (!running.compareAndSet(false, true)) return
        try {
            var backoffMs = 5_000L
            kick()
            while (true) {
                withTimeoutOrNull(5 * 60_000L) { signals.receive() }
                try {
                    work.withLock { pass() }
                    backoffMs = 5_000L
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Upload pass failed", e)
                    val words = friendly(e)
                    UploadLog.add("Stopped while $step: ${detail(e)}")
                    // A folder that has gone (deleted in Drive) is looked up or made again next time.
                    if (e is DriveException && e.notFound) work.withLock { forgetFolders() }
                    state.update { it.copy(uploading = false, percent = null, message = words) }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(5 * 60_000L)
                    kick()
                }
            }
        } finally {
            // Never leave the screen saying "uploading" once nothing is.
            state.update { it.copy(uploading = false, percent = null) }
            running.set(false)
        }
    }

    private suspend fun pass() {
        if (!isCamera()) return
        trimUnsent()
        val waiting = store.pendingUpload()
        val pending = waiting.filter { (refusals[it.id] ?: 0) < MAX_REFUSALS }
        state.update { it.copy(pending = pending.size) }
        val today = DAY.format(Date())
        if (pending.isEmpty() && retentionDay == today) return
        step = "checking the Google sign-in"
        if (!account.ensureToken()) {
            if (waiting.isNotEmpty()) UploadLog.add("${waiting.size} waiting. Not signed in to Google")
            return
        }

        val cfg = settings.currentCamera()
        account.loadEmail()

        // Wi-Fi only: clips stay where they are until the phone is back on Wi-Fi. Tidying up old clips in
        // Drive carries on, because that is a handful of small requests.
        val held = cfg.uploadWifiOnly && !onWifi()
        state.update { it.copy(waitingForWifi = held && pending.isNotEmpty()) }
        if (held && pending.isNotEmpty()) UploadLog.add("${pending.size} waiting for Wi-Fi")

        try {
            if (pending.isNotEmpty() && !held) {
                state.update { it.copy(uploading = true, message = null, percent = null) }
                UploadLog.add("Sending ${pending.size} to Drive")
                step = "finding the camera's folder in Drive"
                val folder = cameraFolderId(cfg)
                for (event in pending) {
                    // The setting or the network can change while a long clip is going up.
                    if (settings.currentCamera().uploadWifiOnly && !onWifi()) {
                        state.update { it.copy(waitingForWifi = true) }
                        UploadLog.add("Paused: no longer on Wi-Fi")
                        break
                    }
                    try {
                        uploadEvent(cfg, event, folder)
                        refusals.remove(event.id)
                    } catch (e: DriveException) {
                        // Something about this one clip that Drive will not take. Do not let it hold up the rest.
                        if (e.code != 400 && e.code != 413) throw e
                        refusals[event.id] = (refusals[event.id] ?: 0) + 1
                        UploadLog.add("Drive would not take one clip (${detail(e)}). Carrying on with the rest")
                    }
                    state.update { it.copy(pending = (it.pending - 1).coerceAtLeast(0), percent = null) }
                }
            }

            if (retentionDay != today) {
                step = "clearing old clips from Drive"
                clearOld(cfg)
                retentionDay = today
            }
            trimLocal()
        } finally {
            state.update { it.copy(uploading = false, percent = null) }
        }
        step = "getting ready"
        state.update { it.copy(message = null, pending = store.pendingUpload().count { (refusals[it.id] ?: 0) < MAX_REFUSALS }) }
    }

    private fun forgetFolders() {
        cameraFolder = null
        dayFolders.clear()
        account.forgetFolders()
    }

    private suspend fun cameraFolderId(cfg: CameraConfig): String {
        val name = cfg.name.trim().ifEmpty { "Camera" }
        cameraFolder?.let { (cachedName, id) -> if (cachedName == name) return id }
        val root = account.rootFolder()
        val id = account.call { it.ensureFolder(name, root) }
        cameraFolder = name to id
        dayFolders.clear()
        return id
    }

    private suspend fun uploadEvent(cfg: CameraConfig, event: EventRecord, cameraFolderId: String) {
        val clip = store.clipFile(event.clipFile)
        if (!clip.exists() || clip.length() == 0L) {
            // Nothing to send (file lost or empty). Drop the entry rather than retry for ever.
            store.remove(setOf(event.id))
            return
        }
        val day = DAY.format(Date(event.startMs))
        step = "finding the day's folder in Drive"
        val folder = dayFolders[day] ?: account.call { it.ensureFolder(day, cameraFolderId) }.also { dayFolders[day] = it }
        val title = TIME.format(Date(event.startMs)) + " " + EventType.headline(event.types).label
        val labels = mapOf(
            "cameraId" to event.cameraId,
            "eventId" to event.id,
            "startMs" to event.startMs.toString(),
            "endMs" to event.endMs.toString(),
            "types" to Modes.typesLabel(event.types),
            // The camera's own calendar day, so a viewer can ask for one day's recordings in one go.
            "day" to day,
        ) + (notes[event.id]?.let { mapOf("note" to it) } ?: emptyMap())

        var thumbId = event.driveThumbId
        val thumb = event.thumbFile?.let { store.clipFile(it) }
        if (thumbId == null && thumb != null && thumb.exists() && thumb.length() > 0) {
            step = "sending a clip's picture"
            thumbId = send(cfg, thumb, "$title.jpg", "image/jpeg", folder, labels + ("vigil" to "thumb"))
            store.update(event.id) { it.copy(driveThumbId = thumbId) }
        }
        step = "sending a clip"
        val megabytes = clip.length() / (1024 * 1024)
        UploadLog.add("Sending clip $title ($megabytes MB)")
        val clipId = send(cfg, clip, "$title.mp4", "video/mp4", folder, labels + ("vigil" to "clip")) { sent, total ->
            val percent = UploadWords.percent(sent, total)
            state.update { if (it.percent == percent) it else it.copy(percent = percent) }
        }
        store.update(event.id) { it.copy(driveFileId = clipId, driveThumbId = thumbId) }
        UploadLog.add("Clip $title is in Drive")
    }

    /**
     * Sends a finished day's time-lapse to that day's folder in Drive.
     * @return false when not signed in, or when waiting for Wi-Fi (try again later)
     */
    suspend fun uploadTimelapse(file: java.io.File, day: String, frames: Int): Boolean = work.withLock {
        if (!account.ensureToken()) return@withLock false
        val cfg = settings.currentCamera()
        if (cfg.uploadWifiOnly && !onWifi()) return@withLock false
        val cameraFolder = cameraFolderId(cfg)
        val folder = dayFolders[day] ?: account.call { it.ensureFolder(day, cameraFolder) }.also { dayFolders[day] = it }
        val labels = mapOf("vigil" to "timelapse", "cameraId" to cfg.id, "day" to day, "frames" to frames.toString())
        // Replace an earlier attempt for the same day rather than leave two.
        val earlier = account.call { it.findByProperties(mapOf("vigil" to "timelapse", "cameraId" to cfg.id, "day" to day)) }
        send(cfg, file, "Time-lapse $day.mp4", "video/mp4", folder, labels)
        for (old in earlier) runCatching { account.call { it.delete(old.id) } }
        UploadLog.add("Time-lapse for $day is in Drive")
        true
    }

    /** Deletes this camera's Drive clips that are past the retention period and not starred. */
    private suspend fun clearOld(cfg: CameraConfig) {
        val now = System.currentTimeMillis()
        val cutoff = Retention.cutoffMs(now, cfg.retentionDays)
        val expired = account.call { it.listExpired(cfg.id, Instant.ofEpochMilli(cutoff).toString()) }
        for (file in expired) account.call { it.delete(file.id) }

        val cutoffDay = DAY.format(Date(cutoff))
        val folder = cameraFolderId(cfg)
        for (dayFolder in account.call { it.listFolders(folder) }) {
            // Only ever remove a day folder that is both old and empty, so starred clips survive.
            val old = DAY_NAME.matches(dayFolder.name) && dayFolder.name < cutoffDay
            if (old && account.call { it.isEmptyFolder(dayFolder.id) }) account.call { it.delete(dayFolder.id) }
        }
        store.remove(Retention.expired(store.events.value, now, cfg.retentionDays))
    }

    /** Frees space on the camera phone once clips are safely in Drive. */
    private fun trimLocal() {
        val drop = Retention.localCopiesToDrop(
            store.events.value,
            localSize = { store.clipFile(it.clipFile).length() },
            capBytes = LOCAL_CLIP_CAP_BYTES,
        )
        drop.forEach { store.clipFile(it.clipFile).delete() }
    }

    /** Keeps clips that cannot leave the phone from filling it. Runs whether or not anyone is signed in. */
    private fun trimUnsent() {
        val drop = Retention.unsentToDrop(
            store.events.value,
            localSize = { store.clipFile(it.clipFile).length() },
            capBytes = UNSENT_CAP_BYTES,
        )
        if (drop.isNotEmpty()) {
            Log.w(TAG, "Dropping ${drop.size} clips that were never uploaded, to make room")
            store.remove(drop.mapTo(HashSet()) { it.id })
        }
    }

    private fun friendly(e: Exception): String = when {
        e is NeedsPassphraseException -> "Type the encryption passphrase in this phone's settings to carry on uploading"
        e is NotSignedInException || (e is DriveException && e.unauthorised) -> "Google sign-in has expired"
        e is DriveException && e.notFound -> "A Vigil folder was removed from Drive. Making it again"
        e is DriveException -> UploadWords.refused(e.code, e.reason, step)
        e is java.net.UnknownHostException || e is java.net.ConnectException ->
            "No connection. Clips will upload when it returns"
        e is java.io.InterruptedIOException -> "Google Drive did not answer. Trying again shortly"
        e is java.io.IOException -> "The connection dropped. Trying again shortly"
        else -> "Upload problem while $step. Trying again shortly"
    }

    /** The plain facts of a failure, for the upload log. */
    private fun detail(e: Exception): String = when (e) {
        is DriveException -> "Drive code ${e.code}" + (e.reason?.let { ", $it" } ?: "")
        else -> e.javaClass.simpleName + (e.message?.let { ": ${it.take(80)}" } ?: "")
    }

    private companion object {
        const val TAG = "VigilUploader"
        const val MAX_REFUSALS = 3
        val DAY_NAME = Regex("""\d{4}-\d{2}-\d{2}""")
        const val LOCAL_CLIP_CAP_BYTES = 1_500L * 1024 * 1024
        /** Room for clips still waiting to reach Drive: about forty full-length ones. */
        const val UNSENT_CAP_BYTES = 8L * 1024 * 1024 * 1024
        val DAY = SimpleDateFormat("yyyy-MM-dd", Locale.UK)
        val TIME = SimpleDateFormat("HH.mm.ss", Locale.UK)
    }
}
