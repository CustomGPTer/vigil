// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.core.CameraBeacon
import uk.jj.vigil.core.LinkJson
import uk.jj.vigil.core.LiveMessage
import uk.jj.vigil.core.Placement
import uk.jj.vigil.core.SignalAnswer
import uk.jj.vigil.core.SignalOffer
import uk.jj.vigil.core.SnapshotSchedule
import uk.jj.vigil.ui.viewer.ago

class LinkTest {

    private val minute = 60_000L
    private val now = 1_000_000_000_000L

    @Test
    fun cameraIsOnlineWhileItsNoteIsFresh() {
        val beacon = CameraBeacon(id = "a", name = "Hall", lastSeenMs = now - 2 * minute)
        assertTrue(beacon.isOnline(now))
        assertFalse(beacon.copy(lastSeenMs = now - 4 * minute).isOnline(now))
    }

    @Test
    fun cameraThatSaidGoodbyeIsOfflineStraightAway() {
        assertFalse(CameraBeacon(id = "a", name = "Hall", lastSeenMs = now, watching = false).isOnline(now))
    }

    @Test
    fun noteFromTheFutureIsNotTreatedAsOnline() {
        assertFalse(CameraBeacon(id = "a", name = "Hall", lastSeenMs = now + 10 * minute).isOnline(now))
    }

    @Test
    fun offersGoStaleAfterThreeMinutesEitherWay() {
        val offer = SignalOffer("s", "sdp", createdMs = now)
        assertFalse(offer.isStale(now + 2 * minute))
        assertTrue(offer.isStale(now + 4 * minute))
        assertTrue(offer.isStale(now - 4 * minute))
    }

    @Test
    fun messagesSurviveARoundTrip() {
        val beacon = CameraBeacon("id-1", "Back door", Placement.OUTDOOR, armed = false, lastSeenMs = now, batteryPercent = 87, charging = true, snapshotFileId = "f1")
        assertEquals(beacon, LinkJson.beacon(LinkJson.encode(beacon)))
        val offer = SignalOffer("s1", "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n", now, wantsTalk = true)
        assertEquals(offer, LinkJson.offer(LinkJson.encode(offer)))
        val answer = SignalAnswer("s1", "v=0\r\n")
        assertEquals(answer, LinkJson.answer(LinkJson.encode(answer)))
        val say = LiveMessage(LiveMessage.SAY, text = "Hello \"there\"")
        assertEquals(say, LinkJson.message(LinkJson.encode(say)))
    }

    @Test
    fun rubbishIsRejectedNotCrashedOn() {
        assertNull(LinkJson.beacon("not json"))
        assertNull(LinkJson.offer("{}"))
        assertNull(LinkJson.message(""))
    }

    @Test
    fun newerFieldsFromANewerAppAreIgnored() {
        assertNotNull(LinkJson.beacon("""{"id":"a","name":"Hall","somethingNew":42}"""))
    }

    @Test
    fun stillsAreOccasionalUntilAViewerAsks() {
        val s = SnapshotSchedule(fastIntervalMs = 3_000, idleIntervalMs = 5 * minute)
        assertTrue(s.isDue(now))
        s.markSent(now)
        assertFalse(s.isDue(now + minute))
        assertTrue(s.isDue(now + 5 * minute))

        s.request(now + 40_000, now)
        assertTrue(s.isFast(now + 10_000))
        assertFalse(s.isDue(now + 2_000))
        assertTrue(s.isDue(now + 3_000))
        s.markSent(now + 3_000)
        assertTrue(s.isDue(now + 6_000))
        assertFalse(s.isFast(now + 41_000))
    }

    @Test
    fun aRequestCannotKeepStillsFastForEver() {
        val s = SnapshotSchedule()
        s.request(now + 60 * minute, now)
        assertFalse(s.isFast(now + 3 * minute))
    }

    @Test
    fun agoReadsNaturally() {
        assertEquals("moments ago", ago(20_000))
        assertEquals("1 minute ago", ago(minute))
        assertEquals("12 minutes ago", ago(12 * minute))
        assertEquals("1 hour ago", ago(90 * minute))
        assertEquals("5 hours ago", ago(5 * 60 * minute))
        assertEquals("3 days ago", ago(3 * 24 * 60 * minute))
    }
}
