// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.core.LanCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

class LanCodecTest {

    private val key = LanCodec.newKey()
    private val otherKey = LanCodec.newKey()

    @Test
    fun keysAreRandom() {
        assertNotEquals(key, otherKey)
    }

    @Test
    fun aRequestSignedWithTheSharedKeyIsAccepted() {
        val request = LanCodec.request(key, "cam-1", "session-1", "v=0 offer")
        assertTrue(LanCodec.accepts(key, "cam-1", request))
    }

    @Test
    fun aRequestFromADeviceWithoutTheKeyIsRefused() {
        val request = LanCodec.request(otherKey, "cam-1", "session-1", "v=0 offer")
        assertFalse(LanCodec.accepts(key, "cam-1", request))
    }

    @Test
    fun aRequestMeantForAnotherCameraIsRefused() {
        val request = LanCodec.request(key, "cam-2", "session-1", "v=0 offer")
        assertFalse(LanCodec.accepts(key, "cam-1", request))
    }

    @Test
    fun aTamperedRequestIsRefused() {
        val request = LanCodec.request(key, "cam-1", "session-1", "v=0 offer")
        assertFalse(LanCodec.accepts(key, "cam-1", request.copy(sdp = "v=0 something else")))
        assertFalse(LanCodec.accepts(key, "cam-1", request.copy(session = "session-2")))
    }

    @Test
    fun movingTextBetweenFieldsDoesNotKeepTheSignatureValid() {
        val request = LanCodec.request(key, "cam-1", "ab", "c", nonce = "n")
        assertFalse(LanCodec.accepts(key, "cam-1", request.copy(session = "a", sdp = "bc")))
    }

    @Test
    fun theReplyIsCheckedAgainstTheRequestItAnswers() {
        val request = LanCodec.request(key, "cam-1", "session-1", "v=0 offer")
        val reply = LanCodec.reply(key, request, "v=0 answer")
        assertTrue(LanCodec.accepts(key, request, reply))
        assertFalse(LanCodec.accepts(key, request, reply.copy(sdp = "v=0 forged")))
        assertFalse(LanCodec.accepts(otherKey, request, reply))
    }

    @Test
    fun anOldReplyCannotBeReplayedToANewRequest() {
        val first = LanCodec.request(key, "cam-1", "session-1", "v=0 offer")
        val reply = LanCodec.reply(key, first, "v=0 answer")
        val second = LanCodec.request(key, "cam-1", "session-1", "v=0 offer")
        assertFalse(LanCodec.accepts(key, second, reply))
    }

    @Test
    fun anErrorReplyIsNeverAccepted() {
        val request = LanCodec.request(key, "cam-1", "session-1", "v=0 offer")
        assertFalse(LanCodec.accepts(key, request, LanCodec.Reply(error = "refused")))
    }

    @Test
    fun messagesSurviveTheWire() {
        val request = LanCodec.request(key, "cam-1", "session-1", "v=0\r\na=line with \"quotes\"\r\n")
        val buffer = ByteArrayOutputStream()
        LanCodec.writeFrame(DataOutputStream(buffer), LanCodec.encode(request))
        val read = LanCodec.readFrame(DataInputStream(ByteArrayInputStream(buffer.toByteArray())))
        assertEquals(request, LanCodec.decodeRequest(read))
        assertArrayEquals(LanCodec.encode(request), read)
    }

    @Test(expected = IOException::class)
    fun anOversizedMessageIsRejectedBeforeReading() {
        val bytes = ByteArrayOutputStream().also { DataOutputStream(it).writeInt(LanCodec.MAX_FRAME_BYTES + 1) }.toByteArray()
        LanCodec.readFrame(DataInputStream(ByteArrayInputStream(bytes)))
    }

    @Test
    fun rubbishDecodesToNothing() {
        assertNull(LanCodec.decodeRequest("hello".toByteArray()))
        assertNull(LanCodec.decodeReply(ByteArray(0)))
    }
}

/** The whole exchange over real sockets on this machine, camera on one end and viewer on the other. */
class LanExchangeTest {

    private val key = LanCodec.newKey()

    private fun exchange(viewerKey: String, cameraAnswer: suspend (String, String) -> String?, viewerCameraId: String = "cam-1"): String? {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val camera = Thread {
                server.accept().use { socket ->
                    kotlinx.coroutines.runBlocking {
                        LanCodec.serve(DataInputStream(socket.getInputStream()), DataOutputStream(socket.getOutputStream()), key, "cam-1", cameraAnswer)
                    }
                }
            }.apply { start() }
            val result = java.net.Socket(java.net.InetAddress.getLoopbackAddress(), server.localPort).use { socket ->
                socket.soTimeout = 5_000
                LanCodec.ask(DataInputStream(socket.getInputStream()), DataOutputStream(socket.getOutputStream()), viewerKey, viewerCameraId, "session-9", "v=0 offer")
            }
            camera.join(5_000)
            return result
        }
    }

    @Test
    fun viewerWithTheKeyGetsTheCamerasAnswer() {
        var seen: Pair<String, String>? = null
        val answer = exchange(key, { session, sdp -> seen = session to sdp; "v=0 answer" })
        assertEquals("v=0 answer", answer)
        assertEquals("session-9" to "v=0 offer", seen)
    }

    @Test
    fun viewerWithoutTheKeyGetsNothingAndTheCameraIsNeverAsked() {
        var asked = false
        val answer = exchange(LanCodec.newKey(), { _, _ -> asked = true; "v=0 answer" })
        assertNull(answer)
        assertFalse(asked)
    }

    @Test
    fun aBusyCameraGivesNoAnswer() {
        assertNull(exchange(key, { _, _ -> null }))
    }

    @Test
    fun aRequestForADifferentCameraIsRefused() {
        assertNull(exchange(key, { _, _ -> "v=0 answer" }, viewerCameraId = "cam-2"))
    }
}
