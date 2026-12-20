// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.record

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import uk.jj.vigil.camera.encode.EncodedSample
import java.io.File
import java.nio.ByteBuffer

/**
 * Writes compressed frames into one MP4 file. The file always starts on a video key frame and its
 * clock starts at zero, whatever the encoder's own timestamps are.
 */
class Mp4Writer(val file: File, videoFormat: MediaFormat, audioFormat: MediaFormat?) {

    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val videoTrack: Int
    private val audioTrack: Int
    private val info = MediaCodec.BufferInfo()
    private var baseUs = -1L
    private var lastVideoUs = -1L
    private var lastAudioUs = -1L
    private var closed = false

    var videoFrames = 0
        private set
    /** How much picture and sound has been written, which is very nearly the size of the file. */
    var bytes = 0L
        private set
    var firstPtsUs = -1L
        private set
    var lastPtsUs = -1L
        private set

    init {
        try {
            videoTrack = muxer.addTrack(videoFormat)
            audioTrack = if (audioFormat != null) muxer.addTrack(audioFormat) else -1
            muxer.start()
        } catch (t: Throwable) {
            runCatching { muxer.release() }
            file.delete()
            throw t
        }
    }

    val durationUs: Long get() = if (firstPtsUs < 0) 0 else lastPtsUs - firstPtsUs

    fun write(sample: EncodedSample) {
        if (closed) return
        try {
            if (sample.track == EncodedSample.Track.VIDEO) {
                if (baseUs < 0) {
                    if (!sample.keyFrame) return
                    baseUs = sample.ptsUs
                    firstPtsUs = sample.ptsUs
                }
                val pts = maxOf(sample.ptsUs - baseUs, lastVideoUs + 1)
                lastVideoUs = pts
                lastPtsUs = maxOf(lastPtsUs, sample.ptsUs)
                info.set(0, sample.data.size, pts, if (sample.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(videoTrack, ByteBuffer.wrap(sample.data), info)
                videoFrames++
                bytes += sample.data.size
            } else {
                if (audioTrack < 0 || baseUs < 0) return
                val relative = sample.ptsUs - baseUs
                if (relative < 0) return
                val pts = maxOf(relative, lastAudioUs + 1)
                lastAudioUs = pts
                info.set(0, sample.data.size, pts, 0)
                muxer.writeSampleData(audioTrack, ByteBuffer.wrap(sample.data), info)
                bytes += sample.data.size
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Write failed for ${file.name}", t)
        }
    }

    /** @return true when a playable file was produced; otherwise the file has been removed. */
    fun close(): Boolean {
        if (closed) return videoFrames > 0 && file.exists()
        closed = true
        var ok = videoFrames > 0
        try {
            muxer.stop()
        } catch (t: Throwable) {
            ok = false
        }
        runCatching { muxer.release() }
        if (!ok) file.delete()
        return ok
    }

    private companion object {
        const val TAG = "VigilMp4"
    }
}
