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
import uk.jj.vigil.camera.timelapse.TimelapsePlan
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.Clip
import uk.jj.vigil.core.ClipFilter
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.Modes
import uk.jj.vigil.core.NormRect
import uk.jj.vigil.core.Placement
import uk.jj.vigil.core.Recordings
import uk.jj.vigil.drive.DriveFile

class TimelapsePlanTest {
    @Test fun `only days before today are finished, oldest first`() {
        val days = listOf("2026-11-15", "2026-11-13", "2026-11-14", "notes", "2026-11-16")
        assertEquals(listOf("2026-11-13", "2026-11-14"), TimelapsePlan.finishedDays(days, "2026-11-15"))
    }

    @Test fun `a short day is not worth a film`() {
        assertFalse(TimelapsePlan.worthBuilding(TimelapsePlan.MIN_FRAMES - 1))
        assertTrue(TimelapsePlan.worthBuilding(TimelapsePlan.MIN_FRAMES))
    }

    @Test fun `film size keeps the shape and suits every encoder`() {
        assertEquals(1280 to 720, TimelapsePlan.outputSize(1280, 720))
        assertEquals(720 to 1280, TimelapsePlan.outputSize(720, 1280))
        assertEquals(1280 to 720, TimelapsePlan.outputSize(1920, 1080))
        val (w, h) = TimelapsePlan.outputSize(1278, 718)
        assertEquals(0, w % 16)
        assertEquals(0, h % 16)
        assertTrue(w <= 1278 && h <= 718)
        assertEquals(1280 to 720, TimelapsePlan.outputSize(0, 0))
    }

    @Test fun `pictures are fitted without stretching`() {
        // Same shape: fills the frame.
        assertEquals(listOf(0, 0, 1280, 720), TimelapsePlan.letterbox(1920, 1080, 1280, 720).toList())
        // A tall picture in a wide film is centred with bars either side.
        val box = TimelapsePlan.letterbox(720, 1280, 1280, 720)
        assertEquals(720, box[3])
        assertEquals(405, box[2])
        assertEquals((1280 - 405) / 2, box[0])
        assertEquals(0, box[1])
    }
}

class ModesTest {
    @Test fun `type label survives the round trip`() {
        val types = setOf(EventType.PERSON, EventType.GLASS_BREAK, EventType.MOTION)
        assertEquals(types, Modes.typesFromLabel(Modes.typesLabel(types)))
    }

    @Test fun `type label never exceeds Drive's limit and keeps the most important`() {
        val label = Modes.typesLabel(EventType.entries.toSet())
        // Drive allows 124 bytes for the label's name and value together.
        assertTrue("types".length + label.length <= 124)
        val kept = Modes.typesFromLabel(label)
        assertTrue(kept.isNotEmpty())
        assertEquals(EventType.headline(EventType.entries.toSet()), EventType.headline(kept))
    }

    @Test fun `unknown names in a label are ignored`() {
        assertEquals(setOf(EventType.PERSON), Modes.typesFromLabel("PERSON,SOMETHING_NEW"))
        assertTrue(Modes.typesFromLabel(null).isEmpty())
    }

    @Test fun `baby monitor makes crying critical and stays quiet about wriggling`() {
        val baby = CameraConfig(id = "c").withPlacement(Placement.BABY)
        assertTrue(EventType.BABY_CRY in baby.sounds)
        assertTrue(EventType.BABY_CRY in baby.criticalTypes)
        assertFalse(EventType.MOTION in baby.alertTypes)
        assertFalse(baby.torchOnDetection)
        assertTrue(baby.audioInClips)
    }

    @Test fun `vehicle guard watches for lingering and a knocked camera`() {
        val car = CameraConfig(id = "c").withPlacement(Placement.VEHICLE)
        assertEquals(30, car.lingerSeconds)
        assertTrue(EventType.LINGER in car.criticalTypes)
        assertTrue(car.tamperMoved)
        assertFalse(car.audioInClips)
    }

    @Test fun `changing what a camera is for keeps what the user drew`() {
        val drawn = CameraConfig(id = "c", name = "Drive", masks = listOf(NormRect(0f, 0f, 0.2f, 0.2f)), pauseWhenHome = true)
        val changed = drawn.withPlacement(Placement.PET).withPlacement(Placement.OUTDOOR)
        assertEquals(drawn.masks, changed.masks)
        assertEquals("Drive", changed.name)
        assertTrue(changed.pauseWhenHome)
        // Going back to an ordinary camera restores the ordinary alert choices.
        assertEquals(EventType.entries.toSet(), changed.alertTypes)
    }

    @Test fun `every kind of camera has phrases and a description`() {
        Placement.entries.forEach {
            assertTrue(Modes.phrases(it).isNotEmpty())
            assertTrue(Modes.summary(it).isNotBlank())
        }
    }
}

class RecordingsTest {
    private val dayStart = 1_800_000_000_000L

    private fun clipFile(id: String, event: String, startMin: Int, lengthSec: Int, types: String, starred: Boolean = false) = DriveFile(
        id = id, name = "$id.mp4",
        properties = mapOf(
            "vigil" to "clip", "cameraId" to "cam", "day" to "2026-11-15", "eventId" to event,
            "startMs" to (dayStart + startMin * 60_000L).toString(),
            "endMs" to (dayStart + startMin * 60_000L + lengthSec * 1000L).toString(),
            "types" to types,
        ),
        starred = starred, sizeBytes = 1_000_000,
    )

    private fun thumbFile(id: String, event: String) =
        DriveFile(id = id, name = "$id.jpg", properties = mapOf("vigil" to "thumb", "eventId" to event))

    @Test fun `a day is assembled newest first with thumbnails matched up`() {
        val files = listOf(
            clipFile("f1", "e1", startMin = 60, lengthSec = 30, types = "PERSON,MOTION"),
            thumbFile("t2", "e2"),
            clipFile("f2", "e2", startMin = 600, lengthSec = 45, types = "VEHICLE", starred = true),
            thumbFile("t1", "e1"),
            DriveFile(id = "film-old", name = "tl", properties = mapOf("vigil" to "timelapse"), modifiedMs = 10, sizeBytes = 5),
            DriveFile(id = "film-new", name = "tl", properties = mapOf("vigil" to "timelapse"), modifiedMs = 20, sizeBytes = 7),
        )
        val day = Recordings.assemble("2026-11-15", files)
        assertEquals(listOf("e2", "e1"), day.clips.map { it.eventId })
        assertEquals("t1", day.clips[1].thumbId)
        assertEquals(setOf(EventType.PERSON, EventType.MOTION), day.clips[1].types)
        assertTrue(day.clips[0].starred)
        assertEquals(45_000L, day.clips[0].durationMs)
        assertEquals("film-new", day.timelapseId)
        assertEquals(7L, day.timelapseBytes)
    }

    @Test fun `files that are not complete clips are left out`() {
        val broken = DriveFile(id = "x", name = "x", properties = mapOf("vigil" to "clip", "eventId" to "e9"))
        val day = Recordings.assemble("2026-11-15", listOf(broken))
        assertTrue(day.clips.isEmpty())
        assertNull(day.timelapseId)
    }

    @Test fun `position across the strip`() {
        assertEquals(0f, Recordings.fraction(dayStart, dayStart), 0.0001f)
        assertEquals(0.5f, Recordings.fraction(dayStart + 12 * 3_600_000L, dayStart), 0.0001f)
        assertEquals(1f, Recordings.fraction(dayStart + 30 * 3_600_000L, dayStart), 0.0001f)
        assertEquals(0f, Recordings.fraction(dayStart - 5, dayStart), 0.0001f)
    }

    @Test fun `a tap finds the nearest clip within reach`() {
        val clips = Recordings.assemble(
            "d",
            listOf(
                clipFile("f1", "e1", startMin = 60, lengthSec = 30, types = "PERSON"),
                clipFile("f2", "e2", startMin = 600, lengthSec = 45, types = "VEHICLE"),
            ),
        ).clips
        // 01:05, five minutes after the first clip.
        assertEquals("e1", Recordings.nearest(clips, 65f / 1440f, dayStart)?.eventId)
        // 10:00 exactly.
        assertEquals("e2", Recordings.nearest(clips, 600f / 1440f, dayStart)?.eventId)
        // 05:00 is hours from anything.
        assertNull(Recordings.nearest(clips, 300f / 1440f, dayStart))
        assertNull(Recordings.nearest(emptyList(), 0.5f, dayStart))
    }

    @Test fun `filters`() {
        val person = Clip("e1", "f1", null, 0, 1, setOf(EventType.PERSON), 0, starred = false)
        val bark = Clip("e2", "f2", null, 0, 1, setOf(EventType.DOG_BARK), 0, starred = true)
        assertTrue(ClipFilter.ALL.matches(person))
        assertTrue(ClipFilter.PEOPLE.matches(person))
        assertFalse(ClipFilter.PEOPLE.matches(bark))
        assertTrue(ClipFilter.ANIMALS.matches(bark))
        assertTrue(ClipFilter.SOUNDS.matches(bark))
        assertFalse(ClipFilter.SOUNDS.matches(person))
        assertTrue(ClipFilter.KEPT.matches(bark))
        assertFalse(ClipFilter.KEPT.matches(person))
    }

    @Test fun `durations and sizes read naturally`() {
        assertEquals("45s", Recordings.duration(45_000))
        assertEquals("1m 20s", Recordings.duration(80_000))
        assertEquals("1s", Recordings.duration(200))
        assertEquals("1.5 MB", Recordings.size(1_572_864))
        assertEquals("", Recordings.size(0))
        assertNotNull(Recordings.size(900))
    }
}

class RolesTest {
    private val owner = uk.jj.vigil.core.PhoneEntry("p1", "Jon's phone", uk.jj.vigil.core.PhoneRole.FULL, 1)
    private val child = uk.jj.vigil.core.PhoneEntry("p2", "Tablet", uk.jj.vigil.core.PhoneRole.VIEW, 2)

    @Test fun `the first phone is in charge and later ones start as view only`() {
        assertEquals(uk.jj.vigil.core.PhoneRole.FULL, uk.jj.vigil.core.Roles.roleForNewPhone(emptyList()))
        assertEquals(uk.jj.vigil.core.PhoneRole.VIEW, uk.jj.vigil.core.Roles.roleForNewPhone(listOf(owner)))
        // If the list somehow holds only view-only phones, the next one to join takes charge.
        assertEquals(uk.jj.vigil.core.PhoneRole.FULL, uk.jj.vigil.core.Roles.roleForNewPhone(listOf(child)))
    }

    @Test fun `a camera works out the sender's role`() {
        val phones = listOf(owner, child)
        assertEquals(uk.jj.vigil.core.PhoneRole.FULL, uk.jj.vigil.core.Roles.roleOf("p1", phones))
        assertEquals(uk.jj.vigil.core.PhoneRole.VIEW, uk.jj.vigil.core.Roles.roleOf("p2", phones))
        // The web viewer sends no id and needs the account password: full control.
        assertEquals(uk.jj.vigil.core.PhoneRole.FULL, uk.jj.vigil.core.Roles.roleOf(null, phones))
        // A phone the camera has never heard of gets the safe answer.
        assertEquals(uk.jj.vigil.core.PhoneRole.VIEW, uk.jj.vigil.core.Roles.roleOf("stranger", phones))
    }

    @Test fun `view only may keep the link alive and nothing else`() {
        val view = uk.jj.vigil.core.PhoneRole.VIEW
        val full = uk.jj.vigil.core.PhoneRole.FULL
        assertTrue(uk.jj.vigil.core.Roles.allows(view, uk.jj.vigil.core.LiveMessage.PING))
        for (type in listOf("arm", "siren", "flash", "torch", "lens", "say")) {
            assertFalse("view only must not $type", uk.jj.vigil.core.Roles.allows(view, type))
            assertTrue(uk.jj.vigil.core.Roles.allows(full, type))
        }
        // Anything added later is refused for view only until it is deliberately allowed.
        assertFalse(uk.jj.vigil.core.Roles.allows(view, "something-new"))
    }

    @Test fun `somebody must always be in charge`() {
        val phones = listOf(owner, child)
        assertFalse(uk.jj.vigil.core.Roles.canChange(phones, "p1", uk.jj.vigil.core.PhoneRole.VIEW))
        assertTrue(uk.jj.vigil.core.Roles.canChange(phones, "p2", uk.jj.vigil.core.PhoneRole.FULL))
        val two = listOf(owner, child.copy(role = uk.jj.vigil.core.PhoneRole.FULL))
        assertTrue(uk.jj.vigil.core.Roles.canChange(two, "p1", uk.jj.vigil.core.PhoneRole.VIEW))
    }

    @Test fun `a phone's entry survives being written and read`() {
        assertEquals(child, uk.jj.vigil.core.PhoneEntry.decode(uk.jj.vigil.core.PhoneEntry.encode(child)))
        assertNull(uk.jj.vigil.core.PhoneEntry.decode("not json"))
    }
}
