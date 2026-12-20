// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.live

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import uk.jj.vigil.core.Alert
import uk.jj.vigil.core.AlertRules
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.LinkLabels
import uk.jj.vigil.core.Settings
import uk.jj.vigil.drive.DriveAccount
import uk.jj.vigil.drive.NotSignedInException
import java.io.ByteArrayOutputStream

/**
 * Tells the user's viewer phones that something has happened, the moment it starts and without
 * waiting for the clip. Each alert is a tiny note in the user's Drive with a still picture beside it;
 * the viewer's checker picks it up within seconds.
 */
class AlertPublisher(
    private val account: DriveAccount,
    private val settings: Settings,
    /** Called once for each new alert, whether or not Drive can be reached (used for webhooks). */
    private val onNewAlert: suspend (Alert) -> Unit = {},
) {

    private class Pending(val id: String, val types: Set<EventType>, val picture: Bitmap?, val isEvent: Boolean, val noteOnly: Boolean = false)

    private val notes = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val announced = LinkedHashSet<String>()
    private class Sent(val fileId: String, val pictureFileId: String?, val types: Set<EventType>, val atMs: Long)

    private val queue = Channel<Pending>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val sent = LinkedHashMap<String, Sent>()
    private val lastNotice = HashMap<EventType, Long>()
    private var lastCleanupMs = 0L

    /** An event clip started, or more was recognised in it. */
    fun event(id: String, types: Set<EventType>, picture: Bitmap?) {
        queue.trySend(Pending(id, types, picture, isEvent = true))
    }

    /** Something with no clip of its own: tamper, behaviour or phone health. */
    fun notice(type: EventType, picture: Bitmap?) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lastNotice) {
            val previous = lastNotice[type]
            if (previous != null && now - previous < NOTICE_COOLDOWN_MS) return
            lastNotice[type] = now
        }
        queue.trySend(Pending("note_${type.name.lowercase()}_${System.currentTimeMillis()}", setOf(type), picture, isEvent = false))
    }

    /** The AI helper's one-line description for an event. Added to the alert already sent, quietly. */
    fun note(id: String, text: String) {
        notes[id] = text
        while (notes.size > 60) notes.remove(notes.keys.first())
        queue.trySend(Pending(id, emptySet(), null, isEvent = true, noteOnly = true))
    }

    /** Runs until cancelled. */
    suspend fun run() {
        for (pending in queue) {
            try {
                announce(pending)
                if (account.ensureToken()) {
                    publish(pending)
                    cleanUpOccasionally()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotSignedInException) {
                // No Drive, no alerts. The clip is still recorded on the phone.
            } catch (e: Exception) {
                Log.w(TAG, "Alert not sent", e)
            }
        }
    }

    /** Tells anything outside Drive (a webhook) about a new alert, once. */
    private suspend fun announce(pending: Pending) {
        if (pending.noteOnly || pending.id in announced) return
        val cfg = settings.currentCamera()
        if (AlertRules.alertable(cfg, pending.types).isEmpty()) return
        announced += pending.id
        while (announced.size > 100) announced.remove(announced.first())
        runCatching { onNewAlert(build(cfg, pending, null, System.currentTimeMillis())) }
    }

    private suspend fun publish(pending: Pending) {
        val cfg = settings.currentCamera()
        if (pending.noteOnly) {
            // If the alert itself has not gone yet, the note travels with it when it does.
            val earlier = sent[pending.id] ?: return
            val alert = build(cfg, Pending(pending.id, earlier.types, null, isEvent = true), earlier.pictureFileId, earlier.atMs)
            account.call { it.updateContent(earlier.fileId, JSON, Alert.encode(alert).toByteArray()) }
            return
        }
        if (AlertRules.alertable(cfg, pending.types).isEmpty()) return

        val earlier = sent[pending.id]
        if (earlier != null) {
            // Already told. Tell again only if it has turned into something more important.
            if (!AlertRules.escalated(cfg, earlier.types, pending.types)) return
            val alert = build(cfg, pending, earlier.pictureFileId, earlier.atMs)
            account.call { it.updateContent(earlier.fileId, JSON, Alert.encode(alert).toByteArray()) }
            sent[pending.id] = Sent(earlier.fileId, earlier.pictureFileId, pending.types, earlier.atMs)
            return
        }

        val folder = account.systemFolder()
        // With encrypted recordings switched on, no plain picture is left in Drive beside the alert.
        val pictureId = pending.picture?.takeIf { !cfg.encryptClips }?.let { picture ->
            runCatching {
                account.call {
                    it.createFile(
                        "alert-${pending.id}.jpg", "image/jpeg", folder,
                        mapOf(LinkLabels.KIND to LinkLabels.KIND_ALERT_PICTURE, LinkLabels.CAMERA_ID to cfg.id),
                        jpeg(picture),
                    )
                }
            }.getOrNull()
        }
        val atMs = System.currentTimeMillis()
        val alert = build(cfg, pending, pictureId, atMs)
        val fileId = account.call {
            it.createFile(
                "alert-${pending.id}.json", JSON, folder,
                mapOf(LinkLabels.KIND to LinkLabels.KIND_ALERT, LinkLabels.CAMERA_ID to cfg.id),
                Alert.encode(alert).toByteArray(),
            )
        }
        if (pending.isEvent) {
            sent[pending.id] = Sent(fileId, pictureId, pending.types, atMs)
            while (sent.size > 50) sent.remove(sent.keys.first())
        }
    }

    private fun build(cfg: CameraConfig, pending: Pending, pictureId: String?, atMs: Long) = Alert(
        id = pending.id,
        cameraId = cfg.id,
        cameraName = cfg.name,
        types = pending.types,
        atMs = atMs,
        pictureFileId = pictureId,
        critical = AlertRules.isCritical(cfg, pending.types),
        note = notes[pending.id],
    )

    /** Alerts are only useful for a day; after that the clip in Drive is the record. */
    private suspend fun cleanUpOccasionally() {
        val now = SystemClock.elapsedRealtime()
        if (lastCleanupMs != 0L && now - lastCleanupMs < CLEANUP_EVERY_MS) return
        lastCleanupMs = now
        val cameraId = settings.currentCamera().id
        for (kind in listOf(LinkLabels.KIND_ALERT, LinkLabels.KIND_ALERT_PICTURE)) {
            val files = account.call { it.findByProperties(mapOf(LinkLabels.KIND to kind, LinkLabels.CAMERA_ID to cameraId)) }
            val serverNow = account.api.serverTimeMs
            if (serverNow <= 0) return
            for (file in files) {
                if (file.modifiedMs > 0 && serverNow - file.modifiedMs > KEEP_MS) runCatching { account.call { it.delete(file.id) } }
            }
        }
    }

    private fun jpeg(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream(48 * 1024).also { bitmap.compress(Bitmap.CompressFormat.JPEG, 75, it) }.toByteArray()

    private companion object {
        const val TAG = "VigilAlerts"
        const val JSON = "application/json"
        const val NOTICE_COOLDOWN_MS = 5L * 60 * 1000
        const val CLEANUP_EVERY_MS = 60L * 60 * 1000
        const val KEEP_MS = 24L * 60 * 60 * 1000
    }
}
