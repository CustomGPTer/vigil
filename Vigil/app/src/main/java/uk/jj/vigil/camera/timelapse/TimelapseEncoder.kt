// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.timelapse

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.util.Log
import androidx.core.graphics.createBitmap
import java.io.File

/**
 * Turns a day's still pictures into one short MP4.
 *
 * Pictures are handed to the phone's video encoder one at a time with exact frame times, so the
 * film's length depends only on how many pictures there are, never on how fast the phone worked.
 */
object TimelapseEncoder {
    private const val TAG = "VigilTimelapse"
    private const val MIME = "video/avc"
    private const val STEP_TIMEOUT_MS = 8_000L

    /**
     * @return the number of pictures written into [out]; 0 means no film was made and [out] does not exist
     */
    fun encode(frames: List<File>, out: File, fps: Int = TimelapsePlan.FPS, shouldStop: () -> Boolean = { false }): Int {
        val firstSize = frames.firstNotNullOfOrNull { sizeOf(it) } ?: return 0
        val (width, height) = TimelapsePlan.outputSize(firstSize.first, firstSize.second)
        val partial = File(out.parentFile, out.name + ".part")
        partial.delete()

        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxing = false
        var written = 0
        val page = createBitmap(width, height)
        try {
            val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, (width * height * 4.5f).toInt().coerceIn(600_000, 8_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val encoder = MediaCodec.createEncoderByType(MIME).also { codec = it }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            val writer = MediaMuxer(partial.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }

            val info = MediaCodec.BufferInfo()
            var track = -1
            var ended = false

            fun drain(waitUs: Long) {
                while (true) {
                    val index = encoder.dequeueOutputBuffer(info, waitUs)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            track = writer.addTrack(encoder.outputFormat)
                            writer.start()
                            muxing = true
                        }
                        index >= 0 -> {
                            val data = encoder.getOutputBuffer(index)
                            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (data != null && info.size > 0 && !isConfig && muxing) {
                                data.position(info.offset)
                                data.limit(info.offset + info.size)
                                writer.writeSampleData(track, data, info)
                                written++
                            }
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
                            encoder.releaseOutputBuffer(index, false)
                            if (ended) return
                        }
                        else -> return
                    }
                }
            }

            val canvas = Canvas(page)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val argb = IntArray(width * height)
            val lumaRow = ByteArray(width)
            val chromaU = ByteArray(width / 2)
            val chromaV = ByteArray(width / 2)
            val frameUs = 1_000_000L / fps
            var sent = 0

            for (file in frames) {
                if (shouldStop()) break
                val picture = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() ?: continue
                val box = TimelapsePlan.letterbox(picture.width, picture.height, width, height)
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(picture, null, Rect(box[0], box[1], box[0] + box[2], box[1] + box[3]), paint)
                picture.recycle()
                page.getPixels(argb, 0, width, 0, 0, width, height)

                val deadline = SystemClock.elapsedRealtime() + STEP_TIMEOUT_MS
                var queued = false
                while (!queued) {
                    val index = encoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val image = encoder.getInputImage(index) ?: throw IllegalStateException("Encoder gave no input image")
                        fill(image, argb, width, height, lumaRow, chromaU, chromaV)
                        encoder.queueInputBuffer(index, 0, width * height * 3 / 2, sent * frameUs, 0)
                        queued = true
                    }
                    drain(0)
                    if (!queued && SystemClock.elapsedRealtime() > deadline) throw IllegalStateException("Encoder stopped taking pictures")
                }
                sent++
            }

            if (sent > 0) {
                val deadline = SystemClock.elapsedRealtime() + STEP_TIMEOUT_MS
                var signalled = false
                while (!ended && SystemClock.elapsedRealtime() < deadline) {
                    if (!signalled) {
                        val index = encoder.dequeueInputBuffer(10_000)
                        if (index >= 0) {
                            encoder.queueInputBuffer(index, 0, 0, sent * frameUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            signalled = true
                        }
                    }
                    drain(10_000)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Time-lapse could not be made", t)
            written = 0
        } finally {
            page.recycle()
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            // Stopping a writer that never started, or holds no pictures, throws; the file is discarded anyway.
            val closed = runCatching { if (muxing) muxer?.stop() }.isSuccess
            runCatching { muxer?.release() }
            if (!closed) written = 0
        }

        if (written == 0 || !partial.renameTo(out)) {
            partial.delete()
            return 0
        }
        return written
    }

    private fun sizeOf(file: File): Pair<Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        return if (bounds.outWidth > 0 && bounds.outHeight > 0) bounds.outWidth to bounds.outHeight else null
    }

    /** Writes one picture into the encoder's own buffer layout, whatever that layout is on this phone. */
    private fun fill(image: Image, argb: IntArray, width: Int, height: Int, lumaRow: ByteArray, rowU: ByteArray, rowV: ByteArray) {
        val planes = image.planes
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        for (row in 0 until height) {
            val start = row * width
            for (col in 0 until width) {
                val c = argb[start + col]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                lumaRow[col] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
            }
            yBuffer.position(row * yPlane.rowStride)
            yBuffer.put(lumaRow, 0, width)
        }

        val halfW = width / 2
        for (row in 0 until height / 2) {
            val start = row * 2 * width
            for (col in 0 until halfW) {
                val c = argb[start + col * 2]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                rowU[col] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                rowV[col] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
            }
            val uStart = row * uPlane.rowStride
            val vStart = row * vPlane.rowStride
            if (uPlane.pixelStride == 1 && vPlane.pixelStride == 1) {
                uBuffer.position(uStart)
                uBuffer.put(rowU, 0, halfW)
                vBuffer.position(vStart)
                vBuffer.put(rowV, 0, halfW)
            } else {
                val uStep = uPlane.pixelStride
                val vStep = vPlane.pixelStride
                for (col in 0 until halfW) {
                    uBuffer.put(uStart + col * uStep, rowU[col])
                    vBuffer.put(vStart + col * vStep, rowV[col])
                }
            }
        }
    }
}
