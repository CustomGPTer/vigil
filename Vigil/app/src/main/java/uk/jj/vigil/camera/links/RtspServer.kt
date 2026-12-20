// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.links

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Helpers for H.264 video as it leaves the encoder. Pure, unit tested. */
object H264 {
    const val NAL_SLICE = 1
    const val NAL_KEY_SLICE = 5
    const val NAL_SPS = 7
    const val NAL_PPS = 8

    fun type(nal: ByteArray): Int = if (nal.isEmpty()) 0 else nal[0].toInt() and 0x1F

    /** Splits "start code" framed video (00 00 01 or 00 00 00 01 between units) into its units. */
    fun split(annexB: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        val ends = ArrayList<Int>()
        var i = 0
        while (i + 2 < annexB.size) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1) {
                // The unit before this start code ends here (minus a possible extra leading zero).
                if (starts.size > ends.size) ends += if (i > 0 && annexB[i - 1].toInt() == 0) i - 1 else i
                starts += i + 3
                i += 3
            } else {
                i++
            }
        }
        if (starts.size > ends.size) ends += annexB.size
        if (starts.isEmpty()) return if (annexB.isEmpty()) emptyList() else listOf(annexB)
        return starts.indices.mapNotNull { n -> if (ends[n] > starts[n]) annexB.copyOfRange(starts[n], ends[n]) else null }
    }
}

/**
 * Wraps H.264 units in RTP packets (RFC 6184, packetization mode 1): small units go whole, large
 * ones are cut into "FU-A" fragments. Pure, unit tested.
 */
class RtpPacketizer(private val ssrc: Int, private val payloadType: Int = 96, private val maxPayload: Int = 1400) {
    var sequence: Int = SecureRandom().nextInt(0x10000)
        private set

    /**
     * @param timestamp 90 kHz clock
     * @param endOfFrame true for the last unit of a picture (sets the marker on its final packet)
     */
    fun packets(nal: ByteArray, timestamp: Int, endOfFrame: Boolean): List<ByteArray> {
        if (nal.isEmpty()) return emptyList()
        if (nal.size <= maxPayload) return listOf(packet(timestamp, endOfFrame, nal, 0, nal.size, null))

        val out = ArrayList<ByteArray>()
        val indicator = ((nal[0].toInt() and 0xE0) or 28).toByte()
        val type = nal[0].toInt() and 0x1F
        var offset = 1
        val chunk = maxPayload - 2
        while (offset < nal.size) {
            val length = minOf(chunk, nal.size - offset)
            val first = offset == 1
            val last = offset + length == nal.size
            val header = ((if (first) 0x80 else 0) or (if (last) 0x40 else 0) or type).toByte()
            out += packet(timestamp, endOfFrame && last, nal, offset, length, byteArrayOf(indicator, header))
            offset += length
        }
        return out
    }

    private fun packet(timestamp: Int, marker: Boolean, data: ByteArray, offset: Int, length: Int, prefix: ByteArray?): ByteArray {
        val prefixSize = prefix?.size ?: 0
        val out = ByteArray(12 + prefixSize + length)
        out[0] = 0x80.toByte()
        out[1] = ((if (marker) 0x80 else 0) or payloadType).toByte()
        out[2] = (sequence shr 8).toByte()
        out[3] = sequence.toByte()
        sequence = (sequence + 1) and 0xFFFF
        out[4] = (timestamp ushr 24).toByte()
        out[5] = (timestamp ushr 16).toByte()
        out[6] = (timestamp ushr 8).toByte()
        out[7] = timestamp.toByte()
        out[8] = (ssrc ushr 24).toByte()
        out[9] = (ssrc ushr 16).toByte()
        out[10] = (ssrc ushr 8).toByte()
        out[11] = ssrc.toByte()
        if (prefix != null) System.arraycopy(prefix, 0, out, 12, prefixSize)
        System.arraycopy(data, offset, out, 12 + prefixSize, length)
        return out
    }
}

/** The password check RTSP players use ("Digest"). Pure, unit tested. */
object RtspAuth {
    fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun expected(user: String, realm: String, password: String, method: String, uri: String, nonce: String): String =
        md5(md5("$user:$realm:$password") + ":" + nonce + ":" + md5("$method:$uri"))

    /** Pulls `name="value"` pairs out of an Authorization header. */
    fun fields(header: String): Map<String, String> =
        Regex("""(\w+)\s*=\s*(?:"([^"]*)"|([^,\s]+))""").findAll(header.substringAfter("Digest", ""))
            .associate { it.groupValues[1].lowercase() to (it.groupValues[2].ifEmpty { it.groupValues[3] }) }

    fun accepts(header: String?, user: String, realm: String, password: String, method: String, nonce: String): Boolean {
        if (header == null || !header.trimStart().startsWith("Digest", ignoreCase = true)) return false
        val f = fields(header)
        if (f["username"] != user || f["nonce"] != nonce) return false
        val uri = f["uri"] ?: return false
        val given = f["response"] ?: return false
        return MessageDigest.isEqual(given.lowercase().toByteArray(), expected(user, realm, password, method, uri, nonce).toByteArray())
    }
}

/**
 * A small RTSP server so other equipment on the same network (a video recorder, VLC, a home hub) can
 * watch the camera. Video only, password protected, and only answered on the local network.
 *
 * Players must use RTSP over TCP ("interleaved"), which is the dependable choice on home Wi-Fi.
 * No Android classes are used here, so the whole server is tested on an ordinary computer.
 */
class RtspServer(
    private val port: Int,
    private val user: String,
    private val password: String,
    private val log: (String) -> Unit = {},
) {
    private val realm = "Vigil"
    private var server: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()
    @Volatile private var running = false
    @Volatile private var sps: ByteArray? = null
    @Volatile private var pps: ByteArray? = null
    private val random = SecureRandom()
    private val timestampOffset = random.nextInt()

    /** The port actually in use (useful when started on port 0). */
    val boundPort: Int get() = server?.localPort ?: -1
    val clientCount: Int get() = clients.count { it.playing }

    fun start() {
        if (running) return
        val socket = ServerSocket(port)
        server = socket
        running = true
        Thread({ acceptLoop(socket) }, "vigil-rtsp").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        clients.forEach { it.close() }
        clients.clear()
    }

    /** The encoder's two set-up units, without start codes. Needed before anyone can connect. */
    fun setParameterSets(spsUnit: ByteArray, ppsUnit: ByteArray) {
        sps = spsUnit
        pps = ppsUnit
    }

    /** One encoded picture from the camera, in start-code framing. Never blocks. */
    fun onFrame(annexB: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        if (clients.isEmpty()) return
        var units = H264.split(annexB)
        if (units.isEmpty()) return
        val isKey = keyFrame || units.any { H264.type(it) == H264.NAL_KEY_SLICE }
        if (isKey && units.none { H264.type(it) == H264.NAL_SPS }) {
            val s = sps
            val p = pps
            if (s != null && p != null) units = listOf(s, p) + units
        }
        val timestamp = (ptsUs * 9 / 100).toInt() + timestampOffset
        for (client in clients) client.offer(units, timestamp, isKey)
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val connection = try {
                socket.accept()
            } catch (e: IOException) {
                break
            }
            if (!isLocal(connection.inetAddress) || clients.size >= MAX_CLIENTS) {
                runCatching { connection.close() }
                continue
            }
            val client = Client(connection)
            clients += client
            Thread({ client.serve() }, "vigil-rtsp-client").apply { isDaemon = true; start() }
        }
    }

    /** Only the home network, never the wider internet. */
    private fun isLocal(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
        // IPv6 "unique local" addresses (fc00::/7), the IPv6 equivalent of a home network range.
        return address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC
    }

    private inner class Client(private val socket: Socket) {
        private val nonce = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        private val session = (random.nextLong() and Long.MAX_VALUE).toString(16)
        private val packetizer = RtpPacketizer(ssrc = random.nextInt())
        private val queue = LinkedBlockingQueue<ByteArray>(QUEUE_PACKETS)
        private val output: OutputStream = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        private val lock = Any()
        private var channel = 0
        private var setUp = false
        @Volatile var playing = false
        @Volatile private var synced = false
        @Volatile private var closed = false

        fun offer(units: List<ByteArray>, timestamp: Int, isKey: Boolean) {
            if (!playing || closed) return
            if (!synced) {
                if (!isKey) return
                synced = true
            }
            for ((index, unit) in units.withIndex()) {
                for (packet in packetizer.packets(unit, timestamp, endOfFrame = index == units.lastIndex)) {
                    if (!queue.offer(packet)) {
                        // The player is not keeping up. Drop what is waiting and pick up at the next full picture.
                        queue.clear()
                        synced = false
                        return
                    }
                }
            }
        }

        fun serve() {
            val writer = Thread({ writeLoop() }, "vigil-rtsp-writer").apply { isDaemon = true; start() }
            try {
                socket.soTimeout = IDLE_TIMEOUT_MS
                socket.tcpNoDelay = true
                val input = DataInputStream(socket.getInputStream().buffered())
                while (running && !closed) {
                    val first = input.read()
                    if (first < 0) break
                    if (first == '$'.code) {
                        // The player's own reports, sent back along the same connection. Read and ignore.
                        input.readUnsignedByte()
                        input.skipBytes(input.readUnsignedShort())
                        continue
                    }
                    val lines = ArrayList<String>()
                    var line = first.toChar() + readLine(input)
                    while (line.isNotEmpty()) {
                        lines += line
                        if (lines.size > 60) throw IOException("Request too long")
                        line = readLine(input)
                    }
                    if (lines.isEmpty()) continue
                    val headers = lines.drop(1).mapNotNull { h ->
                        val colon = h.indexOf(':')
                        if (colon > 0) h.substring(0, colon).trim().lowercase() to h.substring(colon + 1).trim() else null
                    }.toMap()
                    headers["content-length"]?.toIntOrNull()?.let { if (it in 1..65536) input.skipBytes(it) }
                    if (!handle(lines[0], headers)) break
                }
            } catch (e: SocketTimeoutException) {
                // The player went quiet.
            } catch (e: IOException) {
                // The player left.
            } finally {
                close()
                writer.interrupt()
                clients.remove(this)
            }
        }

        private fun readLine(input: DataInputStream): String {
            val text = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) throw IOException("Closed")
                if (c == '\n'.code) break
                if (c != '\r'.code) text.append(c.toChar())
                if (text.length > 4096) throw IOException("Line too long")
            }
            return text.toString()
        }

        /** @return false to end the connection */
        private fun handle(requestLine: String, headers: Map<String, String>): Boolean {
            val parts = requestLine.trim().split(' ')
            if (parts.size < 3 || !parts[2].startsWith("RTSP/")) return false
            val method = parts[0].uppercase()
            val uri = parts[1]
            val cseq = headers["cseq"] ?: "0"

            if (method == "OPTIONS") {
                reply(cseq, "200 OK", listOf("Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER"))
                return true
            }
            if (!RtspAuth.accepts(headers["authorization"], user, realm, password, method, nonce)) {
                reply(cseq, "401 Unauthorized", listOf("WWW-Authenticate: Digest realm=\"$realm\", nonce=\"$nonce\""))
                return true
            }
            when (method) {
                "DESCRIBE" -> {
                    val s = sps
                    val p = pps
                    if (s == null || p == null || s.size < 4) {
                        reply(cseq, "503 Service Unavailable", emptyList())
                        return true
                    }
                    val base = uri.trimEnd('/') + "/"
                    val encoder = Base64.getEncoder()
                    val profile = "%02x%02x%02x".format(s[1], s[2], s[3])
                    val sdp = listOf(
                        "v=0",
                        "o=- $session 1 IN IP4 ${socket.localAddress.hostAddress}",
                        "s=Vigil",
                        "c=IN IP4 0.0.0.0",
                        "t=0 0",
                        "a=control:*",
                        "m=video 0 RTP/AVP 96",
                        "a=rtpmap:96 H264/90000",
                        "a=fmtp:96 packetization-mode=1;profile-level-id=$profile;sprop-parameter-sets=${encoder.encodeToString(s)},${encoder.encodeToString(p)}",
                        "a=control:trackID=0",
                    ).joinToString("\r\n", postfix = "\r\n")
                    reply(cseq, "200 OK", listOf("Content-Base: $base", "Content-Type: application/sdp"), sdp)
                }
                "SETUP" -> {
                    val transport = headers["transport"].orEmpty()
                    if (!transport.contains("RTP/AVP/TCP", ignoreCase = true)) {
                        // Only the dependable TCP form is offered; players fall back to it when told this.
                        reply(cseq, "461 Unsupported Transport", emptyList())
                        return true
                    }
                    channel = Regex("""interleaved=(\d+)""").find(transport)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 254) ?: 0
                    setUp = true
                    reply(
                        cseq, "200 OK",
                        listOf("Transport: RTP/AVP/TCP;unicast;interleaved=$channel-${channel + 1}", "Session: $session;timeout=60"),
                    )
                }
                "PLAY" -> {
                    if (!setUp) {
                        reply(cseq, "455 Method Not Valid in This State", emptyList())
                        return true
                    }
                    reply(cseq, "200 OK", listOf("Session: $session", "Range: npt=0.000-"))
                    synced = false
                    playing = true
                    log("A player started watching the local stream")
                }
                "GET_PARAMETER", "SET_PARAMETER" -> reply(cseq, "200 OK", listOf("Session: $session"))
                "PAUSE" -> {
                    playing = false
                    queue.clear()
                    reply(cseq, "200 OK", listOf("Session: $session"))
                }
                "TEARDOWN" -> {
                    reply(cseq, "200 OK", listOf("Session: $session"))
                    return false
                }
                else -> reply(cseq, "501 Not Implemented", emptyList())
            }
            return true
        }

        private fun reply(cseq: String, status: String, headers: List<String>, body: String? = null) {
            val text = StringBuilder("RTSP/1.0 $status\r\nCSeq: $cseq\r\nServer: Vigil\r\n")
            headers.forEach { text.append(it).append("\r\n") }
            val bytes = body?.toByteArray(Charsets.UTF_8)
            if (bytes != null) text.append("Content-Length: ${bytes.size}\r\n")
            text.append("\r\n")
            synchronized(lock) {
                output.write(text.toString().toByteArray(Charsets.UTF_8))
                if (bytes != null) output.write(bytes)
                output.flush()
            }
        }

        private fun writeLoop() {
            val header = ByteArray(4)
            try {
                while (running && !closed) {
                    val packet = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                    synchronized(lock) {
                        var next: ByteArray? = packet
                        while (next != null) {
                            header[0] = '$'.code.toByte()
                            header[1] = channel.toByte()
                            header[2] = (next.size shr 8).toByte()
                            header[3] = next.size.toByte()
                            output.write(header)
                            output.write(next)
                            next = queue.poll()
                        }
                        output.flush()
                    }
                }
            } catch (e: IOException) {
                close()
            } catch (e: InterruptedException) {
                // Shutting down.
            }
        }

        fun close() {
            if (closed) return
            closed = true
            playing = false
            runCatching { socket.close() }
        }
    }

    private companion object {
        const val MAX_CLIENTS = 4
        const val QUEUE_PACKETS = 1200
        const val IDLE_TIMEOUT_MS = 75_000
    }
}
