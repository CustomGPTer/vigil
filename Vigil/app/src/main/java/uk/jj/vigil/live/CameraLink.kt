// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.live

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.BatteryManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import uk.jj.vigil.BuildConfig
import uk.jj.vigil.camera.CameraEngine
import uk.jj.vigil.camera.Deterrents
import uk.jj.vigil.camera.EngineHub
import uk.jj.vigil.core.CameraBeacon
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.LinkJson
import uk.jj.vigil.core.LinkLabels
import uk.jj.vigil.core.LiveMessage
import uk.jj.vigil.core.PhoneRole
import uk.jj.vigil.core.Settings
import uk.jj.vigil.core.SnapshotSchedule
import uk.jj.vigil.drive.DriveAccount
import uk.jj.vigil.drive.DriveException
import uk.jj.vigil.drive.DriveFile
import uk.jj.vigil.drive.NotSignedInException
import java.io.ByteArrayOutputStream

/**
 * Keeps the camera phone reachable using nothing but the user's own Google Drive (the default
 * connection mode). About once a minute it rewrites a small "I am here" note; every few seconds it
 * looks for a viewer's request to link up, or for a request for still pictures.
 */
class CameraLink(
    private val context: Context,
    private val account: DriveAccount,
    private val settings: Settings,
    private val engine: CameraEngine,
    private val live: CameraLive,
    private val phones: PhoneRegistry,
    private val onInstruction: (LiveMessage) -> Unit,
) {
    private var phonesReadMs = 0L
    private var beaconFileId: String? = null
    private var snapshotFileId: String? = null
    private var lastBeaconMs = 0L
    private var lastBeacon: CameraBeacon? = null
    private val snapshots = SnapshotSchedule()
    private val requestsSeen = HashMap<String, Long>()
    private var lanKey: String? = null
    private val presence = HashMap<String, Pair<Long, Boolean>>()
    private var pinSet = false

    /** Runs until cancelled. */
    suspend fun run() {
        var failures = 0
        while (true) {
            try {
                if (account.ensureToken()) {
                    pass()
                    failures = 0
                } else {
                    // Not signed in. Look again in half a minute rather than every few seconds.
                    delay(SIGNED_OUT_WAIT_MS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotSignedInException) {
                // Nothing to do until the user signs in.
            } catch (e: Exception) {
                failures++
                Log.w(TAG, "Link pass failed", e)
                if (e is DriveException && e.notFound) forgetFiles()
            }
            // Back off when Drive is unreachable so a dead connection is not hammered.
            delay(if (failures == 0) POLL_MS else (POLL_MS * (1 + failures)).coerceAtMost(60_000))
        }
    }

    /** Tells viewers straight away that this camera has stopped. Best effort. */
    suspend fun sayGoodbye() {
        val id = beaconFileId ?: return
        val last = lastBeacon ?: return
        runCatching {
            val note = last.copy(watching = false, lastSeenMs = System.currentTimeMillis(), recording = false)
            account.call { it.updateContent(id, JSON, LinkJson.encode(note).toByteArray()) }
        }
    }

    private suspend fun pass() {
        val cfg = settings.currentCamera()
        val now = System.currentTimeMillis()
        if (lanKey == null) lanKey = settings.lanKey()
        pinSet = settings.pinHash.first() != null
        ensureFiles(cfg)

        val state = EngineHub.state.value
        val current = buildBeacon(cfg, now)
        val changed = lastBeacon?.let {
            it.armed != current.armed || it.paused != current.paused || it.recording != current.recording ||
                it.config != current.config || it.pinSet != current.pinSet
        } ?: true
        if (changed || now - lastBeaconMs >= BEACON_MS) {
            account.call { it.updateContent(beaconFileId!!, JSON, LinkJson.encode(current).toByteArray()) }
            lastBeacon = current
            lastBeaconMs = now
        }

        // One query finds every short-lived message addressed to this camera.
        // Who may do what: the household's phones and their roles, re-read once a minute.
        if (now - phonesReadMs >= PHONES_MS) {
            phonesReadMs = now
            runCatching { phones.refresh(join = false) }
        }

        // Oldest first, so when two settings changes arrive together the newer one is applied last.
        val inbox = account.call { it.findByProperties(mapOf(LinkLabels.TO to cfg.id)) }.sortedBy { it.modifiedMs }
        requestsSeen.keys.retainAll(inbox.mapTo(HashSet()) { it.id })
        for (file in inbox) {
            when (file.properties[LinkLabels.KIND]) {
                LinkLabels.KIND_OFFER -> answer(file)
                LinkLabels.KIND_SNAPSHOT_REQUEST -> {
                    // Timed from when this phone first saw the request, so the viewer's clock does not matter.
                    val firstSeen = requestsSeen.getOrPut(file.id) {
                        snapshots.request(now + REQUEST_LENGTH_MS, now)
                        now
                    }
                    if (now - firstSeen > REQUEST_EXPIRY_MS) {
                        requestsSeen.remove(file.id)
                        deleteQuietly(file.id)
                    }
                }
                LinkLabels.KIND_COMMAND -> {
                    // An instruction sent while no direct link was up (arm, siren and so on).
                    val message = runCatching { LinkJson.message(String(account.call { it.download(file.id) })) }.getOrNull()
                    deleteQuietly(file.id)
                    if (message != null) onInstruction(message)
                }
                LinkLabels.KIND_CONFIG -> {
                    // Settings changed on a viewer phone. The camera's own identity is never replaced.
                    val incoming = runCatching { LinkJson.config(String(account.call { it.download(file.id) })) }.getOrNull()
                    deleteQuietly(file.id)
                    // Settings may only be changed from a phone with full control. A phone this camera
                    // has not heard of may simply be new, so look once more before deciding.
                    val sender = file.properties[LinkLabels.FROM]
                    if (sender != null && !phones.knows(sender)) runCatching { phones.refresh(join = false) }
                    val allowed = phones.roleOf(sender) == PhoneRole.FULL
                    if (incoming != null && allowed) settings.updateCamera { mine -> incoming.copy(id = mine.id) }
                }
                LinkLabels.KIND_VOICE -> {
                    // The user's own recorded warning, sent from a viewer phone with full control.
                    val sender = file.properties[LinkLabels.FROM]
                    if (sender != null && !phones.knows(sender)) runCatching { phones.refresh(join = false) }
                    if (phones.roleOf(sender) == PhoneRole.FULL) {
                        val sound = runCatching { account.call { it.download(file.id) } }.getOrNull()
                        if (sound != null && sound.size in 1..MAX_VOICE_BYTES) {
                            val target = Deterrents.warningFile(context)
                            val partial = java.io.File(target.parentFile, target.name + ".part")
                            partial.writeBytes(sound)
                            if (!partial.renameTo(target)) partial.delete()
                        }
                    }
                    deleteQuietly(file.id)
                }
                LinkLabels.KIND_PRESENCE -> {
                    // A standing note from each viewer phone saying whether its owner is at home.
                    val known = presence[file.id]
                    if (known == null || known.first != file.modifiedMs) {
                        val home = runCatching { String(account.call { it.download(file.id) }).contains("\"home\":true") }.getOrNull()
                        if (home != null) {
                            presence[file.id] = file.modifiedMs to home
                            // Somebody at home is enough to count as "home".
                            val anyoneHome = presence.values.any { it.second }
                            settings.setOwnerHome(anyoneHome)
                            engine.setOwnerHome(anyoneHome)
                        }
                    }
                }
                LinkLabels.KIND_ANSWER -> {
                    // An answer nobody collected. Clear it away after a minute.
                    val created = file.properties[LinkLabels.CREATED]?.toLongOrNull() ?: 0
                    if (now - created > 60_000) deleteQuietly(file.id)
                }
            }
        }

        // A viewer phone that has removed its home location takes its note away; stop counting it.
        val live = inbox.mapTo(HashSet()) { it.id }
        if (presence.keys.any { it !in live }) {
            presence.keys.retainAll(live)
            val anyoneHome = if (presence.isEmpty()) null else presence.values.any { it.second }
            settings.setOwnerHome(anyoneHome)
            engine.setOwnerHome(anyoneHome)
        }

        // While paused for privacy, a still is only sent when a viewer is actively asking for one.
        val wanted = if (state.paused) snapshots.isFast(now) else (snapshots.isDue(now) || snapshots.isFast(now))
        if (state.running && wanted) {
            // Asking for a still also keeps them coming, so the next pass always has a fresh one.
            val picture = engine.freshStill(maxAgeMs = 3_000)
            if (picture != null && snapshots.isDue(now)) {
                account.call { it.updateContent(snapshotFileId!!, "image/jpeg", jpeg(picture)) }
                snapshots.markSent(now)
            }
        }
    }

    private suspend fun answer(file: DriveFile) {
        val offer = runCatching { LinkJson.offer(String(account.call { it.download(file.id) })) }.getOrNull()
        deleteQuietly(file.id)
        if (offer == null || offer.isStale(System.currentTimeMillis())) return
        val reply = live.accept(offer) ?: return
        val cameraId = file.properties[LinkLabels.TO].orEmpty()
        account.call {
            it.createFile(
                name = "answer-${offer.session}.json",
                mimeType = JSON,
                parentId = account.systemFolder(),
                properties = mapOf(
                    LinkLabels.KIND to LinkLabels.KIND_ANSWER,
                    LinkLabels.SESSION to offer.session,
                    LinkLabels.TO to cameraId,
                    LinkLabels.CREATED to System.currentTimeMillis().toString(),
                ),
                content = LinkJson.encode(reply).toByteArray(),
            )
        }
    }

    /** Finds this camera's two standing files in Drive, creating them the first time. */
    private suspend fun ensureFiles(cfg: CameraConfig) {
        if (beaconFileId != null && snapshotFileId != null) return
        val folder = account.systemFolder()
        suspend fun existing(kind: String): String? = account.call {
            it.findByProperties(mapOf(LinkLabels.KIND to kind, LinkLabels.CAMERA_ID to cfg.id))
        }.firstOrNull()?.id

        snapshotFileId = existing(LinkLabels.KIND_SNAPSHOT) ?: account.call {
            it.createFile(
                "snapshot-${cfg.id}.jpg", "image/jpeg", folder,
                mapOf(LinkLabels.KIND to LinkLabels.KIND_SNAPSHOT, LinkLabels.CAMERA_ID to cfg.id),
                ByteArray(0),
            )
        }
        beaconFileId = existing(LinkLabels.KIND_CAMERA) ?: account.call {
            it.createFile(
                "camera-${cfg.id}.json", JSON, folder,
                mapOf(LinkLabels.KIND to LinkLabels.KIND_CAMERA, LinkLabels.CAMERA_ID to cfg.id),
                LinkJson.encode(buildBeacon(cfg, System.currentTimeMillis())).toByteArray(),
            )
        }
    }

    private fun forgetFiles() {
        // A file was deleted from Drive by hand. Look them up again (and recreate) next pass.
        beaconFileId = null
        snapshotFileId = null
    }

    private fun buildBeacon(cfg: CameraConfig, now: Long): CameraBeacon {
        val state = EngineHub.state.value
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        return CameraBeacon(
            id = cfg.id,
            name = cfg.name,
            placement = cfg.placement,
            // Whether it is armed right now, which a timetable or arm-when-away may decide.
            armed = state.armed,
            paused = state.paused,
            watching = state.running,
            lastSeenMs = now,
            batteryPercent = if (level >= 0 && scale > 0) level * 100 / scale else null,
            charging = battery?.let { plugged != 0 },
            pictureWidth = state.pictureSize?.width ?: 0,
            pictureHeight = state.pictureSize?.height ?: 0,
            recording = state.recordingEvent,
            appVersion = BuildConfig.VERSION_NAME,
            snapshotFileId = snapshotFileId,
            lanKey = lanKey,
            config = cfg,
            pinSet = pinSet,
        )
    }

    private fun jpeg(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream(48 * 1024).also { bitmap.compress(Bitmap.CompressFormat.JPEG, 72, it) }.toByteArray()

    private suspend fun deleteQuietly(fileId: String) {
        runCatching { account.call { it.delete(fileId) } }
    }

    private companion object {
        const val TAG = "VigilCameraLink"
        const val JSON = "application/json"
        const val POLL_MS = 4_000L
        const val BEACON_MS = 60_000L
        const val PHONES_MS = 60_000L
        const val MAX_VOICE_BYTES = 2 * 1024 * 1024
        const val SIGNED_OUT_WAIT_MS = 26_000L
        const val REQUEST_LENGTH_MS = 40_000L
        const val REQUEST_EXPIRY_MS = 90_000L
    }
}
