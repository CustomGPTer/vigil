// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** The passphrase did not open the file, or the file is damaged. */
class WrongPassphraseException : IOException("The passphrase does not open this recording")

/**
 * Optional encryption of recordings before they leave the camera phone.
 *
 * The key comes from a passphrase the user types on each of their own phones; it is never stored in
 * Drive. Files are sealed in 1 MB pieces with AES-256-GCM, so a large clip never has to fit in
 * memory and any tampering or truncation is detected.
 *
 * File layout (version 1):
 *   8 bytes  "VIGILENC"
 *   1 byte   version (1)
 *   16 bytes salt
 *   8 bytes  nonce prefix
 *   4 bytes  piece size (big-endian)
 *   pieces   each sealed with nonce = prefix + piece number (4 bytes, big-endian), and one extra
 *            authenticated byte: 1 for the last piece, 0 otherwise
 *
 * Pure JVM code, unit tested, and mirrored in the web viewer.
 */
object ClipCrypto {
    private val MAGIC = "VIGILENC".toByteArray(Charsets.US_ASCII)
    private const val VERSION = 1
    const val SALT_BYTES = 16
    private const val PREFIX_BYTES = 8
    private const val TAG_BYTES = 16
    const val PIECE_BYTES = 1024 * 1024
    const val ITERATIONS = 150_000
    private const val CHECK_TEXT = "vigil-key-check"

    fun newSalt(): ByteArray = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }

    /** Turns a passphrase into the key. Deliberately slow (about a quarter of a second on a phone). */
    fun deriveKey(passphrase: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * A short fingerprint of the key that is safe to keep in Drive: another phone uses it to tell at
     * once whether the passphrase typed there is the right one, without revealing the key.
     */
    fun keyCheck(key: SecretKey): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.encoded, "HmacSHA256"))
        return mac.doFinal(CHECK_TEXT.toByteArray(Charsets.US_ASCII)).take(8).joinToString("") { "%02x".format(it) }
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun unhex(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        return runCatching { ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()
    }

    /** True if [head] (the first bytes of a file) is the start of an encrypted recording. */
    fun isEncrypted(head: ByteArray): Boolean = head.size >= MAGIC.size && MAGIC.indices.all { head[it] == MAGIC[it] }

    /** How many bytes of a file are needed to read its salt. */
    const val HEAD_BYTES = 8 + 1 + SALT_BYTES

    /** The salt from the start of an encrypted file, or null if [head] is not the start of one. */
    fun readSalt(head: ByteArray): ByteArray? =
        if (head.size >= HEAD_BYTES && isEncrypted(head) && head[8].toInt() == VERSION) head.copyOfRange(9, 9 + SALT_BYTES) else null

    fun encrypt(input: InputStream, output: OutputStream, key: SecretKey, salt: ByteArray, pieceBytes: Int = PIECE_BYTES) {
        require(salt.size == SALT_BYTES) { "Salt must be $SALT_BYTES bytes" }
        val prefix = ByteArray(PREFIX_BYTES).also { SecureRandom().nextBytes(it) }
        output.write(MAGIC)
        output.write(VERSION)
        output.write(salt)
        output.write(prefix)
        output.write(ByteBuffer.allocate(4).putInt(pieceBytes).array())

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        var piece = readFully(input, pieceBytes)
        var number = 0
        while (true) {
            // Look one piece ahead so the last piece can be marked as the last.
            val next = if (piece.size == pieceBytes) readFully(input, pieceBytes) else ByteArray(0)
            val last = next.isEmpty()
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce(prefix, number)))
            cipher.updateAAD(byteArrayOf(if (last) 1 else 0))
            output.write(cipher.doFinal(piece))
            if (last) break
            piece = next
            number++
        }
        output.flush()
    }

    /**
     * @param keyFor gives the key for the salt found in the file (so one passphrase opens files
     *   whatever salt they were made with)
     */
    fun decrypt(input: InputStream, output: OutputStream, keyFor: (ByteArray) -> SecretKey) {
        val data = DataInputStream(input)
        val magic = ByteArray(MAGIC.size)
        try {
            data.readFully(magic)
            if (!magic.contentEquals(MAGIC) || data.readUnsignedByte() != VERSION) throw IOException("Not an encrypted Vigil recording")
            val salt = ByteArray(SALT_BYTES).also { data.readFully(it) }
            val prefix = ByteArray(PREFIX_BYTES).also { data.readFully(it) }
            val pieceBytes = data.readInt()
            if (pieceBytes !in 1..(16 * 1024 * 1024)) throw IOException("Damaged recording")
            val key = keyFor(salt)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val sealedSize = pieceBytes + TAG_BYTES

            var piece = readFully(data, sealedSize)
            var number = 0
            while (true) {
                val next = if (piece.size == sealedSize) readFully(data, sealedSize) else ByteArray(0)
                val last = next.isEmpty()
                if (piece.size < TAG_BYTES) throw IOException("Damaged recording")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce(prefix, number)))
                cipher.updateAAD(byteArrayOf(if (last) 1 else 0))
                val plain = try {
                    cipher.doFinal(piece)
                } catch (e: javax.crypto.AEADBadTagException) {
                    throw WrongPassphraseException()
                }
                output.write(plain)
                if (last) break
                piece = next
                number++
            }
            output.flush()
        } catch (e: EOFException) {
            throw IOException("Damaged recording")
        }
    }

    private fun nonce(prefix: ByteArray, number: Int): ByteArray =
        ByteBuffer.allocate(PREFIX_BYTES + 4).put(prefix).putInt(number).array()

    /** Reads up to [count] bytes, fewer only at the end of the stream. */
    private fun readFully(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val read = input.read(buffer, filled, count - filled)
            if (read < 0) break
            filled += read
        }
        return if (filled == count) buffer else buffer.copyOf(filled)
    }
}
