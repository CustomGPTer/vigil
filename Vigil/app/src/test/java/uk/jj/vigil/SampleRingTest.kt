// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.camera.encode.EncodedSample
import uk.jj.vigil.camera.encode.EncodedSample.Track
import uk.jj.vigil.camera.encode.SampleRing

class SampleRingTest {

    private fun video(ptsMs: Long, key: Boolean, size: Int = 100) = EncodedSample(Track.VIDEO, ByteArray(size), ptsMs * 1000, key)
    private fun audio(ptsMs: Long) = EncodedSample(Track.AUDIO, ByteArray(10), ptsMs * 1000, true)

    /** 20 fps with a key frame every second, plus audio every 64 ms. */
    private fun feed(ring: SampleRing, fromMs: Long, toMs: Long) {
        var t = fromMs
        while (t < toMs) {
            ring.add(video(t, key = t % 1000 == 0L))
            if (t % 50 == 0L) ring.add(audio(t + 1))
            t += 50
        }
    }

    @Test
    fun emptyRingGivesNothing() {
        assertTrue(SampleRing(5_000_000).snapshot().isEmpty())
    }

    @Test
    fun snapshotStartsOnKeyFrame() {
        val ring = SampleRing(5_000_000)
        ring.add(video(0, key = false))
        ring.add(video(50, key = false))
        ring.add(video(100, key = true))
        ring.add(video(150, key = false))
        val snap = ring.snapshot()
        assertEquals(2, snap.size)
        assertTrue(snap.first().keyFrame)
        assertEquals(100_000L, snap.first().ptsUs)
    }

    @Test
    fun keepsAtLeastTheWindowAndNoMoreThanOneExtraSecond() {
        val ring = SampleRing(5_000_000)
        feed(ring, 0, 30_000)
        val snap = ring.snapshot()
        val first = snap.first()
        val last = snap.last()
        assertTrue(first.track == Track.VIDEO && first.keyFrame)
        val spanMs = (last.ptsUs - first.ptsUs) / 1000
        assertTrue("span was $spanMs ms", spanMs >= 5_000)
        assertTrue("span was $spanMs ms", spanMs < 6_100)
    }

    @Test
    fun shortHistoryIsKeptWhole() {
        val ring = SampleRing(5_000_000)
        feed(ring, 0, 2_000)
        assertEquals(0L, ring.snapshot().first().ptsUs)
    }

    @Test
    fun byteCapIsRespectedWhenKeyFramesStop() {
        val ring = SampleRing(5_000_000, maxBytes = 10_000)
        ring.add(video(0, key = true, size = 1000))
        for (i in 1..200) ring.add(video(i * 50L, key = false, size = 1000))
        assertTrue(ring.sizeBytes() <= 10_000)
    }

    @Test
    fun clearEmptiesTheRing() {
        val ring = SampleRing(5_000_000)
        feed(ring, 0, 3_000)
        ring.clear()
        assertTrue(ring.snapshot().isEmpty())
        assertEquals(0L, ring.sizeBytes())
    }
}
