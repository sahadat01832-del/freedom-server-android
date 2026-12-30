package org.pumpkinpocket.core

import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Small security helpers shared by the panel auth, tunnel and credential code. */
object SecurityUtils {
    private val rng = SecureRandom()
    private const val PASSWORD_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun hmacSha256Hex(key: ByteArray, data: String): String =
        bytesToHex(hmacSha256(key, data.toByteArray(Charsets.UTF_8)))

    fun sha256Hex(text: String): String =
        bytesToHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return try {
            ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (_: Exception) {
            null
        }
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return MessageDigest.isEqual(a, b)
    }

    /** URL-safe random token (base64url without padding). */
    fun randomToken(bytes: Int = 24): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf)
    }

    /** Strong random password using URL-safe characters. */
    fun randomPassword(length: Int = 24): String {
        val n = length.coerceAtLeast(16)
        val sb = StringBuilder(n)
        repeat(n) { sb.append(PASSWORD_ALPHABET[rng.nextInt(PASSWORD_ALPHABET.length)]) }
        return sb.toString()
    }

    /** Numeric PIN of the given length (kept URL/base64 safe for panel entry). */
    fun randomNumericPin(length: Int = 6): String {
        val n = length.coerceAtLeast(4)
        val sb = StringBuilder(n)
        repeat(n) { sb.append(rng.nextInt(10)) }
        return sb.toString()
    }

    /**
     * Validates an HTTP(S) base URL coming from baked config or GitHub Pages.
     * Rejects credentials in the URL, non-http schemes and blank hosts.
     */
    fun safeBaseUrl(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.length > 300) return null
        if (text.any { it.isWhitespace() || it.code < 0x20 }) return null
        return try {
            val uri = URI(text)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return null
            if (uri.userInfo != null) return null
            val host = uri.host
            if (host.isNullOrBlank()) return null
            val port = uri.port
            if (port != -1 && (port < 1 || port > 65535)) return null
            val path = uri.rawPath.orEmpty().trimEnd('/')
            val sb = StringBuilder()
            sb.append(scheme).append("://").append(host.lowercase())
            if (port != -1) sb.append(':').append(port)
            sb.append(path)
            sb.toString()
        } catch (_: Exception) {
            null
        }
    }

    fun isLoopbackHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase().orEmpty()
        return h == "127.0.0.1" || h == "::1" || h == "localhost"
    }
}
