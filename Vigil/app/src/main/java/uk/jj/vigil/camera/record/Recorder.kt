// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.record

import android.graphics.Bitmap
import android.media.MediaFormat
import android.os.StatFs
import android.util.Log
import uk.jj.vigil.camera.encode.EncodedSample
import uk.jj.vigil.camera.encode.EncoderSink
import uk.jj.vigil.camera.encode.SampleRing
import uk.jj.vigil.core.EventRecord
import uk.jj.vigil.core.EventStore
import uk.jj.vigil.core.EventType
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Receives every compressed frame and does three things with it:
 *
 *  1. keeps the last few seconds in memory (the pre-roll),
 *  2. writes the rolling non-stop recording to the camera phone in one-minute files, if that is switched on,
 *  3. writes an event clip while something is being detected, cutting it into files no larger than the size chosen in settings.
 *
 * Everything runs on one private thread so files are never written from two places at once.
 */
class Recorder(
    private val cameraId: String,
    private val store: EventStore,
    private val rollingDir: File,
    private val rollingCapBytes: () -> Long,
    private val onEventStarted: (id: String, types: Set<EventType>) -> Unit,
    private val onEventTypes: (id: String, types: Set<EventType>) -> Unit,
    /**
     * A clip file was closed. [record] is null if the file could not be saved. [continuing] is true when the
     * event is still going on and has carried straight on into a new file.
     */
    private val onEventFinished: (record: EventRecord?, continuing: Boolean) -> Unit,
    private val onError: (Throwable) -> Unit,
) : EncoderSink {

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "vigil-recorder") }
    private val ring = SampleRing(PRE_ROLL_US)
    private val policy = ClipPolicy()

    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null

    private var rolling: Mp4Writer? = null
    private var rollingStartedUs = 0L
    private var rollingEnabled = true

    private var clip: Mp4Writer? = null
    private var clipId = ""
    private var clipStartWallMs = 0L
    private var clipThumb: String? = null
    private var clipThumbIsObject = false

    @Volatile var isRecordingEvent = false
        private set

    /** Sets the largest size one clip file may reach, in MB. Takes effect on the file being written too. */
    fun setMaxClipMb(limitMb: Int) {
        policy.maxBytes = ClipPolicy.cutBytesFor(limitMb)
    }

    // ------------------------------------------------------------------------ encoder callbacks

    override fun onVideoFormat(format: MediaFormat) = post {
        // A new format means a new encoder (for example the phone was turned). Start fresh files.
        forceFinish()
        closeRolling()
        ring.clear()
        videoFormat = format
    }

    override fun onAudioFormat(format: MediaFormat) = post {
        audioFormat = format
    }

    override fun onSample(sample: EncodedSample) = post {
        if (videoFormat == null) return@post
        ring.add(sample)
        writeRolling(sample)
        val isVideo = sample.track == EncodedSample.Track.VIDEO
        val now = System.currentTimeMillis()
        // A file that has reached its limit while things are still happening is cut here, on a key frame,
        // so the next file starts with this very frame: no gap and nothing recorded twice.
        val current = clip
        if (isVideo && sample.keyFrame && current != null && policy.shouldSplit(now, current.bytes)) rollOver(now)
        clip?.write(sample)
        if (isVideo) {
            val action = policy.onTick(now, clip?.bytes ?: 0)
            if (action is ClipPolicy.Action.Stop) finishClip(action.types)
        }
    }

    override fun onEncoderError(error: Throwable) = onError(error)

    // ------------------------------------------------------------------------------- controls

    /** Something was detected. Starts a clip (with pre-roll) or extends the one in progress. */
    fun trigger(types: Set<EventType>, thumbnail: Bitmap?) = post {
        if (types.isEmpty()) return@post
        val format = videoFormat ?: return@post
        val now = System.currentTimeMillis()
        val hasObject = types.any { it != EventType.MOTION }
        val before = policy.currentTypes.size
        when (policy.onDetection(types, now)) {
            ClipPolicy.Action.Start -> startClip(format, now, thumbnail, hasObject, types)
            else -> {
                if (thumbnail != null && hasObject && !clipThumbIsObject && clip != null) {
                    // Prefer a thumbnail that shows the person, pet or vehicle over plain movement.
                    saveThumb(thumbnail)
                    clipThumbIsObject = true
                }
                // Something new was recognised during the clip: let listeners know so an alert can be upgraded.
                if (clip != null && policy.currentTypes.size > before) onEventTypes(clipId, policy.currentTypes.toSet())
            }
        }
    }

    /** Audio stopped or its settings changed; later files are written without an audio track. */
    fun clearAudioFormat() = post {
        audioFormat = null
        closeRolling()
    }

    /** Close the clip in progress, if any (camera disarmed or stopping). */
    fun stopEvent() = post { forceFinish() }

    fun setRollingEnabled(enabled: Boolean) = post {
        rollingEnabled = enabled
        if (!enabled) closeRolling()
    }

    /** The rolling recording has been switched off in settings: stop it and give the space back. */
    fun clearRolling() = post {
        rollingEnabled = false
        closeRolling()
        runCatching { rollingDir.deleteRecursively() }
    }

    fun release() {
        post {
            forceFinish()
            closeRolling()
            ring.clear()
        }
        executor.shutdown()
        runCatching { executor.awaitTermination(4, TimeUnit.SECONDS) }
    }

    // ---------------------------------------------------------------------------- event clips

    /**
     * Opens a new clip file. A [continuation] carries on from the file just closed, so it has no lead-in
     * and is not announced as a new event.
     * @return true when the file was opened
     */
    private fun startClip(
        format: MediaFormat, now: Long, thumbnail: Bitmap?, hasObject: Boolean, types: Set<EventType>,
        continuation: Boolean = false,
    ): Boolean {
        val preRoll = if (continuation) emptyList() else ring.snapshot()
        clipId = "evt_" + STAMP.get()!!.format(Date(now))
        val file = store.clipFile("$clipId.mp4")
        val writer = try {
            Mp4Writer(file, format, audioFormat)
        } catch (t: Throwable) {
            Log.e(TAG, "Could not start clip", t)
            policy.forceStop(now)
            isRecordingEvent = false
            onError(t)
            return false
        }
        preRoll.forEach { writer.write(it) }
        val preRollMs = if (preRoll.isEmpty()) 0 else (preRoll.last().ptsUs - preRoll.first().ptsUs) / 1000
        clipStartWallMs = now - preRollMs
        clip = writer
        clipThumb = null
        clipThumbIsObject = false
        if (thumbnail != null) {
            saveThumb(thumbnail)
            clipThumbIsObject = hasObject
        }
        isRecordingEvent = true
        if (!continuation) onEventStarted(clipId, types)
        return true
    }

    /** Closes the file in progress and carries the same event on in a new one. */
    private fun rollOver(now: Long) {
        val format = videoFormat ?: return
        val stop = policy.split(now)
        val earlierThumb = clipThumb
        val earlierThumbIsObject = clipThumbIsObject
        val record = closeClip(stop.types)
        val carriedOn = startClip(format, now, thumbnail = null, hasObject = false, types = stop.types, continuation = true)
        if (carriedOn && earlierThumb != null) {
            // The new file shows the same scene, so it borrows the picture from the one before.
            val name = "$clipId.jpg"
            if (runCatching { store.clipFile(earlierThumb).copyTo(store.clipFile(name), overwrite = true) }.isSuccess) {
                clipThumb = name
                clipThumbIsObject = earlierThumbIsObject
            }
        }
        onEventFinished(record, carriedOn)
    }

    private fun forceFinish() {
        val action = policy.forceStop(System.currentTimeMillis())
        finishClip(if (action is ClipPolicy.Action.Stop) action.types else emptySet())
    }

    private fun finishClip(types: Set<EventType>) {
        if (clip == null) return
        onEventFinished(closeClip(types), false)
    }

    /** Closes the file in progress and adds it to the index. Returns null if no playable file was produced. */
    private fun closeClip(types: Set<EventType>): EventRecord? {
        val writer = clip ?: return null
        clip = null
        isRecordingEvent = false
        val ok = writer.close()
        if (!ok) {
            clipThumb?.let { store.clipFile(it).delete() }
            return null
        }
        val record = EventRecord(
            id = clipId,
            cameraId = cameraId,
            startMs = clipStartWallMs,
            endMs = clipStartWallMs + writer.durationUs / 1000,
            types = types.ifEmpty { setOf(EventType.MOTION) },
            clipFile = writer.file.name,
            thumbFile = clipThumb,
            sizeBytes = writer.file.length(),
        )
        store.add(record)
        return record
    }

    private fun saveThumb(bitmap: Bitmap) {
        val name = "$clipId.jpg"
        try {
            FileOutputStream(store.clipFile(name)).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            clipThumb = name
        } catch (t: Throwable) {
            Log.w(TAG, "Thumbnail not saved", t)
        }
    }

    // ------------------------------------------------------------------------ rolling recording

    private fun writeRolling(sample: EncodedSample) {
        if (!rollingEnabled) return
        val format = videoFormat ?: return
        val isKey = sample.track == EncodedSample.Track.VIDEO && sample.keyFrame
        if (isKey && (rolling == null || sample.ptsUs - rollingStartedUs >= SEGMENT_US)) {
            closeRolling()
            if (!makeRoom()) return
            val now = Date()
            val dayDir = File(rollingDir, DAY.get()!!.format(now)).apply { mkdirs() }
            rolling = try {
                Mp4Writer(File(dayDir, TIME.get()!!.format(now) + ".mp4"), format, audioFormat)
            } catch (t: Throwable) {
                Log.w(TAG, "Rolling segment not started", t)
                null
            }
            rollingStartedUs = sample.ptsUs
        }
        rolling?.write(sample)
    }

    private fun closeRolling() {
        rolling?.close()
        rolling = null
    }

    /** Deletes the oldest rolling files until we are inside the cap and the phone has free space. */
    private fun makeRoom(): Boolean {
        rollingDir.mkdirs()
        val files = rollingDir.walkTopDown().filter { it.isFile && it.extension == "mp4" }.sortedBy { it.lastModified() }.toMutableList()
        var total = files.sumOf { it.length() }
        val cap = rollingCapBytes()
        while (files.isNotEmpty() && (total > cap || freeBytes() < MIN_FREE_BYTES)) {
            val oldest = files.removeAt(0)
            total -= oldest.length()
            oldest.delete()
        }
        rollingDir.listFiles()?.forEach { if (it.isDirectory && it.list().isNullOrEmpty()) it.delete() }
        return freeBytes() >= MIN_FREE_BYTES / 2
    }

    private fun freeBytes(): Long = runCatching { StatFs(rollingDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)

    private fun post(block: () -> Unit) {
        if (executor.isShutdown) return
        try {
            executor.execute {
                try {
                    block()
                } catch (t: Throwable) {
                    Log.e(TAG, "Recorder task failed", t)
                    onError(t)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Shutting down.
        }
    }

    private companion object {
        const val TAG = "VigilRecorder"
        const val PRE_ROLL_US = 5_000_000L
        const val SEGMENT_US = 60_000_000L
        const val MIN_FREE_BYTES = 1_500L * 1024 * 1024

        // SimpleDateFormat is not thread safe; all use is on the recorder thread but stay defensive.
        val STAMP = ThreadLocal.withInitial { SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.UK) }
        val DAY = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd", Locale.UK) }
        val TIME = ThreadLocal.withInitial { SimpleDateFormat("HH-mm-ss", Locale.UK) }
    }
}
