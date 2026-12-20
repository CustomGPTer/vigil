// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.live

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uk.jj.vigil.core.CameraBeacon
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.LinkJson
import uk.jj.vigil.core.LinkLabels
import uk.jj.vigil.core.LiveMessage
import uk.jj.vigil.core.Settings
import uk.jj.vigil.drive.DriveAccount
import uk.jj.vigil.drive.NotSignedInException

/** What the viewer's home screen shows. */
data class CameraList(
    val cameras: List<CameraBeacon> = emptyList(),
    /** Latest still for each camera id. */
    val stills: Map<String, Bitmap> = emptyMap(),
    val loaded: Boolean = false,
    val problem: String? = null,
    val checkedAtMs: Long = 0,
)

/** Finds the user's cameras by reading their "I am here" notes from Drive. */
class ViewerRepo(private val account: DriveAccount, private val settings: Settings) {

    private val mutable = MutableStateFlow(CameraList())
    val list: StateFlow<CameraList> = mutable.asStateFlow()

    private val stillLoadedForSeenMs = HashMap<String, Long>()
    private var restored = false

    fun beacon(cameraId: String): CameraBeacon? = mutable.value.cameras.firstOrNull { it.id == cameraId }

    /** Keeps the list fresh while something is collecting it. Runs until cancelled. */
    suspend fun run() {
        while (true) {
            refresh()
            delay(REFRESH_MS)
        }
    }

    suspend fun refresh() {
        try {
            if (!restored) {
                // Show the cameras remembered from last time straight away, before Drive answers.
                restored = true
                val known = settings.knownCameras()
                if (known.isNotEmpty() && mutable.value.cameras.isEmpty()) mutable.update { it.copy(cameras = known) }
            }
            if (!account.ensureToken()) {
                mutable.update { it.copy(loaded = true, problem = null) }
                return
            }
            val files = account.call { it.findByProperties(mapOf(LinkLabels.KIND to LinkLabels.KIND_CAMERA)) }
            val serverNow = account.api.serverTimeMs
            val beacons = files.mapNotNull { file ->
                val note = runCatching { LinkJson.beacon(String(account.call { it.download(file.id) })) }.getOrNull()
                    ?: return@mapNotNull null
                // Work out how old the note is by Google's clock, then express it on this phone's
                // clock, so a camera whose own clock is wrong is not shown as offline.
                if (serverNow > 0 && file.modifiedMs > 0) {
                    val ageMs = (serverNow - file.modifiedMs).coerceAtLeast(0)
                    note.copy(lastSeenMs = System.currentTimeMillis() - ageMs)
                } else note
            }
                // If a camera was reinstalled it may have left an old note behind; keep the newest per id.
                .groupBy { it.id }.map { (_, notes) -> notes.maxBy { it.lastSeenMs } }
                .sortedWith(compareByDescending<CameraBeacon> { it.lastSeenMs }.thenBy { it.name })
                .take(MAX_CAMERAS)
                .sortedBy { it.name.lowercase() }

            mutable.update { it.copy(cameras = beacons, loaded = true, problem = null, checkedAtMs = System.currentTimeMillis()) }
            settings.setKnownCameras(beacons)

            for (beacon in beacons) {
                val fileId = beacon.snapshotFileId ?: continue
                // The camera only replaces its still every few minutes; do not fetch the same one twice.
                val bucket = beacon.lastSeenMs / STILL_BUCKET_MS
                if (stillLoadedForSeenMs[beacon.id] == bucket && mutable.value.stills.containsKey(beacon.id)) continue
                val bitmap = loadStill(fileId) ?: continue
                stillLoadedForSeenMs[beacon.id] = bucket
                mutable.update { it.copy(stills = it.stills + (beacon.id to bitmap)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSignedInException) {
            mutable.update { it.copy(loaded = true, problem = null) }
        } catch (e: Exception) {
            Log.w(TAG, "Camera list refresh failed", e)
            mutable.update { it.copy(loaded = true, problem = "Could not reach Google Drive. Check your connection") }
        }
    }

    /**
     * Leaves an instruction for a camera in Drive (arm, siren and so on). The camera picks it up
     * within a few seconds. Used when no direct link is up.
     */
    suspend fun sendCommand(cameraId: String, message: LiveMessage) {
        val folder = account.systemFolder()
        account.call {
            it.createFile(
                "command-${System.currentTimeMillis()}.json", "application/json", folder,
                mapOf(LinkLabels.KIND to LinkLabels.KIND_COMMAND, LinkLabels.TO to cameraId),
                LinkJson.encode(message.copy(from = settings.deviceId())).toByteArray(),
            )
        }
    }

    /** Sends changed settings to a camera and shows them here straight away. */
    suspend fun sendConfig(config: CameraConfig) = configLock.withLock {
        val folder = account.systemFolder()
        account.call {
            it.createFile(
                "settings-${System.currentTimeMillis()}.json", "application/json", folder,
                mapOf(LinkLabels.KIND to LinkLabels.KIND_CONFIG, LinkLabels.TO to config.id, LinkLabels.FROM to settings.deviceId()),
                LinkJson.encode(config).toByteArray(),
            )
        }
        mutable.update { list ->
            list.copy(cameras = list.cameras.map { if (it.id == config.id) it.copy(config = config, name = config.name, placement = config.placement) else it })
        }
    }

    /** Sends the user's own recorded warning to a camera, which keeps it and plays it when asked. */
    suspend fun sendVoice(cameraId: String, sound: ByteArray) {
        val folder = account.systemFolder()
        account.call {
            it.createFile(
                "warning-${System.currentTimeMillis()}.m4a", "audio/mp4", folder,
                mapOf(LinkLabels.KIND to LinkLabels.KIND_VOICE, LinkLabels.TO to cameraId, LinkLabels.FROM to settings.deviceId()),
                sound,
            )
        }
    }

    private val configLock = Mutex()

    /** Downloads a camera's current still picture. Returns null if there is none yet. */
    suspend fun loadStill(fileId: String): Bitmap? {
        val bytes = account.call { it.download(fileId) }
        if (bytes.isEmpty()) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private companion object {
        const val TAG = "VigilViewerRepo"
        const val MAX_CAMERAS = 4
        const val REFRESH_MS = 30_000L
        const val STILL_BUCKET_MS = 5L * 60 * 1000
    }
}
