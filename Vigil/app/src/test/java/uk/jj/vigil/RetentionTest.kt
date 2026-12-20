// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.core.EventRecord
import uk.jj.vigil.core.EventType
import uk.jj.vigil.drive.Retention

class RetentionTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000L * day

    private fun record(id: String, ageDays: Int, uploaded: Boolean = true, starred: Boolean = false) = EventRecord(
        id = id, cameraId = "cam", startMs = now - ageDays * day, endMs = now - ageDays * day + 10_000,
        types = setOf(EventType.MOTION), clipFile = "$id.mp4",
        driveFileId = if (uploaded) "drive-$id" else null, starred = starred,
    )

    @Test
    fun oldUploadedUnstarredClipsExpire() {
        val records = listOf(record("a", 31), record("b", 29), record("c", 45, starred = true), record("d", 60, uploaded = false))
        assertEquals(setOf("a"), Retention.expired(records, now, 30))
    }

    @Test
    fun retentionOfLessThanOneDayIsTreatedAsOneDay() {
        assertEquals(now - day, Retention.cutoffMs(now, 0))
    }

    @Test
    fun localCopiesAreDroppedOldestFirstUntilUnderTheCap() {
        val records = listOf(record("new", 1), record("mid", 2), record("old", 3))
        val drop = Retention.localCopiesToDrop(records, localSize = { 100 }, capBytes = 150)
        assertEquals(listOf("old", "mid"), drop.map { it.id })
    }

    @Test
    fun clipsNotYetUploadedAreNeverDropped() {
        val records = listOf(record("pending", 5, uploaded = false), record("done", 1))
        val drop = Retention.localCopiesToDrop(records, localSize = { 100 }, capBytes = 0)
        assertEquals(listOf("done"), drop.map { it.id })
    }

    @Test
    fun nothingIsDroppedWhenUnderTheCap() {
        val records = listOf(record("a", 1), record("b", 2))
        assertTrue(Retention.localCopiesToDrop(records, localSize = { 100 }, capBytes = 1_000).isEmpty())
    }

    @Test
    fun unsentClipsAreLeftAloneWhileThereIsRoom() {
        val records = listOf(record("a", 3, uploaded = false), record("b", 2, uploaded = false))
        assertTrue(Retention.unsentToDrop(records, localSize = { 100 }, capBytes = 200).isEmpty())
    }

    @Test
    fun theOldestUnsentClipsGoFirstWhenThePhoneIsFilling() {
        val records = listOf(
            record("newest", 1, uploaded = false), record("middle", 2, uploaded = false), record("oldest", 3, uploaded = false),
        )
        val drop = Retention.unsentToDrop(records, localSize = { 100 }, capBytes = 150)
        assertEquals(listOf("oldest", "middle"), drop.map { it.id })
    }

    @Test
    fun clipsAlreadyInDriveDoNotCountTowardsTheUnsentLimit() {
        val records = listOf(record("sent", 5), record("waiting", 1, uploaded = false))
        assertTrue(Retention.unsentToDrop(records, localSize = { 100 }, capBytes = 100).isEmpty())
    }
}
