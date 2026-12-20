// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.encode

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Receives compressed frames. Calls arrive on encoder threads. */
interface EncoderSink {
    fun onVideoFormat(format: MediaFormat)
    fun onAudioFormat(format: MediaFormat)
    fun onSample(sample: EncodedSample)
    fun onEncoderError(error: Throwable)
}

/**
 * Hardware H.264 encoder fed from a Surface. One key frame a second so a clip can start within a
 * second of any moment.
 */
class VideoEncoder(
    val width: Int,
    val height: Int,
    fps: Int,
    bitRate: Int,
    private val sink: EncoderSink,
) {
    private val thread = HandlerThread("vigil-video").apply { start() }
    private val codec: MediaCodec
    private val released = AtomicBoolean(false)
    val inputSurface: Surface

    init {
        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec = MediaCodec.createEncoderByType(MIME)
        try {
            codec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    try {
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!isConfig && info.size > 0) {
                            val buffer = codec.getOutputBuffer(index)
                            if (buffer != null) {
                                val bytes = ByteArray(info.size)
                                buffer.position(info.offset)
                                buffer.get(bytes, 0, info.size)
                                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                sink.onSample(EncodedSample(EncodedSample.Track.VIDEO, bytes, info.presentationTimeUs, key))
                            }
                        }
                        codec.releaseOutputBuffer(index, false)
                    } catch (e: IllegalStateException) {
                        if (!released.get()) sink.onEncoderError(e)
                    }
                }

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = sink.onVideoFormat(format)

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    if (!released.get()) sink.onEncoderError(e)
                }
            }, Handler(thread.looper))
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            codec.start()
        } catch (t: Throwable) {
            runCatching { codec.release() }
            thread.quitSafely()
            throw t
        }
    }

    fun requestKeyFrame() {
        if (released.get()) return
        runCatching {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
        thread.quitSafely()
    }

    companion object {
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        /**
         * The largest size at or below the requested one that this phone's encoder accepts,
         * keeping the picture shape. Old phones often cannot encode a tall 1080 × 1920 picture.
         */
        fun chooseSize(width: Int, height: Int): Size {
            val caps = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME, ignoreCase = true) } }
                    .map { it.getCapabilitiesForType(MIME).videoCapabilities }
            }.getOrDefault(emptyList())

            val longSides = intArrayOf(maxOf(width, height), 1280, 960, 640)
            for (longSide in longSides) {
                if (longSide > maxOf(width, height)) continue
                val scale = longSide.toFloat() / maxOf(width, height)
                val w = even((width * scale).toInt())
                val h = even((height * scale).toInt())
                if (caps.isEmpty() || caps.any { runCatching { it.isSizeSupported(w, h) }.getOrDefault(false) }) {
                    return Size(w, h)
                }
            }
            return Size(even(minOf(width, 640)), even(minOf(height, 640)))
        }

        /** A sensible bit rate for CCTV-style footage: mostly still, occasional movement. */
        fun bitRateFor(width: Int, height: Int, fps: Int): Int =
            (width.toLong() * height * fps * 0.075).toInt().coerceIn(600_000, 8_000_000)

        private fun even(v: Int): Int = (v / 2 * 2).coerceAtLeast(2)
    }
}

/**
 * Microphone capture. Always passes raw sound to [onPcm] for sound detection; when [encode] is true
 * it also produces AAC audio for recordings.
 */
class AudioCapture(
    private val encode: Boolean,
    private val sink: EncoderSink,
    private val onPcm: (samples: ShortArray, count: Int) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread({ run() }, "vigil-audio").apply { start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        worker?.let { runCatching { it.join(1500) } }
        worker = null
    }

    @SuppressLint("MissingPermission") // The engine only starts capture once the permission is held.
    private fun run() {
        var record: AudioRecord? = null
        var codec: MediaCodec? = null
        try {
            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuffer <= 0) error("Microphone not available")
            record = AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, SAMPLE_RATE * 2),
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) error("Microphone could not be opened")

            if (encode) {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * 2 * 2)
                }
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }

            record.startRecording()
            val chunk = ShortArray(CHUNK)
            val info = MediaCodec.BufferInfo()
            var anchorUs = System.nanoTime() / 1000
            var samplesSinceAnchor = 0L

            while (running.get()) {
                val n = record.read(chunk, 0, CHUNK)
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) error("Microphone stopped")
                    continue
                }
                onPcm(chunk, n)

                val active = codec ?: continue
                // Timestamp of the first sample in this chunk on the same clock the video uses.
                val nowUs = System.nanoTime() / 1000
                val chunkDurUs = n * 1_000_000L / SAMPLE_RATE
                var ptsUs = anchorUs + samplesSinceAnchor * 1_000_000L / SAMPLE_RATE
                if (abs(ptsUs - (nowUs - chunkDurUs)) > 100_000) {
                    // The audio clock has drifted from the system clock; re-anchor.
                    anchorUs = nowUs - chunkDurUs
                    samplesSinceAnchor = 0
                    ptsUs = anchorUs
                }
                samplesSinceAnchor += n

                val inIndex = active.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val input = active.getInputBuffer(inIndex)
                    if (input != null) {
                        input.clear()
                        input.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().put(chunk, 0, n)
                        active.queueInputBuffer(inIndex, 0, n * 2, ptsUs, 0)
                    } else {
                        active.queueInputBuffer(inIndex, 0, 0, ptsUs, 0)
                    }
                }
                drain(active, info)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Audio capture stopped", t)
            if (running.get()) sink.onEncoderError(t)
        } finally {
            runCatching { record?.stop() }
            runCatching { record?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            running.set(false)
        }
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> sink.onAudioFormat(codec.outputFormat)
                index >= 0 -> {
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!isConfig && info.size > 0) {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null) {
                            val bytes = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.get(bytes, 0, info.size)
                            sink.onSample(EncodedSample(EncodedSample.Track.AUDIO, bytes, info.presentationTimeUs, true))
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                }
                else -> return
            }
        }
    }

    companion object {
        private const val TAG = "VigilAudio"
        /** 16 kHz mono: what the sound recogniser expects, and plenty for speech in clips. */
        const val SAMPLE_RATE = 16_000
        private const val CHUNK = 1024
    }
}
