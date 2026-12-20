// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.camera.CoveredDetector
import uk.jj.vigil.camera.HealthMonitor
import uk.jj.vigil.camera.HealthReading
import uk.jj.vigil.camera.MovedDetector
import uk.jj.vigil.camera.detect.AbsenceTracker
import uk.jj.vigil.camera.detect.LingerTracker
import uk.jj.vigil.camera.detect.MotionDetector
import uk.jj.vigil.camera.detect.StillnessTracker
import uk.jj.vigil.camera.detect.TripwireTracker
import uk.jj.vigil.core.Alert
import uk.jj.vigil.core.AlertBundler
import uk.jj.vigil.core.AlertRules
import uk.jj.vigil.core.ArmSchedule
import uk.jj.vigil.core.ArmWindow
import uk.jj.vigil.core.ArmingPolicy
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.NormRect
import uk.jj.vigil.core.Pin
import uk.jj.vigil.core.Placement
import uk.jj.vigil.core.Tripwire

class ArmingTest {
    private val weekdays = setOf(1, 2, 3, 4, 5)
    private fun at(h: Int, m: Int = 0) = h * 60 + m

    @Test
    fun daytimeWindowCoversOnlyItsHoursOnItsDays() {
        val w = listOf(ArmWindow(weekdays, at(9), at(17)))
        assertTrue(ArmSchedule.isInside(w, 1, at(9)))
        assertTrue(ArmSchedule.isInside(w, 5, at(16, 59)))
        assertFalse(ArmSchedule.isInside(w, 5, at(17)))
        assertFalse(ArmSchedule.isInside(w, 6, at(12)))
        assertFalse(ArmSchedule.isInside(w, 1, at(8, 59)))
    }

    @Test
    fun overnightWindowRunsIntoTheNextMorning() {
        val w = listOf(ArmWindow(setOf(5), at(22), at(6))) // Friday night
        assertTrue(ArmSchedule.isInside(w, 5, at(23)))
        assertTrue(ArmSchedule.isInside(w, 6, at(5, 59))) // Saturday early morning
        assertFalse(ArmSchedule.isInside(w, 6, at(6)))
        assertFalse(ArmSchedule.isInside(w, 5, at(5))) // Friday early morning belongs to Thursday night
        assertFalse(ArmSchedule.isInside(w, 6, at(23)))
    }

    @Test
    fun sundayNightRunsIntoMonday() {
        val w = listOf(ArmWindow(setOf(7), at(22), at(6)))
        assertTrue(ArmSchedule.isInside(w, 1, at(3)))
    }

    @Test
    fun allDayWindow() {
        val w = listOf(ArmWindow(setOf(6, 7), 0, ArmSchedule.MINUTES_PER_DAY))
        assertTrue(ArmSchedule.isInside(w, 6, 0))
        assertTrue(ArmSchedule.isInside(w, 7, at(23, 59)))
        assertFalse(ArmSchedule.isInside(w, 1, at(0)))
    }

    @Test
    fun withNoAutomationTheManualSwitchDecides() {
        val p = ArmingPolicy()
        assertTrue(p.isArmed(CameraConfig("a", armed = true), 1, 0, null))
        assertFalse(p.isArmed(CameraConfig("a", armed = false), 1, 0, null))
    }

    @Test
    fun scheduleArmsAndDisarms() {
        val cfg = CameraConfig("a", armed = false, scheduleEnabled = true, schedule = listOf(ArmWindow(weekdays, at(9), at(17))))
        val p = ArmingPolicy()
        assertTrue(p.isArmed(cfg, 2, at(10), null))
        assertFalse(p.isArmed(cfg, 2, at(18), null))
    }

    @Test
    fun awayArmingFollowsTheOwner() {
        val cfg = CameraConfig("a", armed = false, armWhenAway = true)
        val p = ArmingPolicy()
        assertTrue(p.isArmed(cfg, 1, 0, ownerHome = false))
        assertFalse(p.isArmed(cfg, 1, 0, ownerHome = true))
        // Until the owner's whereabouts are known, fall back to the manual switch.
        assertFalse(p.isArmed(cfg, 1, 0, ownerHome = null))
    }

    @Test
    fun eitherRuleArmsWhenBothAreOn() {
        val cfg = CameraConfig("a", scheduleEnabled = true, schedule = listOf(ArmWindow(weekdays, at(22), at(6))), armWhenAway = true)
        val p = ArmingPolicy()
        assertTrue(p.isArmed(cfg, 2, at(12), ownerHome = false)) // away at midday
        assertTrue(p.isArmed(cfg, 2, at(23), ownerHome = true)) // home at night
        assertFalse(p.isArmed(cfg, 2, at(12), ownerHome = true))
    }

    @Test
    fun manualOverrideLastsOnlyUntilTheAutomaticAnswerChanges() {
        val cfg = CameraConfig("a", scheduleEnabled = true, schedule = listOf(ArmWindow(weekdays, at(9), at(17))))
        val p = ArmingPolicy()
        assertTrue(p.isArmed(cfg, 2, at(10), null))
        p.manual(false, p.automatic(cfg, 2, at(10), null)) // user disarms mid-morning
        assertFalse(p.isArmed(cfg, 2, at(11), null))
        assertFalse(p.isArmed(cfg, 2, at(18), null)) // schedule ends: automatic says disarmed, override dropped
        assertTrue(p.isArmed(cfg, 3, at(10), null)) // next morning it arms again by itself
    }
}

class BehaviourTest {
    private val gate = Tripwire("l1", x1 = 0.5f, y1 = 0.2f, x2 = 0.5f, y2 = 0.8f) // vertical line, drawn downwards

    @Test
    fun crossingTheLineIsReportedOnce() {
        val t = TripwireTracker()
        assertTrue(t.update(0.3f, 0.5f, 0, listOf(gate)).isEmpty())
        assertEquals(listOf(gate), t.update(0.6f, 0.5f, 200, listOf(gate)))
        assertTrue(t.update(0.7f, 0.5f, 400, listOf(gate)).isEmpty())
    }

    @Test
    fun passingBeyondTheEndOfTheLineIsNotACrossing() {
        val t = TripwireTracker()
        t.update(0.3f, 0.9f, 0, listOf(gate))
        assertTrue(t.update(0.7f, 0.9f, 200, listOf(gate)).isEmpty())
    }

    @Test
    fun directionIsRespected() {
        // The line is drawn downwards, so its right-hand side on screen is the left of the picture.
        val leftwards = gate.copy(direction = Tripwire.Direction.A_TO_B)
        val t = TripwireTracker()
        t.update(0.7f, 0.5f, 0, listOf(leftwards))
        assertEquals(1, t.update(0.3f, 0.5f, 200, listOf(leftwards)).size)
        t.reset()
        t.update(0.3f, 0.5f, 1_000, listOf(leftwards))
        assertTrue(t.update(0.7f, 0.5f, 1_200, listOf(leftwards)).isEmpty())
    }

    @Test
    fun aDifferentObjectAppearingElsewhereIsNotACrossing() {
        val t = TripwireTracker()
        t.update(0.05f, 0.5f, 0, listOf(gate))
        assertTrue(t.update(0.95f, 0.5f, 200, listOf(gate)).isEmpty()) // too big a jump
        t.update(0.3f, 0.5f, 400, listOf(gate))
        assertTrue(t.update(0.6f, 0.5f, 5_000, listOf(gate)).isEmpty()) // too long a gap
    }

    @Test
    fun lingerFiresOncePerVisit() {
        val l = LingerTracker(gapMs = 20_000)
        assertFalse(l.onPerson(0, 30))
        assertFalse(l.onPerson(15_000, 30))
        assertTrue(l.onPerson(30_000, 30))
        assertFalse(l.onPerson(40_000, 30))
        // Gone for a while, then a new visit starts the clock again.
        assertFalse(l.onPerson(100_000, 30))
        assertFalse(l.onPerson(115_000, 30))
        assertTrue(l.onPerson(131_000, 30))
    }

    @Test
    fun lingerOffNeverFires() {
        val l = LingerTracker()
        assertFalse(l.onPerson(0, 0))
        assertFalse(l.onPerson(999_000, 0))
    }

    @Test
    fun absenceFiresOnceUntilSomeoneIsSeenAgain() {
        val hour = 3_600_000L
        val a = AbsenceTracker(0)
        assertFalse(a.check(11 * hour, 12))
        assertTrue(a.check(12 * hour, 12))
        assertFalse(a.check(13 * hour, 12))
        a.onActivity(14 * hour)
        assertFalse(a.check(20 * hour, 12))
        assertTrue(a.check(26 * hour, 12))
    }

    @Test
    fun stillnessNeedsSteadyMovementFirst() {
        val s = StillnessTracker()
        s.onMotion(0)
        assertFalse(s.check(20 * 60_000L, 5)) // one-off movement never counts
        var t = 30 * 60_000L
        repeat(12) { s.onMotion(t); t += 5_000 } // a minute of steady movement
        assertFalse(s.check(t + 4 * 60_000L, 5))
        assertTrue(s.check(t + 5 * 60_000L, 5))
        assertFalse(s.check(t + 9 * 60_000L, 5)) // only once
    }

    @Test
    fun watchZoneLimitsWhereMovementCounts() {
        val w = 96; val h = 54
        fun frame(blockX: Int?): ByteArray = ByteArray(w * h) { i ->
            val x = i % w; val y = i / w
            if (blockX != null && x in blockX until blockX + 10 && y in 20 until 34) 250.toByte() else (100 + (x * 7 + y * 3) % 30).toByte()
        }
        val d = MotionDetector(w, h)
        d.setAreas(ignored = emptyList(), watched = listOf(NormRect(0.5f, 0f, 1f, 1f)))
        repeat(12) { d.process(frame(null)) }
        var leftMoving = false
        for (s in 0 until 6) leftMoving = leftMoving || d.process(frame(5 + s * 2)).moving
        assertFalse(leftMoving)
        repeat(8) { d.process(frame(null)) }
        var rightMoving = false
        for (s in 0 until 6) rightMoving = rightMoving || d.process(frame(60 + s * 2)).moving
        assertTrue(rightMoving)
    }
}

class GuardTest {
    @Test
    fun aRestingPhoneIsNotMoved() {
        val d = MovedDetector()
        var t = 0L
        repeat(600) { assertFalse(d.onSample(0.1f, 9.8f, 0.2f, t)); t += 200 }
    }

    @Test
    fun vibrationIsNotMoved() {
        val d = MovedDetector()
        var t = 0L
        repeat(40) { d.onSample(0f, 9.8f, 0f, t); t += 200 }
        repeat(200) { i -> assertFalse(d.onSample(if (i % 2 == 0) 0.8f else -0.8f, 9.8f, 0f, t)); t += 20 }
    }

    @Test
    fun pickingThePhoneUpIsReportedOnceThenItSettlesInItsNewPlace() {
        val d = MovedDetector()
        var t = 0L
        repeat(40) { d.onSample(0f, 9.8f, 0f, t); t += 200 } // standing upright
        var fired = 0
        repeat(60) { if (d.onSample(0f, 0f, 9.8f, t)) fired++; t += 200 } // laid flat
        assertEquals(1, fired)
        repeat(60) { if (d.onSample(0f, 0f, 9.8f, t)) fired++; t += 200 }
        assertEquals(1, fired)
        repeat(60) { if (d.onSample(0f, 9.8f, 0f, t)) fired++; t += 200 } // stood back up
        assertEquals(2, fired)
    }

    @Test
    fun suddenFlatDarknessIsReportedAsCovered() {
        val d = CoveredDetector()
        var t = 0L
        repeat(20) { assertFalse(d.onFrame(110f, 30f, t)); t += 500 }
        var fired = 0
        repeat(20) { if (d.onFrame(4f, 1.5f, t)) fired++; t += 500 }
        assertEquals(1, fired)
    }

    @Test
    fun duskFallingSlowlyIsNotCovered() {
        val d = CoveredDetector()
        var t = 0L
        var luma = 110f
        var fired = false
        while (luma > 3f) { fired = fired || d.onFrame(luma, luma / 4, t); luma -= 0.5f; t += 30_000 }
        repeat(40) { fired = fired || d.onFrame(3f, 1f, t); t += 500 }
        assertFalse(fired)
    }

    @Test
    fun aDarkButDetailedPictureIsNotCovered() {
        val d = CoveredDetector()
        var t = 0L
        repeat(10) { d.onFrame(110f, 30f, t); t += 500 }
        var fired = false
        repeat(40) { fired = fired || d.onFrame(10f, 14f, t); t += 500 } // street light, still texture
        assertFalse(fired)
    }

    private fun ok(charging: Boolean = true, pct: Int = 90, temp: Float = 32f, free: Long = 20L shl 30) = HealthReading(charging, pct, temp, free)

    @Test
    fun aHealthyPhoneRaisesNothing() {
        val h = HealthMonitor()
        repeat(20) { i -> val v = h.update(ok(), i * 30_000L); assertTrue(v.alerts.isEmpty()); assertEquals(0, v.thermalLevel) }
    }

    @Test
    fun unpluggedIsReportedOnceAfterAShortGrace() {
        val h = HealthMonitor()
        h.update(ok(), 0)
        assertTrue(h.update(ok(charging = false), 10_000).alerts.isEmpty())
        assertEquals(setOf(EventType.UNPLUGGED), h.update(ok(charging = false), 45_000).alerts)
        assertTrue(h.update(ok(charging = false), 90_000).alerts.isEmpty())
    }

    @Test
    fun aBriefChargerBlipIsIgnored() {
        val h = HealthMonitor()
        h.update(ok(), 0)
        h.update(ok(charging = false), 10_000)
        assertTrue(h.update(ok(), 20_000).alerts.isEmpty())
        assertTrue(h.update(ok(), 60_000).alerts.isEmpty())
    }

    @Test
    fun lowBatteryIsReportedOnceUntilItRecovers() {
        val h = HealthMonitor()
        h.update(ok(charging = false, pct = 50), 0)
        assertTrue(EventType.LOW_BATTERY in h.update(ok(charging = false, pct = 19), 100_000).alerts)
        assertFalse(EventType.LOW_BATTERY in h.update(ok(charging = false, pct = 15), 200_000).alerts)
        h.update(ok(charging = true, pct = 40), 300_000)
        assertTrue(EventType.LOW_BATTERY in h.update(ok(charging = false, pct = 18), 400_000).alerts)
    }

    @Test
    fun heatStepsUpQuicklyAndDownSlowly() {
        val h = HealthMonitor()
        assertEquals(0, h.update(ok(temp = 44f), 0).thermalLevel)
        val first = h.update(ok(temp = 45.5f), 1_000)
        assertEquals(1, first.thermalLevel)
        assertTrue(EventType.OVERHEATING in first.alerts)
        assertEquals(1, h.update(ok(temp = 43f), 2_000).thermalLevel) // not cool enough to relax yet
        assertEquals(2, h.update(ok(temp = 50f), 3_000).thermalLevel)
        assertEquals(2, h.update(ok(temp = 47f), 4_000).thermalLevel)
        assertEquals(1, h.update(ok(temp = 45f), 5_000).thermalLevel)
        val cool = h.update(ok(temp = 40f), 6_000)
        assertEquals(0, cool.thermalLevel)
        assertFalse(EventType.OVERHEATING in cool.alerts)
        assertTrue(EventType.OVERHEATING in h.update(ok(temp = 46f), 7_000).alerts) // told again next time
    }

    @Test
    fun lowStorageIsReportedOnce() {
        val h = HealthMonitor()
        assertTrue(EventType.LOW_STORAGE in h.update(ok(free = 500L shl 20), 0).alerts)
        assertFalse(EventType.LOW_STORAGE in h.update(ok(free = 400L shl 20), 1_000).alerts)
    }
}

class AlertAndPinTest {
    private val cfg = CameraConfig("cam", alertTypes = setOf(EventType.PERSON, EventType.SMOKE_ALARM, EventType.MOTION), criticalTypes = setOf(EventType.SMOKE_ALARM))
    private fun alert(id: String, at: Long, vararg types: EventType, critical: Boolean = false, camera: String = "cam") =
        Alert(id, camera, "Hall", types.toSet(), at, critical = critical)

    @Test
    fun onlyTickedTypesAlert() {
        assertEquals(setOf(EventType.PERSON), AlertRules.alertable(cfg, setOf(EventType.PERSON, EventType.PET)))
        assertTrue(AlertRules.alertable(cfg, setOf(EventType.PET, EventType.VEHICLE)).isEmpty())
    }

    @Test
    fun criticalNeedsTheTypeToBeBothCriticalAndTicked() {
        assertTrue(AlertRules.isCritical(cfg, setOf(EventType.SMOKE_ALARM)))
        assertFalse(AlertRules.isCritical(cfg, setOf(EventType.PERSON)))
        assertFalse(AlertRules.isCritical(cfg.copy(alertTypes = setOf(EventType.PERSON)), setOf(EventType.SMOKE_ALARM)))
    }

    @Test
    fun movementThatBecomesAPersonIsSentAgain() {
        assertTrue(AlertRules.escalated(cfg, setOf(EventType.MOTION), setOf(EventType.MOTION, EventType.PERSON)))
        assertFalse(AlertRules.escalated(cfg, setOf(EventType.PERSON), setOf(EventType.PERSON, EventType.MOTION)))
        assertFalse(AlertRules.escalated(cfg, setOf(EventType.MOTION), setOf(EventType.MOTION, EventType.PET))) // pet is not ticked
        assertTrue(AlertRules.escalated(cfg, setOf(EventType.PET), setOf(EventType.PET, EventType.PERSON))) // nothing sent before
    }

    @Test
    fun aBusyMinuteIsOneNotification() {
        val b = AlertBundler()
        val first = b.add(alert("1", 0, EventType.MOTION))
        assertTrue(first.announce); assertEquals(1, first.count); assertEquals("Movement · Hall", first.title)
        val second = b.add(alert("2", 20_000, EventType.PERSON))
        assertFalse(second.announce); assertEquals(2, second.count); assertEquals("2 events · Hall", second.title)
        assertEquals("Person, Movement", second.text)
        val later = b.add(alert("3", 90_000, EventType.MOTION))
        assertTrue(later.announce); assertEquals(1, later.count)
    }

    @Test
    fun theSameEventSentAgainIsNotCountedTwice() {
        val b = AlertBundler()
        b.add(alert("1", 0, EventType.MOTION))
        val again = b.add(alert("1", 5_000, EventType.MOTION, EventType.PERSON))
        assertEquals(1, again.count)
        assertEquals("Person · Hall", again.title)
    }

    @Test
    fun aCriticalAlertIsHeardEvenInsideAGroup() {
        val b = AlertBundler()
        b.add(alert("1", 0, EventType.MOTION))
        val smoke = b.add(alert("2", 10_000, EventType.SMOKE_ALARM, critical = true))
        assertTrue(smoke.announce); assertTrue(smoke.critical)
        assertFalse(b.add(alert("3", 15_000, EventType.SMOKE_ALARM, critical = true)).announce)
    }

    @Test
    fun camerasAreGroupedSeparately() {
        val b = AlertBundler()
        b.add(alert("1", 0, EventType.MOTION))
        assertTrue(b.add(alert("2", 5_000, EventType.MOTION, camera = "other")).announce)
    }

    @Test
    fun alertSurvivesARoundTrip() {
        val a = alert("1", 123, EventType.PERSON, EventType.LINGER, critical = true).copy(pictureFileId = "f")
        assertEquals(a, Alert.decode(Alert.encode(a)))
        assertNull(Alert.decode("nope"))
    }

    @Test
    fun pinRules() {
        assertTrue(Pin.isValidChoice("1234"))
        assertFalse(Pin.isValidChoice("123"))
        assertFalse(Pin.isValidChoice("12a4"))
        assertFalse(Pin.isValidChoice("123456789"))
    }

    @Test
    fun pinIsCheckedWithoutBeingStored() {
        val stored = Pin.hash("4821")
        assertFalse(stored.contains("4821"))
        assertTrue(Pin.matches("4821", stored))
        assertFalse(Pin.matches("4822", stored))
        assertFalse(Pin.matches("4821", null))
        assertFalse(Pin.matches("4821", "garbage"))
        assertTrue(Pin.hash("4821") != stored) // a new salt every time
    }

    @Test
    fun placementSetsSensibleDefaults() {
        val base = CameraConfig("a")
        assertFalse(base.tamperCovered)
        val outdoor = base.withPlacement(Placement.OUTDOOR)
        assertTrue(outdoor.tamperCovered); assertFalse(outdoor.audioInClips)
        val baby = base.withPlacement(Placement.BABY)
        assertTrue(EventType.BABY_CRY in baby.sounds); assertTrue(baby.audioInClips); assertFalse(baby.tamperCovered)
    }
}
