// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The camera phone's PIN. Only a salted, deliberately slow hash is ever stored, so the PIN itself
 * cannot be read back out of the phone.
 */
object Pin {
    private const val ITERATIONS = 60_000
    private const val KEY_BITS = 256

    fun isValidChoice(pin: String): Boolean = pin.length in 4..8 && pin.all { it.isDigit() }

    /** @return text safe to store: salt and hash. */
    fun hash(pin: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val encoder = Base64.getEncoder()
        return encoder.encodeToString(salt) + ":" + encoder.encodeToString(derive(pin, salt))
    }

    fun matches(pin: String, stored: String?): Boolean {
        if (stored.isNullOrEmpty()) return false
        val parts = stored.split(':')
        if (parts.size != 2) return false
        return try {
            val decoder = Base64.getDecoder()
            MessageDigest.isEqual(derive(pin, decoder.decode(parts[0])), decoder.decode(parts[1]))
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
