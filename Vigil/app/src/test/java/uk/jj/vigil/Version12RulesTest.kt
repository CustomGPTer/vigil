// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.camera.record.ClipPolicy
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.LocalFootage
import uk.jj.vigil.core.RollingFile
import uk.jj.vigil.drive.UploadLog
import uk.jj.vigil.drive.UploadPlan
import uk.jj.vigil.drive.UploadWords
import java.time.LocalDate

class Version12RulesTest {

    // ------------------------------------------------------------------ largest clip size

    @Test
    fun aClipIsCutFivePerCentShortOfTheChosenSize() {
        val mb = 1024L * 1024
        assertEquals(190 * mb, ClipPolicy.cutBytesFor(200))
        assertEquals(95 * mb, ClipPolicy.cutBytesFor(100))
        assertEquals(50 * mb * 95 / 100, ClipPolicy.cutBytesFor(50))
    }

    @Test
    fun anUnknownSizeFallsBackToTwoHundredMegabytes() {
        assertEquals(ClipPolicy.cutBytesFor(200), ClipPolicy.cutBytesFor(0))
        assertEquals(ClipPolicy.cutBytesFor(200), ClipPolicy.cutBytesFor(999))
    }

    @Test
    fun evenAnOverrunningClipFinishesUnderTheChosenSize() {
        for (mb in ClipPolicy.SIZE_CHOICES_MB) {
            val cut = ClipPolicy.cutBytesFor(mb)
            assertTrue(cut + cut / 20 < mb * 1024L * 1024)
        }
    }

    @Test
    fun changingTheSizeTakesEffectOnTheClipBeingRecorded() {
        val policy = ClipPolicy(quietMs = 6_000)
        policy.onDetection(setOf(EventType.MOTION), 0)
        val sixtyMb = 60L * 1024 * 1024
        assertFalse(policy.shouldSplit(1_000, sixtyMb))
        policy.maxBytes = ClipPolicy.cutBytesFor(50)
        assertTrue(policy.shouldSplit(1_000, sixtyMb))
    }

    // ------------------------------------------------------------------ what the uploader says

    @Test
    fun percentIsAWholeNumberAndNeverOutOfRange() {
        assertEquals(0, UploadWords.percent(0, 1000))
        assertEquals(42, UploadWords.percent(420, 1000))
        assertEquals(100, UploadWords.percent(1000, 1000))
        assertEquals(100, UploadWords.percent(2000, 1000))
        assertEquals(0, UploadWords.percent(5, 0))
    }

    @Test
    fun aFullDriveIsSaidInPlainWords() {
        assertEquals("Google Drive is full. Clips are waiting on this phone", UploadWords.refused(403, "storageQuotaExceeded", "sending a clip"))
    }

    @Test
    fun anyOtherRefusalSaysWhereItHappenedAndGooglesReason() {
        val words = UploadWords.refused(403, "insufficientFilePermissions", "finding the camera's folder in Drive")
        assertTrue(words.contains("finding the camera's folder in Drive"))
        assertTrue(words.contains("403"))
        assertTrue(words.contains("insufficientFilePermissions"))
        assertTrue(UploadWords.refused(400, null, "sending a clip").endsWith("(code 400)"))
    }

    @Test
    fun aBusyOrFaultyDriveIsNotBlamedOnTheUser() {
        assertTrue(UploadWords.refused(429, null, "sending a clip").contains("busy"))
        assertTrue(UploadWords.refused(403, "userRateLimitExceeded", "sending a clip").contains("busy"))
        assertTrue(UploadWords.refused(503, null, "sending a clip").contains("fault of its own"))
    }

    @Test
    fun googlesReasonIsReadFromTheReply() {
        assertEquals(
            "storageQuotaExceeded",
            UploadPlan.reason("""{"error":{"code":403,"message":"x","errors":[{"domain":"usageLimits","reason":"storageQuotaExceeded"}]}}"""),
        )
        assertEquals("PERMISSION_DENIED", UploadPlan.reason("""{"error":{"code":403,"message":"x","status":"PERMISSION_DENIED"}}"""))
        assertNull(UploadPlan.reason("not json"))
        assertNull(UploadPlan.reason(""))
        assertNull(UploadPlan.reason("""{"id":"abc"}"""))
    }

    @Test
    fun theLogKeepsOnlyTheNewestLines() {
        val lines = (1..70).map { "line $it" }
        val kept = UploadLog.trimmed(lines, 60)
        assertEquals(60, kept.size)
        assertEquals("line 11", kept.first())
        assertEquals("line 70", kept.last())
        assertEquals(listOf("a"), UploadLog.trimmed(listOf("a"), 60))
    }

    // ------------------------------------------------------------------ recordings on the camera phone

    private fun file(day: String, time: String, size: Long = 1000, modifiedMs: Long = 0) =
        RollingFile(day, time, "/x/$day/$time.mp4", size, modifiedMs)

    @Test
    fun rollingFileNamesGiveTheirStartTime() {
        assertEquals("14:03:59", LocalFootage.timeOf("14-03-59.mp4"))
        assertNull(LocalFootage.timeOf("14-03-59.mp4.part"))
        assertNull(LocalFootage.timeOf("notes.txt"))
        assertTrue(LocalFootage.isDay("2026-11-15"))
        assertFalse(LocalFootage.isDay("frames"))
    }

    @Test
    fun theFileStillBeingWrittenIsLeftOut() {
        val now = 1_000_000L
        val files = listOf(
            file("2026-11-15", "10:01:00", modifiedMs = now - 500),
            file("2026-11-15", "10:00:00", modifiedMs = now - 61_000),
            file("2026-11-15", "09:59:00", size = 0, modifiedMs = now - 121_000),
            file("2026-11-14", "23:59:00", modifiedMs = now - 900_000),
        )
        val playable = LocalFootage.playable(files, now)
        assertEquals(listOf("23:59:00", "10:00:00"), playable.map { it.time })
    }

    @Test
    fun aDaysFilesAreGroupedByHourInOrder() {
        val hours = LocalFootage.byHour(listOf(file("d", "14:30:00"), file("d", "09:05:00"), file("d", "14:01:00"), file("d", "09:59:10")))
        assertEquals(listOf("09:00", "14:00"), hours.map { it.first })
        assertEquals(listOf("09:05:00", "09:59:10"), hours[0].second.map { it.time })
        assertEquals(listOf("14:01:00", "14:30:00"), hours[1].second.map { it.time })
    }

    @Test
    fun skippingStaysInsideTheList() {
        assertEquals(0, LocalFootage.skip(3, -10, 20))
        assertEquals(13, LocalFootage.skip(3, 10, 20))
        assertEquals(19, LocalFootage.skip(15, 10, 20))
        assertEquals(4, LocalFootage.skip(3, 1, 20))
        assertEquals(0, LocalFootage.skip(0, 1, 0))
    }

    @Test
    fun daysAreNamedTheWayPeopleSayThem() {
        val today = LocalDate.of(2026, 11, 15)
        assertEquals("Today", LocalFootage.dayLabel("2026-11-15", today))
        assertEquals("Yesterday", LocalFootage.dayLabel("2026-11-14", today))
        assertEquals("Fri 13 Nov", LocalFootage.dayLabel("2026-11-13", today))
        assertEquals("rubbish", LocalFootage.dayLabel("rubbish", today))
    }

    @Test
    fun sizesAndLengthsReadPlainly() {
        assertEquals("1 KB", LocalFootage.sizeText(10))
        assertEquals("640 KB", LocalFootage.sizeText(640 * 1024))
        assertEquals("12 MB", LocalFootage.sizeText(12L * 1024 * 1024 + 5))
        assertEquals("1.3 GB", LocalFootage.sizeText((1.3 * 1024 * 1024 * 1024).toLong()))
        assertEquals("0:42", LocalFootage.lengthText(42_000))
        assertEquals("8:05", LocalFootage.lengthText(485_900))
    }
}
