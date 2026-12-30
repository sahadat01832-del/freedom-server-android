package org.pumpkinpocket.core

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Salted PBKDF2-HMAC-SHA256 hasher so the Remote Web Panel password/PIN
 * is never stored in plaintext inside SharedPreferences (`pumpkin_pocket.xml`).
 */
object PasswordHasher {
    private const val ITERATIONS = 12_000
    private const val KEY_BITS = 256

    data class SaltedHash(val saltHex: String, val hashHex: String)

    fun hash(secret: String): SaltedHash {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = pbkdf2(secret, salt)
        return SaltedHash(salt.toHex(), hash.toHex())
    }

    fun verify(candidate: String, saltHex: String, expectedHashHex: String): Boolean {
        if (candidate.isEmpty() || saltHex.isBlank() || expectedHashHex.isBlank()) return false
        val salt = hexToBytes(saltHex) ?: return false
        val expected = hexToBytes(expectedHashHex) ?: return false
        val actual = try {
            pbkdf2(candidate, salt)
        } catch (_: Exception) {
            return false
        }
        if (actual.size != expected.size) return false
        var diff = 0
        for (i in actual.indices) diff = diff or (actual[i].toInt() xor expected[i].toInt())
        return diff == 0
    }

    private fun pbkdf2(secret: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(secret.toCharArray(), salt, ITERATIONS, KEY_BITS)
        val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return skf.generateSecret(spec).encoded
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (_: Exception) {
            null
        }
    }

    fun isLanSubnetIp(addr: java.net.InetAddress?): Boolean {
        if (addr == null) return false
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        return isLanSubnetIp(addr.hostAddress)
    }

    fun isLanSubnetIp(rawIp: String?): Boolean {
        if (rawIp.isNullOrBlank()) return false
        val ip = rawIp.substringBefore('%').removePrefix("::ffff:").trim()
        if (ip == "127.0.0.1" || ip == "::1" || ip == "0:0:0:0:0:0:0:1" || ip == "localhost") return true
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return when {
            a == 127 -> true
            a == 10 -> true
            a == 192 && b == 168 -> true
            a == 172 && b in 16..31 -> true
            a == 169 && b == 254 -> true
            else -> false
        }
    }

    @Suppress("unused")
    fun randomTokenBase64(bytes: Int = 18): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also { SecureRandom().nextBytes(it) })
}
