// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uk.jj.vigil.drive.DriveApi
import uk.jj.vigil.drive.DriveException
import uk.jj.vigil.drive.UploadPlan
import java.io.File

/**
 * Runs the real Drive code against a pretend Drive on this computer, to check that folders are found or
 * made once, that a long upload goes up in pieces and picks up where it left off, and that nothing can
 * go round for ever.
 */
class DriveApiTest {

    @get:Rule val temp = TemporaryFolder()
    private lateinit var server: MockWebServer
    private lateinit var api: DriveApi

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
        val root = server.url("/").toString().trimEnd('/')
        api = DriveApi({ "token" }, base = "$root/drive/v3", uploadBase = "$root/upload/drive/v3")
    }

    @After
    fun stop() = server.shutdown()

    private fun fileOf(bytes: Int): File = temp.newFile().apply { writeBytes(ByteArray(bytes) { (it % 251).toByte() }) }

    @Test
    fun usesTheOldestFolderWhenThereAreTwoOfTheSameName() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"files":[{"id":"older","name":"Vigil","createdTime":"2026-11-15T16:17:27.694Z"},{"id":"newer","name":"Vigil","createdTime":"2026-11-15T16:17:27.909Z"}]}"""))
        assertEquals("older", api.ensureFolder("Vigil", "root"))
        val asked = server.takeRequest()
        assertEquals("createdTime", asked.requestUrl!!.queryParameter("orderBy"))
        assertTrue(asked.requestUrl!!.queryParameter("q")!!.contains("'root' in parents"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun makesTheFolderWhenItIsNotThere() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"files":[]}"""))
        server.enqueue(MockResponse().setBody("""{"id":"made"}"""))
        assertEquals("made", api.ensureFolder("Front door", "parent1"))
        server.takeRequest()
        val create = server.takeRequest()
        assertEquals("POST", create.method)
        val body = create.body.readUtf8()
        assertTrue(body.contains("\"Front door\""))
        assertTrue(body.contains("\"parent1\""))
    }

    @Test
    fun aRefusalCarriesGooglesReason() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("""{"error":{"code":403,"message":"The user's Drive storage quota has been exceeded.","errors":[{"domain":"usageLimits","reason":"storageQuotaExceeded"}]}}"""),
        )
        try {
            api.ensureFolder("Vigil", "root")
            fail("should have thrown")
        } catch (e: DriveException) {
            assertEquals(403, e.code)
            assertEquals("storageQuotaExceeded", e.reason)
        }
    }

    /** A pretend Drive upload session that keeps what it is sent, and can be told to misbehave. */
    private class Session(val total: Int) : Dispatcher() {
        val got = java.io.ByteArrayOutputStream()
        /** Answer the next piece with "busy" without keeping it. */
        var busyNext = 0
        /** Keep the next piece but answer "busy", as when the reply is lost on the way back. */
        var keepButFailNext = 0
        var stuck = false
        var pieces = 0
        var questions = 0

        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.method == "POST") {
                return if (request.requestUrl!!.queryParameter("uploadType") == "multipart") MockResponse().setBody("""{"id":"small1"}""")
                else MockResponse().setHeader("Location", request.requestUrl!!.resolve("/session").toString())
            }
            val range = request.getHeader("Content-Range").orEmpty()
            if (range.startsWith("bytes */")) {
                questions++
                return progress()
            }
            pieces++
            if (busyNext > 0) {
                busyNext--
                return MockResponse().setResponseCode(503)
            }
            if (stuck) return progress()
            val from = range.removePrefix("bytes ").substringBefore('-').toInt()
            if (keepButFailNext > 0) {
                keepButFailNext--
                if (from == got.size()) got.write(request.body.readByteArray())
                return MockResponse().setResponseCode(503)
            }
            // Like Drive, only take a piece that starts where the last one ended.
            if (from == got.size()) got.write(request.body.readByteArray())
            return if (got.size() >= total) MockResponse().setBody("""{"id":"file1"}""") else progress()
        }

        private fun progress(): MockResponse {
            val reply = MockResponse().setResponseCode(308)
            if (got.size() > 0) reply.setHeader("Range", "bytes=0-${got.size() - 1}")
            return reply
        }
    }

    @Test
    fun aLongFileGoesUpInPiecesAndArrivesWhole() = runBlocking {
        val size = (UploadPlan.PIECE_BYTES * 2 + 12_345).toInt()
        val file = fileOf(size)
        val session = Session(size)
        server.dispatcher = session
        val seen = ArrayList<Long>()
        val id = api.upload(file, "clip.mp4", "video/mp4", "folder", mapOf("vigil" to "clip")) { sent, _ -> seen += sent }
        assertEquals("file1", id)
        assertEquals(3, session.pieces)
        assertTrue(file.readBytes().contentEquals(session.got.toByteArray()))
        assertEquals(listOf(0L, UploadPlan.PIECE_BYTES, UploadPlan.PIECE_BYTES * 2), seen)
    }

    @Test
    fun aFailedPieceIsSentAgainAfterAskingDriveHowFarItGot() = runBlocking {
        val size = (UploadPlan.PIECE_BYTES + 5_000).toInt()
        val file = fileOf(size)
        val session = Session(size)
        session.busyNext = 1
        server.dispatcher = session
        val id = api.upload(file, "clip.mp4", "video/mp4", "folder", emptyMap())
        assertEquals("file1", id)
        assertEquals(1, session.questions)
        assertTrue(file.readBytes().contentEquals(session.got.toByteArray()))
    }

    @Test
    fun aPieceThatArrivedButWhoseReplyWasLostIsNotSentTwice() = runBlocking {
        val size = (UploadPlan.PIECE_BYTES * 2 + 77).toInt()
        val file = fileOf(size)
        val session = Session(size)
        session.keepButFailNext = 1
        server.dispatcher = session
        val id = api.upload(file, "clip.mp4", "video/mp4", "folder", emptyMap())
        assertEquals("file1", id)
        assertEquals(1, session.questions)
        // Three pieces in all: the first is not repeated.
        assertEquals(3, session.pieces)
        assertTrue(file.readBytes().contentEquals(session.got.toByteArray()))
    }

    @Test
    fun givesUpRatherThanGoingRoundForEverWhenDriveTakesNothing() {
        val file = fileOf(4_000)
        val session = Session(4_000)
        session.stuck = true
        server.dispatcher = session
        try {
            runBlocking { api.upload(file, "clip.mp4", "video/mp4", "folder", emptyMap()) }
            fail("should have given up")
        } catch (e: java.io.IOException) {
            assertTrue(session.pieces <= UploadPlan.MAX_FAILURES + 1)
        }
    }

    @Test
    fun anEmptyFileStillUploads() = runBlocking {
        val file = fileOf(0)
        val session = Session(0)
        server.dispatcher = session
        assertEquals("small1", api.upload(file, "empty.jpg", "image/jpeg", "folder", emptyMap()))
        assertEquals(0, session.pieces)
    }
}
