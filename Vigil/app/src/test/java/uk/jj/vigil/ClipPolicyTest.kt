// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.camera.record.ClipPolicy
import uk.jj.vigil.camera.record.ClipPolicy.Action
import uk.jj.vigil.core.EventType

class ClipPolicyTest {

    @Test
    fun firstDetectionStartsAClip() {
        val p = ClipPolicy()
        assertEquals(Action.Start, p.onDetection(setOf(EventType.MOTION), 1_000))
        assertTrue(p.isRecording)
    }

    @Test
    fun emptyDetectionDoesNothing() {
        val p = ClipPolicy()
        assertEquals(Action.None, p.onDetection(emptySet(), 1_000))
        assertFalse(p.isRecording)
    }

    @Test
    fun clipStopsAfterQuietPeriod() {
        val p = ClipPolicy(quietMs = 6_000, maxMs = 120_000)
        p.onDetection(setOf(EventType.MOTION), 0)
        assertEquals(Action.None, p.onTick(5_999))
        val stop = p.onTick(6_000)
        assertTrue(stop is Action.Stop)
        assertFalse(p.isRecording)
    }

    @Test
    fun continuedActivityExtendsTheClipAndCollectsTypes() {
        val p = ClipPolicy(quietMs = 6_000, maxMs = 120_000)
        p.onDetection(setOf(EventType.MOTION), 0)
        assertEquals(Action.None, p.onDetection(setOf(EventType.PERSON), 4_000))
        assertEquals(Action.None, p.onTick(9_000))
        val stop = p.onTick(10_000) as Action.Stop
        assertEquals(setOf(EventType.MOTION, EventType.PERSON), stop.types)
        assertEquals(0L, stop.startMs)
        assertEquals(10_000L, stop.endMs)
    }

    @Test
    fun aClipAtItsSizeLimitAsksToBeCutButKeepsRecording() {
        val p = ClipPolicy(quietMs = 6_000, maxMs = 600_000, maxBytes = 1_000)
        p.onDetection(setOf(EventType.PERSON), 0)
        assertFalse(p.shouldSplit(1_000, 999))
        assertTrue(p.shouldSplit(1_000, 1_000))
        // The tick alone never ends a busy clip at its limit: the recorder cuts it on a key frame instead.
        assertEquals(Action.None, p.onTick(1_000, 1_000))
        assertTrue(p.isRecording)
    }

    @Test
    fun aClipAtItsTimeLimitAsksToBeCut() {
        val p = ClipPolicy(quietMs = 6_000, maxMs = 120_000, maxBytes = Long.MAX_VALUE / 4)
        p.onDetection(setOf(EventType.PERSON), 0)
        var t = 1_000L
        while (t < 120_000) {
            p.onDetection(setOf(EventType.PERSON), t)
            assertEquals(Action.None, p.onTick(t, 10))
            assertFalse(p.shouldSplit(t, 10))
            t += 1_000
        }
        assertTrue(p.shouldSplit(120_000, 10))
    }

    @Test
    fun cuttingAClipReportsThePartSoFarAndCarriesStraightOn() {
        val p = ClipPolicy(quietMs = 6_000, maxMs = 600_000, maxBytes = 1_000)
        p.onDetection(setOf(EventType.MOTION), 0)
        p.onDetection(setOf(EventType.PERSON), 2_000)
        val first = p.split(5_000)
        assertEquals(0L, first.startMs)
        assertEquals(5_000L, first.endMs)
        assertEquals(setOf(EventType.MOTION, EventType.PERSON), first.types)
        assertTrue(p.isRecording)
        // The new file starts where the old one ended, with nothing to cut yet.
        assertFalse(p.shouldSplit(5_000, 0))
        p.onDetection(setOf(EventType.PERSON), 6_000)
        val second = p.onTick(12_000, 300) as Action.Stop
        assertEquals(5_000L, second.startMs)
        assertEquals(12_000L, second.endMs)
        assertFalse(p.isRecording)
    }

    @Test
    fun aClipThatIsNeverCutIsStoppedOnceWellPastItsLimit() {
        val p = ClipPolicy(quietMs = 6_000, maxMs = 120_000, maxBytes = 1_000)
        p.onDetection(setOf(EventType.PERSON), 0)
        p.onDetection(setOf(EventType.PERSON), 134_000)
        assertEquals(Action.None, p.onTick(134_000, 10))
        assertTrue(p.onTick(135_000, 10) is Action.Stop)

        val q = ClipPolicy(quietMs = 6_000, maxMs = 600_000, maxBytes = 1_000)
        q.onDetection(setOf(EventType.PERSON), 0)
        assertEquals(Action.None, q.onTick(1_000, 1_049))
        assertTrue(q.onTick(1_000, 1_050) is Action.Stop)
    }

    @Test
    fun theDefaultLimitKeepsAFileUnderTwoHundredMegabytes() {
        val megabyte = 1024L * 1024
        // One second of the best picture the app records is about 1 MB, the most that can arrive before the cut.
        assertTrue(ClipPolicy.DEFAULT_MAX_BYTES + 2 * megabyte < 200 * megabyte)
        assertTrue(ClipPolicy.DEFAULT_MAX_BYTES >= 160 * megabyte)
    }

    @Test
    fun forceStopClosesAndReportsTypes() {
        val p = ClipPolicy()
        assertEquals(Action.None, p.forceStop(10))
        p.onDetection(setOf(EventType.VEHICLE), 100)
        val stop = p.forceStop(500) as Action.Stop
        assertEquals(setOf(EventType.VEHICLE), stop.types)
        assertEquals(Action.None, p.onTick(10_000))
    }
}
