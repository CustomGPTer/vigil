// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.encode

/** One compressed video or audio frame straight out of an encoder. */
class EncodedSample(
    val track: Track,
    val data: ByteArray,
    val ptsUs: Long,
    val keyFrame: Boolean,
) {
    enum class Track { VIDEO, AUDIO }
}

/**
 * Keeps the most recent few seconds of encoded frames in memory so a clip can begin *before* the
 * moment something was detected (the pre-roll).
 *
 * A clip can only start on a video key frame, so the ring always holds on to the newest key frame
 * that is at least [windowUs] old, and everything after it.
 */
class SampleRing(private val windowUs: Long, private val maxBytes: Long = 48L * 1024 * 1024) {

    private val samples = ArrayDeque<EncodedSample>()
    private var bytes = 0L

    @Synchronized
    fun add(sample: EncodedSample) {
        samples.addLast(sample)
        bytes += sample.data.size
        trim(sample.ptsUs)
    }

    /** Everything needed to start a clip now: from the oldest retained video key frame onward. */
    @Synchronized
    fun snapshot(): List<EncodedSample> {
        val first = samples.indexOfFirst { it.track == EncodedSample.Track.VIDEO && it.keyFrame }
        if (first < 0) return emptyList()
        return samples.subList(first, samples.size).toList()
    }

    @Synchronized
    fun clear() {
        samples.clear()
        bytes = 0
    }

    @Synchronized
    fun sizeBytes(): Long = bytes

    private fun trim(newestUs: Long) {
        val cutoff = newestUs - windowUs
        // Index of the newest video key frame that is old enough to satisfy the window.
        var anchor = -1
        var i = 0
        for (s in samples) {
            if (s.track == EncodedSample.Track.VIDEO && s.keyFrame) {
                if (s.ptsUs <= cutoff) anchor = i else break
            }
            i++
        }
        if (anchor > 0) dropFirst(anchor)

        // Safety valve: never let the ring grow without limit if key frames stop arriving.
        while (bytes > maxBytes && samples.size > 1) {
            dropFirst(1)
            val next = samples.indexOfFirst { it.track == EncodedSample.Track.VIDEO && it.keyFrame }
            if (next > 0) dropFirst(next)
        }
    }

    private fun dropFirst(count: Int) {
        repeat(count) {
            val s = samples.removeFirst()
            bytes -= s.data.size
        }
    }
}
