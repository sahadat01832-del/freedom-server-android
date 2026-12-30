package org.pumpkinpocket.core

import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Challenge-response proof for the web panel login.
 *
 * The stored PIN/password is never sent over the wire. The browser derives the
 * same PBKDF2 key the server stores (`PBKDF2-HMAC-SHA256(pin, salt, 12000, 256)`)
 * and answers a one-time server nonce with `HMAC-SHA256(key, nonce)`.
 * The server verifies with the stored hash bytes (constant time).
 */
object AuthProof {
    const val ITERATIONS = 12_000
    const val KEY_BITS = 256

    fun deriveKey(pin: String, saltHex: String): ByteArray? {
        val salt = SecurityUtils.hexToBytes(saltHex) ?: return null
        if (pin.isEmpty()) return null
        return try {
            val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS)
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } catch (_: Exception) {
            null
        }
    }

    fun computeProof(pin: String, saltHex: String, nonce: String): String? {
        val key = deriveKey(pin, saltHex) ?: return null
        return SecurityUtils.hmacSha256Hex(key, nonce)
    }

    /** Verifies a client proof against the stored PBKDF2 hash bytes. */
    fun verifyProof(storedHashHex: String, nonce: String, proofHex: String): Boolean {
        if (storedHashHex.isBlank() || nonce.isEmpty() || proofHex.isBlank()) return false
        val key = SecurityUtils.hexToBytes(storedHashHex) ?: return false
        val expected = SecurityUtils.hmacSha256Hex(key, nonce)
        return SecurityUtils.constantTimeEquals(expected, proofHex.trim().lowercase())
    }
}

/** Generates stable node ids like `node-sm-a605f-1a2b3c`. */
object NodeIdentity {
    fun generate(androidId: String, manufacturer: String, model: String): String {
        val modelPart = model.trim().lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(18)
            .ifBlank { manufacturer.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(12).ifBlank { "phone" } }
        val source = androidId.trim().ifBlank { "$manufacturer-$model" }
        val short = SecurityUtils.sha256Hex(source).take(6)
        return ("node-" + modelPart + "-" + short).replace(Regex("-+"), "-").take(40)
    }
}
