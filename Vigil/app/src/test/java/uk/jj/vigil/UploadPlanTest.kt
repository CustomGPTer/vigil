// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.drive.UploadPlan

class UploadPlanTest {

    @Test
    fun piecesAreAMultipleOf256KilobytesAsDriveRequires() {
        assertEquals(0L, UploadPlan.PIECE_BYTES % (256 * 1024))
    }

    @Test
    fun contentRangeNamesTheFirstAndLastByteOfThePiece() {
        assertEquals("bytes 0-99/250", UploadPlan.contentRange(0, 100, 250))
        assertEquals("bytes 200-249/250", UploadPlan.contentRange(200, 50, 250))
        assertEquals("bytes */0", UploadPlan.contentRange(0, 0, 0))
    }

    @Test
    fun carriesOnFromTheByteAfterTheLastOneDriveHas() {
        assertEquals(8_388_608L, UploadPlan.nextOffset("bytes=0-8388607"))
        assertEquals(43L, UploadPlan.nextOffset("bytes=0-42"))
    }

    @Test
    fun startsAgainFromTheBeginningWhenDriveHasNothing() {
        assertEquals(0L, UploadPlan.nextOffset(null))
        assertEquals(0L, UploadPlan.nextOffset(""))
        assertEquals(0L, UploadPlan.nextOffset("nonsense"))
    }

    @Test
    fun waitsLongerAfterEachFailureButNeverMoreThanHalfAMinute() {
        assertEquals(1_000L, UploadPlan.pauseMs(1))
        assertEquals(2_000L, UploadPlan.pauseMs(2))
        assertEquals(4_000L, UploadPlan.pauseMs(3))
        assertTrue((1..20).all { UploadPlan.pauseMs(it) <= 30_000L })
    }
}
