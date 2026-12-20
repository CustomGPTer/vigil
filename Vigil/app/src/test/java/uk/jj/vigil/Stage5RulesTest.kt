// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import uk.jj.vigil.camera.NightSwitch
import uk.jj.vigil.camera.ai.AiHelper
import uk.jj.vigil.camera.links.H264
import uk.jj.vigil.camera.links.RtpPacketizer
import uk.jj.vigil.camera.links.RtspAuth
import uk.jj.vigil.camera.links.RtspServer
import uk.jj.vigil.camera.links.Webhook
import uk.jj.vigil.core.AiOptions
import uk.jj.vigil.core.AiProvider
import uk.jj.vigil.core.Alert
import uk.jj.vigil.core.ClipCrypto
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.WrongPassphraseException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ClipCryptoTest {
    private val salt = ByteArray(16) { it.toByte() }
    private val key = ClipCrypto.deriveKey("correct horse battery staple", salt)

    private fun seal(plain: ByteArray, piece: Int = 16): ByteArray =
        ByteArrayOutputStream().also { ClipCrypto.encrypt(ByteArrayInputStream(plain), it, key, salt, piece) }.toByteArray()

    private fun open(sealed: ByteArray, with: javax.crypto.SecretKey = key): ByteArray =
        ByteArrayOutputStream().also { ClipCrypto.decrypt(ByteArrayInputStream(sealed), it) { with } }.toByteArray()

    @Test fun `recordings of every awkward length survive`() {
        for (length in listOf(0, 1, 15, 16, 17, 31, 32, 33, 48, 100, 1000)) {
            val plain = ByteArray(length) { (it * 31 + 7).toByte() }
            assertArrayEquals("length $length", plain, open(seal(plain)))
        }
    }

    @Test fun `a large recording is sealed in pieces`() {
        val plain = ByteArray(3 * 1024 * 1024 + 123) { (it % 251).toByte() }
        val sealed = ByteArrayOutputStream().also { ClipCrypto.encrypt(ByteArrayInputStream(plain), it, key, salt) }.toByteArray()
        assertTrue(ClipCrypto.isEncrypted(sealed))
        assertFalse(ClipCrypto.isEncrypted(plain))
        // Header, plus a 16-byte seal on each of the four pieces.
        assertEquals(plain.size + 37 + 4 * 16, sealed.size)
        assertArrayEquals(plain, open(sealed))
    }

    @Test fun `the wrong passphrase is recognised`() {
        val sealed = seal(ByteArray(40) { it.toByte() })
        val wrong = ClipCrypto.deriveKey("correct horse battery stapler", salt)
        try {
            open(sealed, wrong)
            fail("opened with the wrong passphrase")
        } catch (expected: WrongPassphraseException) {
        }
        assertFalse(ClipCrypto.keyCheck(key) == ClipCrypto.keyCheck(wrong))
    }

    @Test fun `tampering and truncation are detected`() {
        val sealed = seal(ByteArray(40) { it.toByte() })
        val flipped = sealed.copyOf().also { it[it.size - 20] = (it[it.size - 20].toInt() xor 1).toByte() }
        try { open(flipped); fail("accepted a changed file") } catch (expected: IOException) { }
        // Cutting the file off at a piece boundary must not pass as a shorter recording.
        val cut = sealed.copyOf(37 + 32)
        try { open(cut); fail("accepted a cut-off file") } catch (expected: IOException) { }
        try { open(ByteArray(10)); fail("accepted rubbish") } catch (expected: IOException) { }
    }

    @Test fun `matches an independent implementation of the same format`() {
        // Made with a separate implementation (PBKDF2-HMAC-SHA256, 150,000 rounds; AES-256-GCM).
        assertEquals("b6e4e543c75d7c44082566b9e41ceea377ebc894871d1ec2452e24bd03c86775", ClipCrypto.hex(key.encoded))
        assertEquals("08a7f244f910f729", ClipCrypto.keyCheck(key))
        val sealed = ClipCrypto.unhex(
            "564947494c454e4301000102030405060708090a0b0c0d0e0f6465666768696a6b00000010da10c7b25926511386349c336be79f057fa96a1f74db76f957083bbd2c1f4a131b3f08510600de51c9886525406d3cfcfa1b32ce312487d332ab8572caad521f7fe475f26e4d4ef62b3e1d0305118e87b389d2467a9b0dc5",
        )!!
        val plain = ClipCrypto.unhex("030a11181f262d343b424950575e656c737a81888f969da4abb2b9c0c7ced5dce3eaf1f8ff060d14")!!
        assertArrayEquals(plain, open(sealed))
    }

    @Test fun `hex helpers`() {
        assertArrayEquals(byteArrayOf(0, 15, -1), ClipCrypto.unhex("000fff"))
        assertNull(ClipCrypto.unhex("abc"))
        assertNull(ClipCrypto.unhex("zz"))
        assertEquals("000fff", ClipCrypto.hex(byteArrayOf(0, 15, -1)))
    }
}

class WebhookTest {
    private val alert = Alert("a1", "cam-1", "Front door", setOf(EventType.MOTION, EventType.PERSON), 1_800_000_000_000L, critical = false)

    @Test fun `the notice says what happened, where and when`() {
        val body = Webhook.body(alert, "1.0")
        assertTrue(body.contains("\"event\":\"person\""))
        assertTrue(body.contains("\"types\":[\"person\",\"motion\"]"))
        assertTrue(body.contains("\"camera\":\"Front door\""))
        assertTrue(body.contains("\"time\":\"2027-01-15T08:00:00Z\""))
        assertTrue(body.contains("\"critical\":false"))
    }

    @Test fun `signature matches an independent calculation`() {
        assertEquals("sha256=5910e62016ef5034272c926c27071992a465c2335cecf41851bda071577f4f6d", Webhook.signature("s3cret", "{\"a\":1}"))
    }

    @Test fun `only web addresses are accepted`() {
        assertTrue(Webhook.isValidUrl("https://example.com/hook"))
        assertTrue(Webhook.isValidUrl(" http://192.168.1.20:8123/api/webhook/abc "))
        assertFalse(Webhook.isValidUrl("ftp://example.com"))
        assertFalse(Webhook.isValidUrl("example.com/hook"))
        assertFalse(Webhook.isValidUrl("https://"))
        assertFalse(Webhook.isValidUrl(""))
    }
}

class AiHelperTest {
    private fun options(provider: AiProvider, base: String = "") = AiOptions(true, provider, base, " key-123 ", " model-x ")

    @Test fun `OpenAI-style request`() {
        val request = AiHelper.describeRequest(options(AiProvider.OPENAI), "QUJD")
        assertEquals("https://api.openai.com/v1/chat/completions", request.url)
        assertEquals("Bearer key-123", request.headers["Authorization"])
        assertTrue(request.body!!.contains("\"model\":\"model-x\""))
        assertTrue(request.body!!.contains("data:image/jpeg;base64,QUJD"))
        val custom = AiHelper.describeRequest(options(AiProvider.CUSTOM, "http://192.168.1.5:11434/v1/"), "QUJD")
        assertEquals("http://192.168.1.5:11434/v1/chat/completions", custom.url)
    }

    @Test fun `Gemini request`() {
        val request = AiHelper.describeRequest(options(AiProvider.GEMINI).copy(model = "models/flash-x"), "QUJD")
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/flash-x:generateContent", request.url)
        assertEquals("key-123", request.headers["x-goog-api-key"])
        assertTrue(request.body!!.contains("\"inline_data\":{\"mime_type\":\"image/jpeg\",\"data\":\"QUJD\"}"))
        // The key travels in a header, never in the address.
        assertFalse(request.url.contains("key"))
    }

    @Test fun `Anthropic request`() {
        val request = AiHelper.describeRequest(options(AiProvider.ANTHROPIC), "QUJD")
        assertEquals("https://api.anthropic.com/v1/messages", request.url)
        assertEquals("key-123", request.headers["x-api-key"])
        assertEquals("2023-06-01", request.headers["anthropic-version"])
        assertTrue(request.body!!.contains("\"media_type\":\"image/jpeg\""))
        assertTrue(request.body!!.contains("\"max_tokens\":120"))
    }

    @Test fun `descriptions are read from each service's reply`() {
        assertEquals(
            "A person in a red coat is at the door.",
            AiHelper.parseDescription(AiProvider.OPENAI, """{"choices":[{"message":{"role":"assistant","content":" \"A person in a red coat\n is at the door.\" "}}]}"""),
        )
        assertEquals(
            "A cat is on the sofa.",
            AiHelper.parseDescription(AiProvider.GEMINI, """{"candidates":[{"content":{"parts":[{"text":"A cat is"},{"text":"on the sofa."}]}}]}"""),
        )
        assertEquals(
            "A van is parked outside.",
            AiHelper.parseDescription(AiProvider.ANTHROPIC, """{"content":[{"type":"thinking","thinking":"hm"},{"type":"text","text":"A van is parked outside."}]}"""),
        )
        assertNull(AiHelper.parseDescription(AiProvider.OPENAI, """{"choices":[]}"""))
        assertNull(AiHelper.parseDescription(AiProvider.OPENAI, "not json"))
    }

    @Test fun `long descriptions are cut to fit a Drive label`() {
        val line = AiHelper.tidy("word ".repeat(60))!!
        assertTrue(line.length <= 110)
        assertTrue(line.endsWith("…"))
        // Drive allows 124 bytes for a label's name and value; the ellipsis is three bytes.
        assertTrue("note".length + line.toByteArray(Charsets.UTF_8).size <= 124)
        assertNull(AiHelper.tidy("   "))
    }

    @Test fun `model lists leave out models that cannot describe a picture`() {
        val openai = AiHelper.parseModels(AiProvider.OPENAI, """{"data":[{"id":"chat-b"},{"id":"text-embedding-3"},{"id":"chat-a"},{"id":"tts-1"}]}""")
        assertEquals(listOf("chat-a", "chat-b"), openai)
        val gemini = AiHelper.parseModels(
            AiProvider.GEMINI,
            """{"models":[{"name":"models/flash-x","supportedGenerationMethods":["generateContent"]},{"name":"models/embed-y","supportedGenerationMethods":["embedContent"]}]}""",
        )
        assertEquals(listOf("flash-x"), gemini)
        assertTrue(AiHelper.parseModels(AiProvider.ANTHROPIC, "{}").isEmpty())
    }

    @Test fun `a refusal's own explanation is passed on`() {
        assertEquals("Incorrect API key provided", AiHelper.parseError("""{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}"""))
        assertNull(AiHelper.parseError("<html>"))
    }

    @Test fun `helper is only ready with everything filled in`() {
        assertFalse(AiOptions().ready)
        assertFalse(AiOptions(on = true, key = "k").ready)
        assertTrue(AiOptions(on = true, key = "k", model = "m").ready)
        assertFalse(AiOptions(on = true, provider = AiProvider.CUSTOM, key = "k", model = "m").ready)
        assertTrue(AiOptions(on = true, provider = AiProvider.CUSTOM, baseUrl = "http://x/v1", key = "k", model = "m").ready)
    }
}

class NightSwitchTest {
    @Test fun `comes on only after the scene has stayed dark`() {
        val night = NightSwitch()
        assertFalse(night.update(20f, 0))
        assertFalse(night.update(20f, 4_000))
        // A flash of light restarts the count.
        assertFalse(night.update(90f, 4_500))
        assertFalse(night.update(20f, 5_000))
        assertFalse(night.update(20f, 9_000))
        assertTrue(night.update(20f, 10_000))
    }

    @Test fun `its own brightening does not switch it back off`() {
        val night = NightSwitch()
        night.update(20f, 0)
        assertTrue(night.update(20f, 5_000))
        // Longer exposures lift the picture well above the "dark" line; that must not end night mode.
        for (t in 6_000L..60_000L step 1_000) assertTrue(night.update(85f, t))
        // Daylight does, once it has lasted.
        assertTrue(night.update(150f, 61_000))
        assertTrue(night.update(150f, 70_000))
        assertFalse(night.update(150f, 71_000))
    }

    @Test fun `picks the range that allows the longest exposure`() {
        assertEquals(5 to 30, NightSwitch.pickRange(listOf(15 to 30, 30 to 30, 7 to 30, 5 to 15, 5 to 30)))
        assertEquals(7 to 15, NightSwitch.pickRange(listOf(15 to 15, 7 to 15, 24 to 30)))
        assertNull(NightSwitch.pickRange(listOf(15 to 30, 30 to 30)))
        assertNull(NightSwitch.pickRange(emptyList()))
    }
}

class RtspPiecesTest {
    @Test fun `video is split at its start codes`() {
        val stream = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 4, 5, 6)
        val units = H264.split(stream)
        assertEquals(3, units.size)
        assertArrayEquals(byteArrayOf(0x67, 1, 2), units[0])
        assertArrayEquals(byteArrayOf(0x68, 3), units[1])
        assertArrayEquals(byteArrayOf(0x65, 4, 5, 6), units[2])
        assertEquals(listOf(H264.NAL_SPS, H264.NAL_PPS, H264.NAL_KEY_SLICE), units.map { H264.type(it) })
        assertTrue(H264.split(ByteArray(0)).isEmpty())
    }

    @Test fun `a small unit travels whole`() {
        val packets = RtpPacketizer(ssrc = 0x01020304).packets(byteArrayOf(0x65, 9, 8, 7), timestamp = 90_000, endOfFrame = true)
        assertEquals(1, packets.size)
        val p = packets[0]
        assertEquals(0x80.toByte(), p[0])
        assertEquals((0x80 or 96).toByte(), p[1]) // marker set, payload type 96
        assertArrayEquals(byteArrayOf(0, 1, 0x5F, 0x90.toByte()), p.copyOfRange(4, 8))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), p.copyOfRange(8, 12))
        assertArrayEquals(byteArrayOf(0x65, 9, 8, 7), p.copyOfRange(12, p.size))
    }

    @Test fun `a large unit is cut up and can be put back together`() {
        val unit = ByteArray(5000) { if (it == 0) 0x65 else (it % 200).toByte() }
        val packetizer = RtpPacketizer(ssrc = 7, maxPayload = 1400)
        val first = packetizer.sequence
        val packets = packetizer.packets(unit, timestamp = 1, endOfFrame = true)
        assertTrue(packets.size >= 4)
        val rebuilt = ByteArrayOutputStream()
        packets.forEachIndexed { index, p ->
            assertTrue(p.size <= 1400 + 12)
            assertEquals((first + index) and 0xFFFF, ((p[2].toInt() and 0xFF) shl 8) or (p[3].toInt() and 0xFF))
            assertEquals(28, p[12].toInt() and 0x1F) // FU-A
            val header = p[13].toInt()
            assertEquals(index == 0, header and 0x80 != 0)
            assertEquals(index == packets.lastIndex, header and 0x40 != 0)
            assertEquals(index == packets.lastIndex, p[1].toInt() and 0x80 != 0)
            if (index == 0) rebuilt.write((p[12].toInt() and 0xE0) or (header and 0x1F))
            rebuilt.write(p, 14, p.size - 14)
        }
        assertArrayEquals(unit, rebuilt.toByteArray())
    }

    @Test fun `password check matches an independent calculation`() {
        val expected = "0f3242c947966098b72a814adfdcd3d9"
        assertEquals(expected, RtspAuth.expected("vigil", "Vigil", "secret12", "DESCRIBE", "rtsp://127.0.0.1:8554/live", "abc123"))
        val header = """Digest username="vigil", realm="Vigil", nonce="abc123", uri="rtsp://127.0.0.1:8554/live", response="$expected""""
        assertTrue(RtspAuth.accepts(header, "vigil", "Vigil", "secret12", "DESCRIBE", "abc123"))
        assertFalse(RtspAuth.accepts(header, "vigil", "Vigil", "another1", "DESCRIBE", "abc123"))
        assertFalse(RtspAuth.accepts(header, "vigil", "Vigil", "secret12", "DESCRIBE", "stale"))
        assertFalse(RtspAuth.accepts(header, "vigil", "Vigil", "secret12", "PLAY", "abc123"))
        assertFalse(RtspAuth.accepts(null, "vigil", "Vigil", "secret12", "DESCRIBE", "abc123"))
        assertFalse(RtspAuth.accepts("Basic dmlnaWw6c2VjcmV0MTI=", "vigil", "Vigil", "secret12", "DESCRIBE", "abc123"))
    }
}

/**
 * Runs the real server and has a real player (ffmpeg) connect, log in and decode the video.
 * Skipped on a computer without ffmpeg.
 */
class RtspPlayerTest {
    private fun has(tool: String): Boolean =
        runCatching { ProcessBuilder(tool, "-version").redirectErrorStream(true).start().waitFor(10, TimeUnit.SECONDS) }.getOrDefault(false)

    private fun run(vararg command: String, seconds: Long = 40): Pair<Int, String> {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = thread { process.inputStream.bufferedReader().forEachLine { output.appendLine(it) } }
        if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return -1 to output.toString()
        }
        reader.join(2000)
        return process.exitValue() to output.toString()
    }

    @Test fun `a real player can log in and watch`() {
        assumeTrue(has("ffmpeg") && has("ffprobe"))
        val dir = File(System.getProperty("java.io.tmpdir"), "vigil-rtsp-test").apply { mkdirs() }
        val source = File(dir, "source.h264")
        val made = run(
            "ffmpeg", "-y", "-f", "lavfi", "-i", "testsrc=size=640x360:rate=15", "-t", "4", "-c:v", "libx264",
            "-profile:v", "baseline", "-pix_fmt", "yuv420p", "-g", "15", "-bf", "0", "-x264-params", "slices=1",
            "-f", "h264", source.absolutePath,
        )
        assumeTrue("test video could not be made: ${made.second.takeLast(300)}", made.first == 0 && source.length() > 1000)

        // Group the stream into pictures, the way the phone's encoder hands them over.
        val units = H264.split(source.readBytes())
        val sps = units.first { H264.type(it) == H264.NAL_SPS }
        val pps = units.first { H264.type(it) == H264.NAL_PPS }
        val start = byteArrayOf(0, 0, 0, 1)
        val pictures = units.filter { H264.type(it) == H264.NAL_SLICE || H264.type(it) == H264.NAL_KEY_SLICE }
        assertTrue(pictures.size >= 30)

        val server = RtspServer(port = 0, user = "vigil", password = "secret12")
        server.setParameterSets(sps, pps)
        server.start()
        var feeding = true
        val feeder = thread {
            var frame = 0L
            while (feeding) {
                val unit = pictures[(frame % pictures.size).toInt()]
                // A large picture is sent too, to exercise fragmenting.
                server.onFrame(start + unit, frame * 1_000_000 / 15, H264.type(unit) == H264.NAL_KEY_SLICE)
                frame++
                Thread.sleep(1000 / 15)
            }
        }
        try {
            val url = "rtsp://vigil:secret12@127.0.0.1:${server.boundPort}/live"
            val probe = run(
                "ffprobe", "-v", "error", "-rtsp_transport", "tcp", "-select_streams", "v:0",
                "-show_entries", "stream=codec_name,width,height", "-of", "csv=p=0", url,
            )
            assertEquals("ffprobe said: ${probe.second}", 0, probe.first)
            assertTrue("ffprobe said: ${probe.second}", probe.second.contains("h264,640,360"))

            val watch = run("ffmpeg", "-v", "error", "-rtsp_transport", "tcp", "-i", url, "-frames:v", "30", "-f", "null", "-")
            assertEquals("ffmpeg said: ${watch.second}", 0, watch.first)
            assertFalse("decode errors: ${watch.second}", watch.second.contains("error", ignoreCase = true))

            val refused = run(
                "ffprobe", "-v", "error", "-rtsp_transport", "tcp", "-show_entries", "stream=codec_name", "-of", "csv=p=0",
                "rtsp://vigil:wrongpass@127.0.0.1:${server.boundPort}/live",
            )
            assertTrue("a wrong password was let in", refused.first != 0 && !refused.second.contains("h264"))
            assertNotNull(server)
        } finally {
            feeding = false
            feeder.join(2000)
            server.stop()
        }
    }
}

class UpdatesTest {
    @Test fun `later versions are recognised`() {
        assertTrue(uk.jj.vigil.core.Updates.isNewer("v1.1", "1.0"))
        assertTrue(uk.jj.vigil.core.Updates.isNewer("1.0.1", "1.0"))
        assertTrue(uk.jj.vigil.core.Updates.isNewer("v2.0", "1.9.9"))
        assertTrue(uk.jj.vigil.core.Updates.isNewer("1.10", "1.9"))
    }

    @Test fun `the same or an older version is not an update`() {
        assertFalse(uk.jj.vigil.core.Updates.isNewer("v1.0", "1.0"))
        assertFalse(uk.jj.vigil.core.Updates.isNewer("1.0.0", "1.0"))
        assertFalse(uk.jj.vigil.core.Updates.isNewer("0.9", "1.0"))
        assertFalse(uk.jj.vigil.core.Updates.isNewer("latest", "1.0"))
        assertFalse(uk.jj.vigil.core.Updates.isNewer("", "1.0"))
    }

    @Test fun `the release reply is read`() {
        assertEquals("v1.2.0", uk.jj.vigil.core.Updates.parseLatest("""{"tag_name":"v1.2.0","name":"Vigil 1.2","assets":[]}"""))
        assertNull(uk.jj.vigil.core.Updates.parseLatest("""{"message":"Not Found"}"""))
        assertNull(uk.jj.vigil.core.Updates.parseLatest("<html>"))
    }
}

class QuickArmTest {
    private fun camera(name: String, armed: Boolean, paused: Boolean = false) =
        uk.jj.vigil.core.CameraBeacon(id = name, name = name, armed = armed, paused = paused)

    @Test fun `one press makes every camera the same`() {
        val mixed = uk.jj.vigil.widget.QuickArm.forViewer(listOf(camera("Door", true), camera("Garage", false)), fullControl = true)
        assertEquals("1 of 2 armed", mixed.headline)
        assertEquals("Arm all", mixed.action)
        assertTrue(mixed.target)

        val armed = uk.jj.vigil.widget.QuickArm.forViewer(listOf(camera("Door", true), camera("Garage", true)), fullControl = true)
        assertEquals("Armed", armed.headline)
        assertEquals("Disarm all", armed.action)
        assertFalse(armed.target)

        val one = uk.jj.vigil.widget.QuickArm.forViewer(listOf(camera("Door", false)), fullControl = true)
        assertEquals("Disarmed", one.headline)
        assertEquals("Door", one.detail)
        assertEquals("Arm", one.action)
    }

    @Test fun `a view-only phone sees the state but gets no button`() {
        val state = uk.jj.vigil.widget.QuickArm.forViewer(listOf(camera("Door", true)), fullControl = false)
        assertEquals("Armed", state.headline)
        assertNull(state.action)
    }

    @Test fun `no cameras, nothing to press`() {
        val state = uk.jj.vigil.widget.QuickArm.forViewer(emptyList(), fullControl = true)
        assertNull(state.action)
        assertNull(state.armed)
    }

    @Test fun `a camera phone with a PIN cannot be disarmed from outside the app`() {
        val locked = uk.jj.vigil.widget.QuickArm.forCamera("Hall", running = true, armed = true, paused = false, pinSet = true)
        assertNull(locked.action)
        val open = uk.jj.vigil.widget.QuickArm.forCamera("Hall", running = true, armed = true, paused = false, pinSet = false)
        assertEquals("Disarm", open.action)
        // Arming is always allowed.
        val disarmed = uk.jj.vigil.widget.QuickArm.forCamera("Hall", running = true, armed = false, paused = false, pinSet = true)
        assertEquals("Arm", disarmed.action)
        assertTrue(disarmed.target)
        assertNull(uk.jj.vigil.widget.QuickArm.forCamera("Hall", running = false, armed = true, paused = false, pinSet = false).action)
    }
}
