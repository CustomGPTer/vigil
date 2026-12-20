// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The same-Wi-Fi shortcut. When the viewer and the camera are on one network, the viewer can hand its
 * link request straight to the camera instead of leaving it in Drive, so live view starts in about a
 * second and works with no internet at all.
 *
 * Every request and reply is signed with a key only the user's own phones hold (it travels between
 * them through the user's Drive), so another device on the same Wi-Fi cannot open a link.
 *
 * No Android types here: the signing and framing rules are unit tested.
 */
object LanCodec {
    const val SERVICE_TYPE = "_vigil._tcp."
    const val MAX_FRAME_BYTES = 256 * 1024

    @Serializable
    data class Request(val cameraId: String, val session: String, val nonce: String, val sdp: String, val mac: String)

    @Serializable
    data class Reply(val session: String = "", val sdp: String = "", val mac: String = "", val error: String? = null)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** A fresh 256-bit key, as text. Made once on the camera phone. */
    fun newKey(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.let { Base64.getEncoder().encodeToString(it) }

    fun newNonce(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.let { Base64.getEncoder().encodeToString(it) }

    fun request(key: String, cameraId: String, session: String, sdp: String, nonce: String = newNonce()): Request =
        Request(cameraId, session, nonce, sdp, sign(key, "offer", cameraId, session, nonce, sdp))

    /** True when the request was signed with [key] and is addressed to [cameraId]. */
    fun accepts(key: String, cameraId: String, request: Request): Boolean =
        request.cameraId == cameraId &&
            same(request.mac, sign(key, "offer", request.cameraId, request.session, request.nonce, request.sdp))

    /** The reply is bound to the request's nonce, so an old reply cannot be replayed to a new request. */
    fun reply(key: String, request: Request, sdp: String): Reply =
        Reply(request.session, sdp, sign(key, "answer", request.cameraId, request.session, request.nonce, sdp))

    fun accepts(key: String, request: Request, reply: Reply): Boolean =
        reply.error == null && reply.session == request.session &&
            same(reply.mac, sign(key, "answer", request.cameraId, request.session, request.nonce, reply.sdp))

    fun encode(request: Request): ByteArray = json.encodeToString(request).toByteArray()
    fun encode(reply: Reply): ByteArray = json.encodeToString(reply).toByteArray()
    fun decodeRequest(bytes: ByteArray): Request? = runCatching { json.decodeFromString<Request>(String(bytes)) }.getOrNull()
    fun decodeReply(bytes: ByteArray): Reply? = runCatching { json.decodeFromString<Reply>(String(bytes)) }.getOrNull()

    /** One message on the wire: a four-byte length, then that many bytes. */
    fun writeFrame(out: DataOutputStream, bytes: ByteArray) {
        if (bytes.size > MAX_FRAME_BYTES) throw IOException("Message too large")
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }

    fun readFrame(input: DataInputStream): ByteArray {
        val length = input.readInt()
        if (length <= 0 || length > MAX_FRAME_BYTES) throw IOException("Bad message length")
        return ByteArray(length).also { input.readFully(it) }
    }

    /**
     * The camera's side of one exchange: read a request, check it, and write the reply.
     * @param answer produces the camera's reply text for an accepted request, or null if it cannot link now
     */
    suspend fun serve(
        input: DataInputStream, output: DataOutputStream, key: String, cameraId: String,
        answer: suspend (session: String, sdp: String) -> String?,
    ) {
        val request = decodeRequest(readFrame(input))
        if (request == null || !accepts(key, cameraId, request)) {
            // Say nothing useful to a caller that cannot prove it is one of the user's phones.
            writeFrame(output, encode(Reply(error = "refused")))
            return
        }
        val sdp = answer(request.session, request.sdp)
        writeFrame(output, encode(if (sdp != null) reply(key, request, sdp) else Reply(error = "busy")))
    }

    /**
     * The viewer's side of one exchange.
     * @return the camera's reply text, or null if the camera refused or the reply did not check out
     */
    fun ask(input: DataInputStream, output: DataOutputStream, key: String, cameraId: String, session: String, sdp: String): String? {
        val request = request(key, cameraId, session, sdp)
        writeFrame(output, encode(request))
        val reply = decodeReply(readFrame(input)) ?: return null
        return if (accepts(key, request, reply)) reply.sdp else null
    }

    private fun sign(key: String, vararg parts: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Base64.getDecoder().decode(key), "HmacSHA256"))
        for (part in parts) {
            // Length-prefix each part so two different sets of parts can never sign the same bytes.
            val bytes = part.toByteArray()
            mac.update(bytes.size.toString().toByteArray())
            mac.update(':'.code.toByte())
            mac.update(bytes)
        }
        return Base64.getEncoder().encodeToString(mac.doFinal())
    }

    /** Compares without stopping at the first difference, so timing reveals nothing. */
    private fun same(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
