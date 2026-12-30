package org.pumpkinpocket.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hub-side record of node panel PINs that the hub has set.
 * Encrypted with an Android Keystore (AES/GCM) key; the node itself only keeps
 * the salted PBKDF2 hash. If the keystore is unavailable nothing is stored in
 * plaintext (the record is simply not persisted).
 */
object NodeCredentialStore {
    private const val PREFS = "freedom_node_creds"
    private const val KEY_ALIAS = "freedom_node_creds_key_v1"
    private const val CIPHER_BLOB = "cred_blob"

    data class Cred(val pin: String, val setAtMs: Long)

    @Synchronized
    fun savePin(context: Context, nodeId: String, pin: String, setAtMs: Long = System.currentTimeMillis()): Boolean {
        val cleanId = nodeId.trim().take(40)
        if (cleanId.isEmpty() || pin.isEmpty()) return false
        val current = loadAll(context).toMutableMap()
        current[cleanId] = Cred(pin, setAtMs)
        return writeAll(context, current)
    }

    @Synchronized
    fun getPin(context: Context, nodeId: String): Cred? = loadAll(context)[nodeId.trim()]

    @Synchronized
    fun remove(context: Context, nodeId: String) {
        val current = loadAll(context).toMutableMap()
        if (current.remove(nodeId.trim()) != null) writeAll(context, current)
    }

    @Synchronized
    fun metadata(context: Context): Map<String, Long> = loadAll(context).mapValues { it.value.setAtMs }

    @Synchronized
    private fun loadAll(context: Context): Map<String, Cred> {
        return try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val blob = prefs.getString(CIPHER_BLOB, "").orEmpty()
            if (blob.isEmpty()) return emptyMap()
            val plain = decrypt(blob) ?: return emptyMap()
            val obj = JSONObject(plain)
            val out = linkedMapOf<String, Cred>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = obj.optJSONObject(k) ?: continue
                val pin = o.optString("pin", "")
                if (pin.isNotEmpty()) out[k] = Cred(pin, o.optLong("set_at_ms", 0L))
            }
            out
        } catch (e: Exception) {
            Log.w("FreedomNodeCred", "load failed: ${e.javaClass.simpleName}: ${e.message}")
            emptyMap()
        }
    }

    @Synchronized
    private fun writeAll(context: Context, map: Map<String, Cred>): Boolean {
        return try {
            val obj = JSONObject()
            map.forEach { (id, cred) ->
                obj.put(id, JSONObject().put("pin", cred.pin).put("set_at_ms", cred.setAtMs))
            }
            val encrypted = encrypt(obj.toString())
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(CIPHER_BLOB, encrypted)
                .apply()
            true
        } catch (e: Exception) {
            Log.w("FreedomNodeCred", "save failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ct.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ct, 0, combined, 1 + iv.size, ct.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String? {
        val combined = Base64.decode(blob, Base64.NO_WRAP)
        if (combined.isEmpty()) return null
        val ivLen = combined[0].toInt() and 0xFF
        if (ivLen <= 0 || 1 + ivLen > combined.size) return null
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ct = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }
}
