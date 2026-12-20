// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.camera.detect.ObjectFinder
import uk.jj.vigil.camera.detect.SoundVote
import uk.jj.vigil.core.EventType

class SoundVoteTest {

    private val all = EventType.defaultSounds

    @Test
    fun labelsMapToTheRightSounds() {
        assertEquals(EventType.SMOKE_ALARM, SoundVote.classify("Smoke detector, smoke alarm"))
        assertEquals(EventType.SMOKE_ALARM, SoundVote.classify("Fire alarm"))
        assertEquals(EventType.GLASS_BREAK, SoundVote.classify("Shatter"))
        assertEquals(EventType.BABY_CRY, SoundVote.classify("Baby cry, infant cry"))
        assertEquals(EventType.DOG_BARK, SoundVote.classify("Bark"))
        assertEquals(EventType.SHOUT, SoundVote.classify("Shout"))
        assertNull(SoundVote.classify("Speech"))
        assertNull(SoundVote.classify("Glass"))
        assertNull(SoundVote.classify("Music"))
    }

    @Test
    fun glassCountsOnOneWindow() {
        val v = SoundVote()
        assertEquals(setOf(EventType.GLASS_BREAK), v.onWindow(mapOf("Shatter" to 0.5f), all))
    }

    @Test
    fun sustainedSoundsNeedTwoWindowsOutOfThree() {
        val v = SoundVote()
        assertTrue(v.onWindow(mapOf("Bark" to 0.6f), all).isEmpty())
        assertTrue(v.onWindow(mapOf("Speech" to 0.9f), all).isEmpty())
        assertEquals(setOf(EventType.DOG_BARK), v.onWindow(mapOf("Bark" to 0.6f), all))
    }

    @Test
    fun oneOffNoiseDoesNotAlert() {
        val v = SoundVote()
        assertTrue(v.onWindow(mapOf("Shout" to 0.7f), all).isEmpty())
        repeat(3) { assertTrue(v.onWindow(mapOf("Silence" to 0.9f), all).isEmpty()) }
        assertTrue(v.onWindow(mapOf("Shout" to 0.7f), all).isEmpty())
    }

    @Test
    fun quietScoresAreIgnored() {
        val v = SoundVote()
        repeat(4) { assertTrue(v.onWindow(mapOf("Baby cry, infant cry" to 0.1f), all).isEmpty()) }
    }

    @Test
    fun untickedSoundsAreIgnored() {
        val v = SoundVote()
        repeat(4) { assertTrue(v.onWindow(mapOf("Bark" to 0.9f), setOf(EventType.SMOKE_ALARM)).isEmpty()) }
    }

    @Test
    fun objectLabelsMapToVigilTypes() {
        assertEquals(EventType.PERSON, ObjectFinder.typeFor("person"))
        assertEquals(EventType.PET, ObjectFinder.typeFor("dog"))
        assertEquals(EventType.PET, ObjectFinder.typeFor("Cat"))
        assertEquals(EventType.VEHICLE, ObjectFinder.typeFor("truck"))
        assertNull(ObjectFinder.typeFor("chair"))
        assertNull(ObjectFinder.typeFor(null))
    }

    @Test
    fun headlinePicksTheMostImportantType() {
        assertEquals(EventType.PERSON, EventType.headline(setOf(EventType.MOTION, EventType.PET, EventType.PERSON)))
        assertEquals(EventType.SMOKE_ALARM, EventType.headline(setOf(EventType.PERSON, EventType.SMOKE_ALARM)))
        assertEquals(EventType.MOTION, EventType.headline(emptySet()))
    }
}
