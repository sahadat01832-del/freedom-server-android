package org.pumpkinpocket.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Native Kotlin implementation of Freedom SMP Security, Anti-Tamper,
 * 72-Hour Active Lease, Multi-Server Telemetry, and Admin Control Hub.
 *
 * - Runs natively inside PumpkinPocket (zero Node.js / Python dependency on A6+).
 * - Atomic JSON persistence at `<serverDir>/security_db.json`.
 * - Config file at `<serverDir>/security_config.json` (strong per-install credentials, never shipped defaults).
 * - Public launcher endpoints can be served on both LAN `:8088` and public-safe `:7777`.
 * - Admin endpoints (`/api/admin/security/...`) MUST ONLY be served on LAN `:8088`.
 */
class FreedomSecurityHub(
    private val serverDirProvider: () -> File?,
    private val onKickPlayer: (String, String) -> Unit = { _, _ -> }
) {
    private val lock = Any()
    private val webhookExec = Executors.newSingleThreadExecutor()
    private val saveExec = Executors.newSingleThreadScheduledExecutor()
    private val savePending = AtomicBoolean(false)
    private var loadedDir: File? = null
    private var db: JSONObject = defaultDb()
    private var adminPassword: String = ""
    private var handshakeSecret: String = ""
    private var allowLegacyHandshake: Boolean = true
    private val legacyHandshakeSecret: String = AppRole.legacyHandshakeSecret
    @Volatile private var publicApiPort: Int = PUBLIC_API_PORT
    @Volatile
    private var apiProxyHandler: ((String, String, String, String) -> HttpResult?)? = null

    private class ProxyAssembly(
        val totalChunks: Int,
        val totalLen: Int,
        val flags: Int,
        val createdAtMs: Long,
        val chunks: Array<ByteArray?> = arrayOfNulls(totalChunks)
    ) {
        var receivedChunks: Int = 0
        var receivedBytes: Int = 0
        var completed: Boolean = false
    }

    private class CachedProxyResponse(
        val payload: ByteArray,
        val gzipped: Boolean,
        val chunkCount: Int,
        val createdAtMs: Long
    )

    private val proxyLock = Any()
    private val proxyAssemblies = LinkedHashMap<String, ProxyAssembly>(16, 0.75f, true)
    private val proxyRespCache = LinkedHashMap<String, CachedProxyResponse>(16, 0.75f, true)
    private val proxyInflight = LinkedHashMap<String, CompletableFuture<CachedProxyResponse>>()
    private val seenNonces = LinkedHashMap<String, Long>(128, 0.75f, false)

    fun getPublicApiPort(): Int = synchronized(lock) {
        ensureLoadedLocked()
        publicApiPort
    }

    private fun writeFileAtomic(dst: File, content: String) {
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(dst)) {
            tmp.copyTo(dst, overwrite = true)
            tmp.delete()
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        a.isNotEmpty() && b.isNotEmpty() && MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )

    fun setApiProxyHandler(handler: (String, String, String, String) -> HttpResult?) {
        apiProxyHandler = handler
    }

    data class HttpResult(val status: String, val body: String, val contentType: String = "application/json; charset=utf-8")

    private fun defaultOfficialBuilds(): JSONObject = JSONObject()
        .put(
            "14",
            JSONObject()
                .put("version_name", "1.1.6")
                .put("dex_sha256", V116_DEX_SHA256)
                .put("so_sha256", V116_SO_SHA256)
        )
        .put(
            "15",
            JSONObject()
                .put("version_name", "1.1.7")
                .put("dex_sha256", V117_DEX_SHA256)
                .put("so_sha256", V117_SO_SHA256)
        )
        .put(
            "16",
            JSONObject()
                .put("version_name", "1.1.8")
                .put("dex_sha256", V118_DEX_SHA256)
                .put("so_sha256", V118_SO_SHA256)
        )
        .put(
            "18",
            JSONObject()
                .put("version_name", "1.2.0")
                .put("dex_sha256", V120_DEX_SHA256)
                .put("so_sha256", V120_SO_SHA256)
        )
        .put(
            "20",
            JSONObject()
                .put("version_name", "1.2.2")
                .put("apk_sha256", "2ec8766ef729b5cc3e73a5f29b454503dce82062a02233f76c530749d101f448")
                .put("dex_sha256", "b0f666a6cf0819422a212f29c9e4382c411f7f1bbdcb58f9cbdd831caba2b1f4")
                .put("so_sha256", "f49d043b3caffd99e434540de3cdb2099ab45bb15c93e84bc622964dd3ba87af")
        )
        .put(
            "21",
            JSONObject()
                .put("version_name", "1.3.0")
                .put("apk_sha256", "ad51f33da1acc99d98b938abd1caf1968ba6e0bf9b89e51ebcc0c4ad8365ac7f")
                .put("dex_sha256", "1fbed046efc037664acaa3ad603359553fbd9e0e72ff58faaa52b9912f05448b")
                .put("so_sha256", "72e5e2afc7ac7c18c5618b1d850d1a2296dfa3080a831b565e78419387766db4")
        )
        .put(
            "22",
            JSONObject()
                .put("version_name", "1.4.0")
                .put("apk_sha256", "e6f23ea6f5c9d82bce00cd1ea94d8dadf6dc2bcc96b80fbcb17e93bb4fa9bad3")
                .put("dex_sha256", "6484678e9deb8d1b7ec3e3891f4e0c174ec3ba3308f6d89ac653799a3805e28a")
                .put("so_sha256", "81bfe0df999227e19dd061258c097d2aa1e271c3274ee2c4d987aedfac3755a2")
        )
        .put(
            "23",
            JSONObject()
                .put("version_name", "1.5.0")
                .put("apk_sha256", "54276113e7e056d90936681996b682b8bf2d776133b26c74a990ec8b031f7b01")
                .put("dex_sha256", "52cced1ddca7a47cc66b75ca8b548bf150a3a5ba73e427f3e06f0b129ac7fcb8")
                .put("so_sha256", "b22e83e3050322f73a24fca23772f168c82f9d8fe88a49cc32533dcd374e784f")
        )
        .put(
            "24",
            JSONObject()
                .put("version_name", "1.6.0")
                .put("apk_sha256", "90e8cfa6f6f219dcbcacddf099a3b92dcf2fcbdd4812eaa77bf1f825e6ab7d71")
                .put("dex_sha256", "4e4692a7a765fa7c41742e60971905db8fc9c55551d2a093a8fff3e980727c49")
                .put("so_sha256", "eb8f550945fe972324e644fa5d12e985b1a4d241c083da3434c47077171bb7ed")
        )
        .put(
            "25",
            JSONObject()
                .put("version_name", "1.6.1")
                .put("apk_sha256", "dc8a19cca959da352fc6dc593409b50ef0b7a6c241de872d985c182ded0b38f0")
                .put("dex_sha256", "1dc8ce25cd1ba3254f0cbf716f37b2a70b601d135290d31a650edc1b580da643")
                .put("so_sha256", "80c4033ba11e51b255dde5c0ccb795538a3f4af18952e8dc082699451bf18464")
        )
        .put(
            "26",
            JSONObject()
                .put("version_name", "1.6.2")
                .put("apk_sha256", "0ace047efd0b8b45e1a959ca3d8704ada7ec7d6a800b3bb74fbf27a17a948b74")
                .put("dex_sha256", "b244e69956473053b8ac803e8feb2267fb8567a4e462a022f3097429f2fea49e")
                .put("so_sha256", "87a7d869e05056c63435c22de52f10b800b01fdd1ddf85ad579bfd6788d0f8cc")
        )
        .put(
            "27",
            JSONObject()
                .put("version_name", "1.7.0")
                .put("apk_sha256", "0df1dea1f7931a9b8eb88caae2b0dcf15a9487564a974d3a6eb4e4e4866919f7")
                .put("dex_sha256", "b80ed05a5f1e788617257d4fc21c62257a38662ed509175239bf104bc3b1392c")
                .put("so_sha256", "eab9da4a7947cf3f4c0a6d26e6f214db31f955bd975a9a51b8952c026afec01b")
        )
        .put(
            "28",
            JSONObject()
                .put("version_name", "1.8.0")
                .put("apk_sha256", "3ba91c548a7ec218eb10ed72428022f6d1bd91660e7cfafdcfb4a419ecddef80")
                .put("dex_sha256", "58ae3f0b6efaa2fe4f1c6a927763c34a1eaa8670979411a6be4a79a387fc1ecc")
                .put("so_sha256", "5e21f3a26fdbcc88d08ade5312e0b9e17bdedfbec700ba204b6f4e68d924ce2e")
        )
        .put(
            "29",
            JSONObject()
                .put("version_name", "1.8.1")
                .put("apk_sha256", "e58b528a2c406e71cc6d019dd0348fb343a4a60e36fd95de80491e0ba3bd921d")
                .put("dex_sha256", "8a0fa87cf03793e1acddd4d9544b994d0e57cf92e7aeffde4e821920417a029f")
                .put("so_sha256", "eadafb88b6bb8701ce161cdd8cf37b2442c171afabfeab7ed682b4bedf842b23")
        )
        .put(
            "30",
            JSONObject()
                .put("version_name", "1.8.2")
                .put("apk_sha256", "2725b48fb0d7e67fd05d2fd4ae8b36202301e22584309763e03371bade1a1fe9")
                .put("dex_sha256", "fa76e68c3129828f1bc817766c0bed34cff4119e63ae44203c40886ea2b27ad0")
                .put("so_sha256", "0a479700e0ad40094793d51e4b8926b7637f7604310b93cab3d18f6b16a739c8")
        )
        .put(
            "31",
            JSONObject()
                .put("version_name", "1.8.3")
                .put("apk_sha256", "66101e00893fae6d693d758f0f5abbf8ab4cc2aa00c38a60ccfe3e2fdbf36954")
                .put("dex_sha256", "2e6484bef095ef082249c278765d23132a49b596b80bfe98ca320d08118a066d")
                .put("so_sha256", "d8d4767307cb20d38426beb6da864d4a38bb6d18ced577cc40f920c7bd004d70")
        )
        .put(
            "32",
            JSONObject()
                .put("version_name", "2.0.0")
                .put("apk_sha256", "9d53ce071bac7d1027de4b98b164a0edfbbce5c69cf97a0d1c054e9943f371f8")
                .put("dex_sha256", "c90cca5798004002b05e53f69b2ea8624b934b128c40c0c19252364d007a1912")
                .put("so_sha256", "a92f722be358f37201c22c2d258cfc040427ec03a4c5ec4b354935e4779a4d93")
        )
        .put(
            "33",
            JSONObject()
                .put("version_name", "2.1.0")
                .put("apk_sha256", "45b643285faa5f30d86fdc8fc8be8eef0f2257f4a239ec29aec13554e0617139")
                .put("dex_sha256", "29e94f6f43dd128ee01958c92f0f966eda8069f5fbfd9f47889e5a7c7b834e89")
                .put("so_sha256", "5d04f04f9d75159909a774130606e9d35878b1c230865ea714c9904174fc4b95")
        )
        .put(
            "34",
            JSONObject()
                .put("version_name", "2.2.0")
                .put("apk_sha256", "826ef418dcdc1967ba67f9f971daf61b76b9cb9ecea72c625bba3ea489ecf4f0")
                .put("dex_sha256", "3f141a6a7267cd86fbe62dd434f8b87d2f8821f12c382fa3c28bb5416072d8f8")
                .put("so_sha256", "e29538ff408bb7327f0aa0db43572db94fbe3a88a89b87609cd8accda3ea367e")
        )
        .put(
            "35",
            JSONObject()
                .put("version_name", "2.3.0")
                .put("apk_sha256", "11820c891cac945a4501ce599ac454ae7e5727ae2f465f7d4cb262f3993b6758")
                .put("dex_sha256", "9a4a053f2adfde243e3c28ac8a32892815ef473f839f9c2fe4073e0029eaa33c")
                .put("so_sha256", "1034f7d2ff5ba3f9524584a2b0f6e9d949751db3722cbc961514432b7503c80f")
        )
        .put(
            "36",
            JSONObject()
                .put("version_name", "2.3.1")
                .put("apk_sha256", "eab4b81bca220d05218bb452da8d461e2eaf83025131198406f5096e6473adf0")
                .put("dex_sha256", "cf8c81494e8d4de14e537879c814b15e66e0cd38a207fd5d5641444c883de3a5")
                .put("so_sha256", "ce01d938328bfbd4f7bd4021e1c99139eff9a26dffadeee529345735327cb017")
        )
        .put(
            "37",
            JSONObject()
                .put("version_name", "2.3.2")
                .put("apk_sha256", "883fe69a778964f53ba12cc828543c37df4a2b775c706ea9c28ab0dd944e436d")
                .put("dex_sha256", "68a83ba74b32e5a477f3a0541d0e9213a51e10a92844c1679c071b1781e714e8")
                .put("so_sha256", "ea0230fa566b37cb6a2c753e2ab3ed3ee6a2d335525fbd500f79ee061c267887")
        )
        .put(
            "38",
            JSONObject()
                .put("version_name", "2.3.3")
                .put("apk_sha256", "0c58dcd4bf724467fc4ec45b2795b02cf45dfa4def22699a241b8268d822c5c4")
                .put("dex_sha256", "fc2a5641be6c99083f82ee13119f71e780031af9ee3cd1e9cf7386ef7570c50a")
                .put("so_sha256", "276de40c49fdb6c080e1c64f12329b7f1c2e826ceda5a23bf1e8fc5d66801529")
        )
        .put(
            "39",
            JSONObject()
                .put("version_name", "2.4.0")
                .put("apk_sha256", "ed3b96f43fef96dc8e167bd36d50ed65444d8bacb9f3b5308461cab1401773ee")
                .put("dex_sha256", "f2d68ce7d14adaf08d27ee94dc08093a257bb711df0164ff07b01a68b35911fe")
                .put("so_sha256", "de23c29d152a2d6127bfdb483e6cd186ff977a8b4d9a1f4a146ed9c6cb5fdabf")
        )

    private fun defaultPolicy(): JSONObject = JSONObject()
        .put("min_version_code", 14)
        .put("latest_version_code", 39)
        .put("latest_version_name", "2.4.0")
        .put("maintenance_mode", false)
        .put("apk_download_url", "https://github.com/sahadat01832-del/freedom-smp-config/releases/latest")
        .put("discord_webhook_url", "")
        .put("official_builds", defaultOfficialBuilds())

    private fun defaultDb(): JSONObject = JSONObject()
        .put("policy", defaultPolicy())
        .put("users", JSONObject())
        .put("devices", JSONObject())
        .put("tamper_reports", JSONArray())

    private fun ensureLoadedLocked() {
        val dir = serverDirProvider() ?: return
        if (loadedDir != null && loadedDir == dir) return
        loadedDir = dir
        if (!dir.exists()) dir.mkdirs()

        // Load or create security_config.json. Weak/legacy defaults are rotated on
        // sight; the old file is kept as security_config.json.bak (owner-only).
        val cfgFile = File(dir, "security_config.json")
        var cfg = JSONObject()
        if (cfgFile.exists()) {
            try { cfg = JSONObject(cfgFile.readText(Charsets.UTF_8)) } catch (_: Exception) { cfg = JSONObject() }
        }
        var cfgChanged = !cfgFile.exists()
        val storedPw = cfg.optString("admin_password", "").trim()
        if (storedPw.isEmpty() || SecurityUtils.sha256Hex(storedPw) == LEGACY_ADMIN_PASSWORD_SHA256) {
            cfg.put("admin_password", SecurityUtils.randomPassword(24))
            cfgChanged = true
        }
        val storedHs = cfg.optString("handshake_secret", "").trim()
        val hsNeedsRotation = storedHs.isEmpty() ||
            (legacyHandshakeSecret.isNotBlank() && SecurityUtils.constantTimeEquals(storedHs, legacyHandshakeSecret))
        if (hsNeedsRotation) {
            cfg.put("handshake_secret", AppRole.bakedHandshakeSecret.ifBlank { SecurityUtils.randomPassword(40) })
            cfgChanged = true
        }
        if (!cfg.has("public_api_port")) { cfg.put("public_api_port", PUBLIC_API_PORT); cfgChanged = true }
        if (!cfg.has("port")) { cfg.put("port", 8088); cfgChanged = true }
        if (!cfg.has("allow_legacy_handshake")) { cfg.put("allow_legacy_handshake", true); cfgChanged = true }
        if (!cfg.has("official_builds")) { cfg.put("official_builds", defaultOfficialBuilds()); cfgChanged = true }
        if (cfgChanged) {
            if (cfgFile.exists()) {
                try {
                    val bak = File(dir, "security_config.json.bak")
                    cfgFile.copyTo(bak, overwrite = true)
                    try {
                        bak.setReadable(false, false)
                        bak.setReadable(true, true)
                        bak.setWritable(true, true)
                    } catch (_: Exception) {}
                } catch (_: Exception) {}
            }
            try { writeFileAtomic(cfgFile, cfg.toString(2)) } catch (_: Exception) {}
        }
        adminPassword = cfg.optString("admin_password", "").trim()
            .ifEmpty { SecurityUtils.randomPassword(24) }
        handshakeSecret = cfg.optString("handshake_secret", "").trim()
            .ifEmpty { AppRole.bakedHandshakeSecret.ifBlank { SecurityUtils.randomPassword(40) } }
        allowLegacyHandshake = cfg.optBoolean("allow_legacy_handshake", true)
        val pap = cfg.optInt("public_api_port", PUBLIC_API_PORT)
        if (pap in 1..65535) publicApiPort = pap

        // Load or initialize security_db.json
        val dbFile = File(dir, "security_db.json")
        db = defaultDb()
        if (dbFile.exists()) {
            try {
                val parsed = JSONObject(dbFile.readText(Charsets.UTF_8))
                val p = parsed.optJSONObject("policy")
                if (p != null) {
                    val mergedPolicy = defaultPolicy()
                    val keys = p.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        mergedPolicy.put(k, p.get(k))
                    }
                    val defaults = defaultOfficialBuilds()
                    val ob = mergedPolicy.optJSONObject("official_builds") ?: JSONObject()
                    val defKeys = defaults.keys()
                    while (defKeys.hasNext()) {
                        val ver = defKeys.next()
                        val defEntry = defaults.getJSONObject(ver)
                        val curEntry = ob.optJSONObject(ver)
                        if (curEntry == null) {
                            ob.put(ver, defEntry)
                        } else {
                            // Keep built-in official build hashes synced while preserving extra fields like apk_sha256.
                            val fKeys = defEntry.keys()
                            while (fKeys.hasNext()) {
                                val fk = fKeys.next()
                                val dv = defEntry.optString(fk, "")
                                if (dv.isNotEmpty()) curEntry.put(fk, dv)
                            }
                        }
                    }
                    mergedPolicy.put("official_builds", ob)
                    db.put("policy", mergedPolicy)
                }
                parsed.optJSONObject("users")?.let { db.put("users", it) }
                parsed.optJSONObject("devices")?.let { db.put("devices", it) }
                parsed.optJSONArray("tamper_reports")?.let { db.put("tamper_reports", it) }
            } catch (_: Exception) {
                db = defaultDb()
            }
        } else {
            saveLocked()
        }
    }

    private fun saveLocked() {
        val dir = serverDirProvider() ?: return
        try {
            if (!dir.exists()) dir.mkdirs()
            writeFileAtomic(File(dir, "security_db.json"), db.toString())
        } catch (_: Exception) {}
    }

    /** Coalesces high-frequency checkin/activity writes so massive concurrent traffic never lags eMMC/TPS. */
    private fun scheduleSaveLocked() {
        if (savePending.compareAndSet(false, true)) {
            try {
                saveExec.schedule({
                    savePending.set(false)
                    synchronized(lock) {
                        if (loadedDir != null) saveLocked()
                    }
                }, 3L, TimeUnit.SECONDS)
            } catch (_: Exception) {
                savePending.set(false)
                saveLocked()
            }
        }
    }

    fun flushNow() {
        if (savePending.getAndSet(false)) {
            synchronized(lock) {
                if (loadedDir != null) saveLocked()
            }
        }
    }

    private fun hmacBytes(secret: String, data: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update(data, 0, length)
        return mac.doFinal()
    }

    private fun hmacHex(secret: String, canonical: String): String {
        val raw = canonical.toByteArray(Charsets.UTF_8)
        val bytes = hmacBytes(secret, raw, raw.size)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun issueSessionTokenLocked(username: String, deviceHash: String): String {
        val cleanUser = username.trim().lowercase()
        if (cleanUser.isEmpty()) return ""
        val cleanDevice = deviceHash.trim()
        return hmacHex(handshakeSecret, "fsmp-session-v1|$cleanUser|$cleanDevice")
    }

    /**
     * Issues a deterministic HMAC-SHA256 player session token bound to `username + device_hash`.
     * Included as `"session_token"` in `/api/security/checkin` replies.
     */
    fun issueSessionToken(username: String, deviceHash: String): String {
        synchronized(lock) {
            ensureLoadedLocked()
            return issueSessionTokenLocked(username, deviceHash)
        }
    }

    /**
     * Verifies a player session token bound to `username + device_hash` in constant time.
     */
    fun verifySessionToken(username: String, deviceHash: String, token: String): Boolean {
        val cleanUser = username.trim().lowercase()
        val cleanToken = token.trim().lowercase()
        if (cleanUser.isEmpty() || cleanToken.isEmpty()) return false
        val expected = synchronized(lock) {
            ensureLoadedLocked()
            issueSessionTokenLocked(cleanUser, deviceHash)
        }
        if (expected.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            cleanToken.toByteArray(Charsets.UTF_8)
        )
    }

    /** Returns a snapshot of users currently marked online within `ONLINE_TIMEOUT_SECS`. */
    fun getOnlineUsersSnapshot(): JSONArray {
        synchronized(lock) {
            ensureLoadedLocked()
            val all = usersListLocked()
            val online = JSONArray()
            for (i in 0 until all.length()) {
                val u = all.optJSONObject(i) ?: continue
                if (u.optBoolean("online", false)) {
                    online.put(
                        JSONObject()
                            .put("username", u.optString("username", ""))
                            .put("team", u.optString("team", ""))
                            .put("ping_ms", u.optInt("ping_ms", 0))
                            .put("dimension", u.optString("dimension", "overworld"))
                            .put("current_server", u.optString("current_server", ""))
                            .put("online", true)
                    )
                }
            }
            return online
        }
    }

    /**
     * Returns a lightweight read-only snapshot of all tracked users (safe non-sensitive fields only)
     * for profile / starter-AP seeding without copying full history or sensitive device fields.
     */
    fun getAllUsersSummarySnapshot(): JSONArray {
        synchronized(lock) {
            ensureLoadedLocked()
            val nowSec = System.currentTimeMillis() / 1000L
            val usersObj = db.optJSONObject("users") ?: return JSONArray()
            val out = JSONArray()
            val keys = usersObj.keys()
            while (keys.hasNext()) {
                val u = usersObj.optJSONObject(keys.next()) ?: continue
                val name = u.optString("username", "").trim()
                if (name.isEmpty()) continue
                out.put(
                    JSONObject()
                        .put("username", name)
                        .put("online", computeIsOnline(u, nowSec))
                        .put("playtime_total_secs", u.optLong("playtime_total_secs", 0L).coerceAtLeast(0L))
                        .put("team", u.optString("team", ""))
                        .put("ping_ms", u.optInt("ping_ms", 0))
                        .put("dimension", u.optString("dimension", "overworld"))
                        .put("current_server", u.optString("current_server", ""))
                )
            }
            return out
        }
    }

    /**
     * Handles binary UDP game-packet frames (`FSMP` v1) on public port `:7777`.
     * Frame layout:
     *   [0..3]  Magic "FSMP" (0x46 0x53 0x4D 0x50)
     *   [4]     Version (0x01)
     *   [5]     OpCode: 0x01=PING, 0x02=CHECKIN, 0x03=ACTIVITY, 0x04=TAMPER, 0x05=STATUS, 0x06=PLAYTIME
     *   [6..9]  Request ID (big-endian u32, echoed in reply)
     *   [10..11] Payload length (big-endian u16, max 1150)
     *   [12..12+len-1] UTF-8 JSON body
     *   [12+len..12+len+15] 16-byte truncated HMAC-SHA256 over [0..12+len-1]
     * Invalid/unauthenticated packets are silently dropped (returns null) to prevent UDP amplification.
     */
    fun handleUdpPacket(packet: ByteArray, length: Int): ByteArray? =
        handleUdpPacketMulti(packet, length, "local").firstOrNull()

    fun handleUdpPacketMulti(packet: ByteArray, length: Int, remoteKey: String): List<ByteArray> {
        if (length < UDP_HEADER_LEN + UDP_TAG_LEN) return emptyList()
        if (packet[0] != 0x46.toByte() || packet[1] != 0x53.toByte() ||
            packet[2] != 0x4D.toByte() || packet[3] != 0x50.toByte()
        ) return emptyList()
        if (packet[4] != UDP_PROTO_VERSION) return emptyList()

        val op = packet[5].toInt() and 0xFF
        val payloadLen = ((packet[10].toInt() and 0xFF) shl 8) or (packet[11].toInt() and 0xFF)
        if (payloadLen > UDP_MAX_PAYLOAD || length != UDP_HEADER_LEN + payloadLen + UDP_TAG_LEN) return emptyList()

        val secrets = synchronized(lock) {
            ensureLoadedLocked()
            handshakeSecretsForVerifyLocked()
        }
        val receivedTag = packet.copyOfRange(UDP_HEADER_LEN + payloadLen, length)
        var secret: String? = null
        for (candidate in secrets) {
            val expectedTag = hmacBytes(candidate, packet, UDP_HEADER_LEN + payloadLen).copyOfRange(0, UDP_TAG_LEN)
            if (MessageDigest.isEqual(expectedTag, receivedTag)) { secret = candidate; break }
        }
        val matchedSecret = secret ?: return emptyList()

        if (op == UDP_OP_API_PROXY) {
            return handleUdpApiProxy(matchedSecret, packet, payloadLen, remoteKey)
        }

        val body = if (payloadLen > 0) String(packet, UDP_HEADER_LEN, payloadLen, Charsets.UTF_8).trim() else ""
        val replyOp: Int
        val respJson: String
        try {
            when (op) {
                UDP_OP_PING -> {
                    replyOp = op or 0x80
                    respJson = JSONObject()
                        .put("ok", true)
                        .put("service", "freedom-security-udp")
                        .put("port", publicApiPort)
                        .put("ts", System.currentTimeMillis() / 1000L)
                        .toString()
                }
                UDP_OP_CHECKIN -> {
                    replyOp = op or 0x80
                    respJson = handleCheckin(body).body
                }
                UDP_OP_ACTIVITY -> {
                    replyOp = op or 0x80
                    respJson = handleActivity(body).body
                }
                UDP_OP_TAMPER -> {
                    replyOp = op or 0x80
                    respJson = handleTamperReport(body).body
                }
                UDP_OP_STATUS -> {
                    replyOp = op or 0x80
                    val b = parseJson(body)
                    respJson = handleStatusValues(
                        b.optString("username", "").ifEmpty { b.optString("user", "") },
                        b.optString("device_hash", "").ifEmpty { b.optString("device", "") }
                    ).body
                }
                UDP_OP_PLAYTIME -> {
                    replyOp = op or 0x80
                    respJson = handlePlaytime(body).body
                }
                else -> return emptyList()
            }
        } catch (t: Throwable) {
            return listOf(
                buildUdpReply(
                    matchedSecret,
                    0xFF,
                    packet,
                    JSONObject().put("ok", false).put("error", t.message ?: "Bad packet").toString()
                )
            )
        }

        return listOf(buildUdpReply(matchedSecret, replyOp, packet, respJson))
    }

    private fun handleUdpApiProxy(secret: String, packet: ByteArray, payloadLen: Int, remoteKey: String): List<ByteArray> {
        if (payloadLen < 2) return emptyList()
        val reqId = ((packet[6].toInt() and 0xFF) shl 24) or
            ((packet[7].toInt() and 0xFF) shl 16) or
            ((packet[8].toInt() and 0xFF) shl 8) or
            (packet[9].toInt() and 0xFF)
        val cacheKey = "$remoteKey|$reqId"
        val subType = packet[UDP_HEADER_LEN].toInt() and 0xFF
        val now = System.currentTimeMillis()

        // Resend specific cached response chunks on client pull.
        if (subType == PROXY_SUB_REQ_RESEND) {
            val count = packet[UDP_HEADER_LEN + 1].toInt() and 0xFF
            if (count <= 0 || count > 64 || payloadLen < 2 + count * 2) return emptyList()
            val cached = synchronized(proxyLock) {
                pruneProxyMapsLocked(now)
                proxyRespCache[cacheKey]
            } ?: return emptyList()
            val wanted = LinkedHashSet<Int>(count)
            for (i in 0 until count) {
                val off = UDP_HEADER_LEN + 2 + i * 2
                val idx = ((packet[off].toInt() and 0xFF) shl 8) or (packet[off + 1].toInt() and 0xFF)
                if (idx in 0 until cached.chunkCount) wanted.add(idx)
            }
            return buildProxyResponseFrames(secret, packet, cached, wanted.toList())
        }

        if (subType != PROXY_SUB_REQ_CHUNK || payloadLen < PROXY_CHUNK_HEADER_LEN) return emptyList()
        val flags = packet[UDP_HEADER_LEN + 1].toInt() and 0xFF
        val chunkIdx = ((packet[UDP_HEADER_LEN + 2].toInt() and 0xFF) shl 8) or
            (packet[UDP_HEADER_LEN + 3].toInt() and 0xFF)
        val chunkTotal = ((packet[UDP_HEADER_LEN + 4].toInt() and 0xFF) shl 8) or
            (packet[UDP_HEADER_LEN + 5].toInt() and 0xFF)
        val totalLen = ((packet[UDP_HEADER_LEN + 6].toInt() and 0xFF) shl 24) or
            ((packet[UDP_HEADER_LEN + 7].toInt() and 0xFF) shl 16) or
            ((packet[UDP_HEADER_LEN + 8].toInt() and 0xFF) shl 8) or
            (packet[UDP_HEADER_LEN + 9].toInt() and 0xFF)
        if (chunkTotal <= 0 || chunkTotal > PROXY_MAX_CHUNKS || chunkIdx >= chunkTotal) return emptyList()
        if (totalLen <= 0 || totalLen > PROXY_MAX_COMPRESSED_BYTES) return emptyList()
        val sliceLen = payloadLen - PROXY_CHUNK_HEADER_LEN
        if (sliceLen <= 0 || sliceLen > PROXY_MAX_CHUNK_DATA) return emptyList()
        val slice = packet.copyOfRange(UDP_HEADER_LEN + PROXY_CHUNK_HEADER_LEN, UDP_HEADER_LEN + payloadLen)

        var assembledBytes: ByteArray? = null
        var assembledFlags = flags
        var ackReceivedCount = 0
        var ownedFuture: CompletableFuture<CachedProxyResponse>? = null
        var waitFuture: CompletableFuture<CachedProxyResponse>? = null
        var cachedHit: CachedProxyResponse? = null

        synchronized(proxyLock) {
            pruneProxyMapsLocked(now)
            proxyRespCache[cacheKey]?.let { cachedHit = it }
            if (cachedHit == null) {
                proxyInflight[cacheKey]?.let { waitFuture = it }
            }
            if (cachedHit == null && waitFuture == null) {
                if (chunkTotal == 1) {
                    if (slice.size != totalLen) return emptyList()
                    assembledBytes = slice
                    assembledFlags = flags
                    ackReceivedCount = 1
                } else {
                    var asm = proxyAssemblies[cacheKey]
                    if (asm != null && asm.flags != flags) {
                        proxyAssemblies.remove(cacheKey)
                        return emptyList()
                    }
                    if (asm == null || asm.totalChunks != chunkTotal || asm.totalLen != totalLen) {
                        if (proxyAssemblies.size >= PROXY_MAX_INFLIGHT) {
                            val oldest = proxyAssemblies.entries.iterator()
                            if (oldest.hasNext()) { oldest.next(); oldest.remove() }
                        }
                        asm = ProxyAssembly(chunkTotal, totalLen, flags, now)
                        proxyAssemblies[cacheKey] = asm
                    }
                    if (asm.chunks[chunkIdx] == null) {
                        if (asm.receivedBytes + slice.size > totalLen) {
                            proxyAssemblies.remove(cacheKey)
                            return emptyList()
                        }
                        asm.chunks[chunkIdx] = slice
                        asm.receivedChunks++
                        asm.receivedBytes += slice.size
                    }
                    if (asm.receivedChunks < asm.totalChunks) {
                        ackReceivedCount = asm.receivedChunks
                    } else {
                        if (asm.receivedBytes != asm.totalLen) {
                            proxyAssemblies.remove(cacheKey)
                            return emptyList()
                        }
                        val out = ByteArray(asm.totalLen)
                        var pos = 0
                        for (part in asm.chunks) {
                            val b = part ?: return emptyList()
                            if (pos + b.size > out.size) return emptyList()
                            System.arraycopy(b, 0, out, pos, b.size)
                            pos += b.size
                        }
                        assembledFlags = asm.flags
                        proxyAssemblies.remove(cacheKey)
                        assembledBytes = out
                        ackReceivedCount = asm.totalChunks
                    }
                }
                if (assembledBytes != null) {
                    ownedFuture = CompletableFuture()
                    proxyInflight[cacheKey] = ownedFuture!!
                }
            }
        }

        cachedHit?.let { return buildProxyResponseFrames(secret, packet, it, null) }
        waitFuture?.let { pending ->
            val waited = try {
                pending.get(10L, TimeUnit.SECONDS)
            } catch (_: Exception) {
                return emptyList()
            }
            return buildProxyResponseFrames(secret, packet, waited, null)
        }
        val reqBytes = assembledBytes
        val myFuture = ownedFuture
        if (reqBytes == null || myFuture == null) {
            return listOf(buildProxyAckFrame(secret, packet, chunkIdx, ackReceivedCount))
        }

        val respCached = try {
            val res = executeProxyRequest(reqBytes, assembledFlags)
            synchronized(proxyLock) {
                pruneProxyMapsLocked(System.currentTimeMillis())
                if (proxyRespCache.size >= PROXY_MAX_CACHE) {
                    val oldest = proxyRespCache.entries.iterator()
                    if (oldest.hasNext()) { oldest.next(); oldest.remove() }
                }
                proxyRespCache[cacheKey] = res
                proxyInflight.remove(cacheKey)
            }
            myFuture.complete(res)
            res
        } catch (t: Throwable) {
            synchronized(proxyLock) {
                proxyInflight.remove(cacheKey)
            }
            myFuture.completeExceptionally(t)
            return emptyList()
        }
        return buildProxyResponseFrames(secret, packet, respCached, null)
    }

    private fun pruneProxyMapsLocked(now: Long) {
        val aIt = proxyAssemblies.entries.iterator()
        while (aIt.hasNext()) {
            if (now - aIt.next().value.createdAtMs > PROXY_TTL_MS) aIt.remove()
        }
        val rIt = proxyRespCache.entries.iterator()
        while (rIt.hasNext()) {
            if (now - rIt.next().value.createdAtMs > PROXY_TTL_MS) rIt.remove()
        }
    }

    private fun executeProxyRequest(compressedOrRaw: ByteArray, flags: Int): CachedProxyResponse {
        val rawReq = try {
            if ((flags and PROXY_FLAG_GZIP) != 0) gunzipBounded(compressedOrRaw, PROXY_MAX_RAW_BYTES)
            else compressedOrRaw
        } catch (_: Exception) {
            return packProxyResponse(400, """{"ok":false,"error":"Invalid gzip payload"}""")
        }
        val reqObj = try {
            JSONObject(String(rawReq, Charsets.UTF_8))
        } catch (_: Exception) {
            return packProxyResponse(400, """{"ok":false,"error":"Invalid proxy JSON"}""")
        }
        val method = reqObj.optString("m", "GET").trim().uppercase()
        val path = reqObj.optString("p", "").trim()
        val query = reqObj.optString("q", "")
        val body = reqObj.optString("b", "")
        if (path.isEmpty() || !path.startsWith("/api/")) {
            return packProxyResponse(403, """{"ok":false,"error":"Path denied"}""")
        }
        if (path.startsWith("/api/admin/") ||
            path == "/api/features/achievement/award" ||
            path == "/api/security/handshake-verify"
        ) {
            return packProxyResponse(403, """{"ok":false,"error":"Forbidden over UDP proxy"}""")
        }
        val handler = apiProxyHandler
        val res = try {
            if (handler != null) {
                handler(method, path, query, body)
            } else if (path.startsWith("/api/security/")) {
                handlePublicRequest(method, path, query, body, allowHandshakeVerify = false)
            } else {
                null
            }
        } catch (t: Throwable) {
            HttpResult("500 Internal Server Error", JSONObject().put("ok", false).put("error", t.message ?: "Proxy error").toString())
        }
        if (res == null) {
            return packProxyResponse(404, """{"ok":false,"error":"Not found"}""")
        }
        val code = res.status.substringBefore(' ').toIntOrNull() ?: 200
        return packProxyResponse(code, res.body)
    }

    private fun packProxyResponse(status: Int, body: String): CachedProxyResponse {
        val raw = JSONObject().put("s", status).put("b", body).toString().toByteArray(Charsets.UTF_8)
        val gz = if (raw.size > 200) gzipBytes(raw) else null
        val useGz = gz != null && gz.size < raw.size
        val payload = if (useGz) gz!! else raw
        val chunks = ((payload.size + PROXY_MAX_CHUNK_DATA - 1) / PROXY_MAX_CHUNK_DATA).coerceAtLeast(1)
        if (payload.size > PROXY_MAX_COMPRESSED_BYTES || chunks > PROXY_MAX_CHUNKS) {
            val errRaw = JSONObject()
                .put("s", 413)
                .put("b", """{"ok":false,"error":"Response payload too large"}""")
                .toString()
                .toByteArray(Charsets.UTF_8)
            val errChunks = ((errRaw.size + PROXY_MAX_CHUNK_DATA - 1) / PROXY_MAX_CHUNK_DATA).coerceAtLeast(1)
            return CachedProxyResponse(errRaw, false, errChunks, System.currentTimeMillis())
        }
        return CachedProxyResponse(payload, useGz, chunks, System.currentTimeMillis())
    }

    private fun gzipBytes(input: ByteArray): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(bos).use { it.write(input) }
        return bos.toByteArray()
    }

    private fun gunzipBounded(input: ByteArray, maxBytes: Int): ByteArray {
        java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(input)).use { gz ->
            val bos = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = gz.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) throw IllegalArgumentException("Payload too large")
                bos.write(buf, 0, n)
            }
            return bos.toByteArray()
        }
    }

    private fun buildProxyAckFrame(secret: String, reqPacket: ByteArray, chunkIdx: Int, received: Int): ByteArray {
        val p = ByteArray(6)
        p[0] = PROXY_SUB_REQ_ACK.toByte()
        p[1] = 0
        p[2] = ((chunkIdx ushr 8) and 0xFF).toByte()
        p[3] = (chunkIdx and 0xFF).toByte()
        p[4] = ((received ushr 8) and 0xFF).toByte()
        p[5] = (received and 0xFF).toByte()
        return buildUdpBinaryReply(secret, UDP_OP_API_PROXY or 0x80, reqPacket, p)
    }

    private fun buildProxyResponseFrames(
        secret: String,
        reqPacket: ByteArray,
        cached: CachedProxyResponse,
        onlyIndices: List<Int>?
    ): List<ByteArray> {
        val indices = onlyIndices ?: (0 until cached.chunkCount).toList()
        val frames = ArrayList<ByteArray>(indices.size)
        val flags = if (cached.gzipped) PROXY_FLAG_GZIP else 0
        val totalLen = cached.payload.size
        for (idx in indices) {
            val start = idx * PROXY_MAX_CHUNK_DATA
            if (start >= totalLen) continue
            val len = minOf(PROXY_MAX_CHUNK_DATA, totalLen - start)
            val p = ByteArray(PROXY_CHUNK_HEADER_LEN + len)
            p[0] = PROXY_SUB_RESP_CHUNK.toByte()
            p[1] = flags.toByte()
            p[2] = ((idx ushr 8) and 0xFF).toByte()
            p[3] = (idx and 0xFF).toByte()
            p[4] = ((cached.chunkCount ushr 8) and 0xFF).toByte()
            p[5] = (cached.chunkCount and 0xFF).toByte()
            p[6] = ((totalLen ushr 24) and 0xFF).toByte()
            p[7] = ((totalLen ushr 16) and 0xFF).toByte()
            p[8] = ((totalLen ushr 8) and 0xFF).toByte()
            p[9] = (totalLen and 0xFF).toByte()
            System.arraycopy(cached.payload, start, p, PROXY_CHUNK_HEADER_LEN, len)
            frames.add(buildUdpBinaryReply(secret, UDP_OP_API_PROXY or 0x80, reqPacket, p))
        }
        return frames
    }

    private fun buildUdpReply(secret: String, replyOp: Int, reqPacket: ByteArray, jsonBody: String): ByteArray =
        buildUdpBinaryReply(secret, replyOp, reqPacket, jsonBody.toByteArray(Charsets.UTF_8))

    private fun buildUdpBinaryReply(secret: String, replyOp: Int, reqPacket: ByteArray, payload: ByteArray): ByteArray {
        val out = ByteArray(UDP_HEADER_LEN + payload.size + UDP_TAG_LEN)
        out[0] = 0x46; out[1] = 0x53; out[2] = 0x4D; out[3] = 0x50
        out[4] = UDP_PROTO_VERSION
        out[5] = replyOp.toByte()
        // Echo 4-byte reqId
        out[6] = reqPacket[6]; out[7] = reqPacket[7]; out[8] = reqPacket[8]; out[9] = reqPacket[9]
        out[10] = ((payload.size ushr 8) and 0xFF).toByte()
        out[11] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, out, UDP_HEADER_LEN, payload.size)
        val tag = hmacBytes(secret, out, UDP_HEADER_LEN + payload.size)
        System.arraycopy(tag, 0, out, UDP_HEADER_LEN + payload.size, UDP_TAG_LEN)
        return out
    }

    private fun ensureDeviceLocked(deviceHash: String, deviceModel: String?): JSONObject? {
        if (deviceHash.isBlank()) return null
        val devices = db.getJSONObject("devices")
        val now = System.currentTimeMillis() / 1000L
        var d = devices.optJSONObject(deviceHash)
        if (d == null) {
            d = JSONObject()
                .put("device_hash", deviceHash)
                .put("device_model", if (deviceModel.isNullOrBlank()) "Unknown" else deviceModel)
                .put("usernames", JSONArray())
                .put("launcher_disabled", false)
                .put("ban_reason", "")
                .put("last_seen", now)
            devices.put(deviceHash, d)
        } else if (!deviceModel.isNullOrBlank()) {
            d.put("device_model", deviceModel)
        }
        d.put("last_seen", now)
        return d
    }

    private fun ensureUserLocked(
        username: String,
        clientType: String = "OFFICIAL_VERIFIED",
        launcherVersion: String = "1.8.1",
        versionCode: Int = 0,
        deviceModel: String = "Unknown",
        deviceHash: String = "",
        currentServer: String = "Launcher",
        integrityStatus: String = "OFFICIAL_VERIFIED"
    ): JSONObject? {
        val clean = username.trim()
        val key = clean.lowercase()
        if (key.isEmpty()) return null
        val users = db.getJSONObject("users")
        var u = users.optJSONObject(key)
        if (u == null) {
            u = JSONObject()
                .put("username", clean)
                .put("client_type", clientType)
                .put("launcher_version", launcherVersion)
                .put("version_code", versionCode)
                .put("device_model", deviceModel)
                .put("device_hash", deviceHash)
                .put("known_alts", JSONArray())
                .put("current_server", currentServer)
                .put("recent_servers", JSONArray())
                .put("integrity_status", integrityStatus)
                .put("tamper_reports", JSONArray())
                .put("watchlist", false)
                .put("require_official_launcher", false)
                .put("launcher_disabled", false)
                .put("ban_reason", "")
                .put("last_active_ping", System.currentTimeMillis() / 1000L)
                .put("last_heartbeat_ts", System.currentTimeMillis() / 1000L)
                .put("playtime_total_secs", 0L)
                .put("playtime_by_server", JSONObject())
                .put("active_session_id", "")
                .put("active_session_secs", 0L)
                .put("active_session_server", "")
                .put("online", true)
            users.put(key, u)
        }
        return u
    }

    private fun linkUserToDeviceLocked(username: String, deviceHash: String, deviceModel: String?) {
        val dev = ensureDeviceLocked(deviceHash, deviceModel) ?: return
        val key = username.trim().lowercase()
        if (key.isEmpty()) return
        val arr = dev.optJSONArray("usernames") ?: JSONArray().also { dev.put("usernames", it) }
        val existing = mutableListOf<String>()
        for (i in 0 until arr.length()) existing.add(arr.optString(i))
        if (key !in existing) {
            arr.put(key)
            existing.add(key)
        }
        val users = db.getJSONObject("users")
        for (uKey in existing) {
            val u = users.optJSONObject(uKey) ?: continue
            val alts = JSONArray()
            for (other in existing) {
                if (other != uKey) alts.put(other)
            }
            u.put("known_alts", alts)
        }
    }

    private fun isDisabledLocked(username: String, deviceHash: String): Pair<Boolean, String> {
        val key = username.trim().lowercase()
        val users = db.getJSONObject("users")
        val devices = db.getJSONObject("devices")
        val u = if (key.isNotEmpty()) users.optJSONObject(key) else null
        val d = if (deviceHash.isNotBlank()) devices.optJSONObject(deviceHash) else null
        if (u != null && u.optBoolean("launcher_disabled", false)) {
            return true to u.optString("ban_reason", "").ifBlank { "Disabled by Freedom SMP admin" }
        }
        if (d != null && d.optBoolean("launcher_disabled", false)) {
            return true to d.optString("ban_reason", "").ifBlank { "Device disabled by Freedom SMP admin" }
        }
        return false to ""
    }

    private fun recordRecentServerLocked(u: JSONObject, serverName: String?, serverAddress: String?, ts: Long) {
        val addr = serverAddress?.trim().orEmpty().ifEmpty { "Singleplayer" }
        val name = serverName?.trim().orEmpty().ifEmpty { addr }
        val entry = JSONObject()
            .put("server_name", name)
            .put("server_address", addr)
            .put("timestamp", if (ts > 0) ts else System.currentTimeMillis() / 1000L)
        u.put("current_server", addr)
        val prev = u.optJSONArray("recent_servers") ?: JSONArray()
        val next = JSONArray().put(entry)
        for (i in 0 until prev.length()) {
            if (next.length() >= 20) break
            val item = prev.optJSONObject(i) ?: continue
            if (item.optString("server_address") != addr) next.put(item)
        }
        u.put("recent_servers", next)
    }

    private fun prependLimited(arr: JSONArray, item: JSONObject, maxSize: Int): JSONArray {
        val next = JSONArray().put(item)
        for (i in 0 until arr.length()) {
            if (next.length() >= maxSize) break
            next.put(arr.get(i))
        }
        return next
    }

    private fun sendDiscordAlertAsync(webhookUrl: String, title: String, desc: String) {
        if (webhookUrl.isBlank() || !webhookUrl.startsWith("https://")) return
        webhookExec.execute {
            try {
                val payload = JSONObject().put(
                    "embeds",
                    JSONArray().put(
                        JSONObject()
                            .put("title", title)
                            .put("description", desc)
                            .put("color", 15158332)
                    )
                ).toString()
                val conn = URL(webhookUrl).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("User-Agent", "FreedomSMP-SecurityHub/1.8.1")
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
                conn.disconnect()
            } catch (_: Exception) {}
        }
    }

    fun verifyAdminPassword(headers: Map<String, String>, ownerAuthorized: Boolean): Boolean {
        if (ownerAuthorized) return true
        synchronized(lock) {
            ensureLoadedLocked()
            val headerPw = headers["x-admin-password"]?.trim().orEmpty()
            val auth = headers["authorization"]?.trim().orEmpty()
            val bearer = if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else ""
            val provided = headerPw.ifEmpty { bearer }
            return constantTimeEquals(provided, adminPassword)
        }
    }

    // --- Owner credential management (hub web panel) --------------------------

    private fun persistConfigLocked() {
        val dir = serverDirProvider() ?: return
        try {
            if (!dir.exists()) dir.mkdirs()
            val cfgFile = File(dir, "security_config.json")
            val cfg = try {
                if (cfgFile.exists()) JSONObject(cfgFile.readText(Charsets.UTF_8)) else JSONObject()
            } catch (_: Exception) { JSONObject() }
            cfg.put("port", 8088)
            cfg.put("public_api_port", publicApiPort)
            cfg.put("admin_password", adminPassword)
            cfg.put("handshake_secret", handshakeSecret)
            cfg.put("allow_legacy_handshake", allowLegacyHandshake)
            if (!cfg.has("official_builds")) cfg.put("official_builds", defaultOfficialBuilds())
            writeFileAtomic(cfgFile, cfg.toString(2))
        } catch (_: Exception) {}
    }

    private fun handshakeSecretsForVerifyLocked(): List<String> {
        val out = mutableListOf<String>()
        if (handshakeSecret.isNotEmpty()) out.add(handshakeSecret)
        if (allowLegacyHandshake && legacyHandshakeSecret.isNotEmpty() && legacyHandshakeSecret != handshakeSecret) {
            out.add(legacyHandshakeSecret)
        }
        return out
    }

    fun getAdminPassword(): String = synchronized(lock) {
        ensureLoadedLocked()
        adminPassword
    }

    fun getHandshakeSecret(): String = synchronized(lock) {
        ensureLoadedLocked()
        handshakeSecret
    }

    fun isLegacyHandshakeAllowed(): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        allowLegacyHandshake && legacyHandshakeSecret.isNotEmpty()
    }

    /** Sets a new admin password (min 8 chars) or generates a strong one when blank/short. */
    fun setAdminPassword(newPassword: String?): String = synchronized(lock) {
        ensureLoadedLocked()
        val clean = newPassword?.trim().orEmpty()
        adminPassword = if (clean.length >= 8) clean else SecurityUtils.randomPassword(24)
        persistConfigLocked()
        adminPassword
    }

    /** Sets a new launcher handshake secret (min 16 chars) or generates a strong one. */
    fun setHandshakeSecret(newSecret: String?): String = synchronized(lock) {
        ensureLoadedLocked()
        val clean = newSecret?.trim().orEmpty()
        val validNew = clean.length >= 16 &&
            (legacyHandshakeSecret.isEmpty() || !constantTimeEquals(clean, legacyHandshakeSecret))
        handshakeSecret = if (validNew) clean
            else AppRole.bakedHandshakeSecret.ifBlank { SecurityUtils.randomPassword(40) }
        persistConfigLocked()
        handshakeSecret
    }

    fun setLegacyHandshakeAllowed(allow: Boolean) {
        synchronized(lock) {
            ensureLoadedLocked()
            allowLegacyHandshake = allow
            persistConfigLocked()
        }
    }

    /**
     * Handles public launcher endpoints (`/api/security/...`).
     * Safe to expose on both LAN `:8088` and public-safe `:7777`.
     */
    fun handlePublicRequest(method: String, path: String, query: String, body: String, allowHandshakeVerify: Boolean): HttpResult? {
        return try {
            when ("$method $path") {
                "POST /api/security/checkin" -> handleCheckin(body)
                "POST /api/security/activity" -> handleActivity(body)
                "POST /api/security/playtime" -> handlePlaytime(body)
                "POST /api/security/tamper-report" -> handleTamperReport(body)
                "POST /api/security/crash-report" -> handleCrashReport(body)
                "POST /api/security/perf-live" -> handlePerfLive(body)
                "GET /api/security/status" -> handleStatus(query)
                "POST /api/security/handshake-verify" -> {
                    if (!allowHandshakeVerify) HttpResult("403 Forbidden", """{"ok":false,"error":"LAN only"}""")
                    else handleHandshakeVerify(body)
                }
                else -> null
            }
        } catch (t: Throwable) {
            HttpResult("400 Bad Request", JSONObject().put("ok", false).put("error", t.message ?: "Bad request").toString())
        }
    }

    /**
     * Handles admin security endpoints (`/api/admin/security/...`).
     * Caller MUST enforce LAN-only AND `verifyAdminPassword` before calling.
     */
    fun handleAdminRequest(method: String, path: String, query: String, body: String): HttpResult? {
        return try {
            when ("$method $path") {
                "GET /api/admin/security/users" -> handleAdminUsers()
                "GET /api/admin/security/overview" -> handleAdminOverview()
                "GET /api/admin/security/tampers" -> handleAdminTampers()
                "GET /api/admin/security/crashes" -> handleAdminCrashes()
                "POST /api/admin/security/crashes/clear" -> handleAdminClearCrashes()
                "GET /api/admin/security/perf-live" -> handleAdminPerfLive()
                "GET /api/admin/security/search" -> handleAdminSearch(query)
                "POST /api/admin/security/ban" -> handleAdminBan(body)
                "POST /api/admin/security/unban" -> handleAdminUnban(body)
                "POST /api/admin/security/require-official" -> handleAdminRequireOfficial(body)
                "POST /api/admin/security/watchlist" -> handleAdminWatchlist(body)
                "GET /api/admin/security/policy", "GET /api/admin/security/config" -> handleAdminGetPolicy()
                "POST /api/admin/security/policy", "POST /api/admin/security/config" -> handleAdminSetConfig(body)
                else -> null
            }
        } catch (t: Throwable) {
            HttpResult("400 Bad Request", JSONObject().put("ok", false).put("error", t.message ?: "Bad request").toString())
        }
    }

    private fun parseJson(body: String): JSONObject =
        if (body.isBlank()) JSONObject() else JSONObject(body)

    private fun queryParam(query: String, key: String): String {
        if (query.isBlank()) return ""
        return query.split('&').firstNotNullOfOrNull { pair ->
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == key) java.net.URLDecoder.decode(kv[1], "UTF-8") else null
        } ?: ""
    }

    private fun handleCheckin(body: String): HttpResult {
        val b = parseJson(body)
        val now = System.currentTimeMillis() / 1000L
        val username = b.optString("username", "").trim()
        val deviceHash = b.optString("device_hash", "").trim()
        val deviceModel = b.optString("device_model", "Unknown").trim().ifEmpty { "Unknown" }
        val versionCode = b.optInt("version_code", 0)
        val versionName = b.optString("version_name", "").trim()
        val certSha = b.optString("cert_sha256", "").trim().lowercase()
        val apkSha = b.optString("apk_sha256", "").trim().lowercase()
        val dexSha = b.optString("dex_sha256", "").trim().lowercase()
        val soSha = b.optString("so_sha256", "").trim().lowercase()
        val currentServer = b.optString("current_server", "").trim()

        val flags = mutableListOf<String>()
        val rawFlags = b.optJSONArray("tamper_flags")
        if (rawFlags != null) {
            for (i in 0 until rawFlags.length()) {
                val f = rawFlags.optString(i).trim()
                if (f.isNotEmpty() && f !in flags) flags.add(f)
            }
        }

        var webhookUrl = ""
        val respJson: String
        synchronized(lock) {
            ensureLoadedLocked()
            val policy = db.getJSONObject("policy")
            val officialBuilds = policy.optJSONObject("official_builds") ?: JSONObject()
            val buildWh = officialBuilds.optJSONObject(versionCode.toString())

            if (certSha.isNotEmpty() && certSha != "pc-official" && certSha != PINNED_CERT_SHA256 && "APK_RESIGNED" !in flags) {
                flags.add("APK_RESIGNED")
            }
            if (buildWh != null) {
                val expApk = buildWh.optString("apk_sha256", "").trim().lowercase()
                val expDex = buildWh.optString("dex_sha256", "").trim().lowercase()
                val expSo = buildWh.optString("so_sha256", "").trim().lowercase()
                if (expApk.isNotEmpty() && apkSha.isNotEmpty() && expApk != apkSha && "APK_HASH_MISMATCH" !in flags) {
                    flags.add("APK_HASH_MISMATCH")
                }
                if (expDex.isNotEmpty() && dexSha.isNotEmpty() && expDex != dexSha && "DEX_HASH_MISMATCH" !in flags) {
                    flags.add("DEX_HASH_MISMATCH")
                }
                if (expSo.isNotEmpty() && soSha.isNotEmpty() && expSo != soSha && "SO_HASH_MISMATCH" !in flags) {
                    flags.add("SO_HASH_MISMATCH")
                }
            }
            val integrityStatus = if (flags.isEmpty()) "OFFICIAL_VERIFIED" else "TAMPERED"

            if (username.isNotEmpty()) {
                val u = ensureUserLocked(
                    username = username,
                    clientType = integrityStatus,
                    launcherVersion = versionName.ifEmpty { "b$versionCode" },
                    versionCode = versionCode,
                    deviceModel = deviceModel,
                    deviceHash = deviceHash,
                    currentServer = currentServer.ifEmpty { "Launcher" },
                    integrityStatus = integrityStatus
                )!!
                if (versionName.isNotEmpty()) u.put("launcher_version", versionName)
                u.put("version_code", versionCode)
                u.put("device_model", deviceModel)
                if (deviceHash.isNotEmpty()) u.put("device_hash", deviceHash)
                val specsObj = b.optJSONObject("specs")
                if (specsObj != null && specsObj.length() > 0) {
                    u.put("last_specs", specsObj)
                }
                u.put("integrity_status", integrityStatus)
                u.put("client_type", integrityStatus)
                u.put("last_active_ping", now)
                u.put("last_heartbeat_ts", now)
                u.put("online", true)
                if (currentServer.isNotEmpty()) {
                    recordRecentServerLocked(u, currentServer, currentServer, now)
                }
                if (deviceHash.isNotEmpty()) linkUserToDeviceLocked(username, deviceHash, deviceModel)
                if (flags.isNotEmpty()) {
                    val rep = JSONObject()
                        .put("timestamp", now)
                        .put("username", username)
                        .put("device_hash", deviceHash)
                        .put("violation_codes", JSONArray(flags))
                        .put("apk_sha256", apkSha)
                        .put("dex_sha256", dexSha)
                        .put("so_sha256", soSha)
                        .put("cert_sha256", certSha)
                    u.put("tamper_reports", prependLimited(u.optJSONArray("tamper_reports") ?: JSONArray(), rep, 20))
                    db.put("tamper_reports", prependLimited(db.optJSONArray("tamper_reports") ?: JSONArray(), rep, 200))
                    webhookUrl = policy.optString("discord_webhook_url", "")
                    saveLocked()
                } else {
                    scheduleSaveLocked()
                }
            }

            val (disabled, banReason) = isDisabledLocked(username, deviceHash)
            val maint = policy.optBoolean("maintenance_mode", false)
            val minVer = policy.optInt("min_version_code", 14)
            val latestVer = policy.optInt("latest_version_code", 29)
            val latestVerName = policy.optString("latest_version_name", "1.8.1").ifBlank { "1.8.1" }
            val status = if (!maint && disabled) "DISABLED" else "ACTIVE"
            val leaseExpiresAt = now + LEASE_DURATION_SECS
            val leaseSig = hmacHex(
                handshakeSecret,
                "$username|$deviceHash|$status|$now|$leaseExpiresAt|$minVer"
            )
            val sessionToken = issueSessionTokenLocked(username, deviceHash)

            respJson = JSONObject()
                .put("status", status)
                .put("integrity_status", integrityStatus)
                .put("tamper_flags", JSONArray(flags))
                .put("lease_issued_at", now)
                .put("lease_expires_at", leaseExpiresAt)
                .put("lease_hours", 72)
                .put("min_version_code", minVer)
                .put("min_supported_version_code", minVer)
                .put("latest_version_code", latestVer)
                .put("latest_version_name", latestVerName)
                .put("apk_download_url", policy.optString("apk_download_url", ""))
                .put("download_url", policy.optString("apk_download_url", ""))
                .put("maintenance_mode", maint)
                .put("ban_reason", banReason)
                .put("appeal_contact", "Join Freedom SMP Discord for appeal")
                .put("signature", leaseSig)
                .put("session_token", sessionToken)
                .toString()
        }

        if (webhookUrl.isNotEmpty() && flags.isNotEmpty()) {
            sendDiscordAlertAsync(
                webhookUrl,
                "🚨 Tampered Launcher Detected",
                "Player: **$username**\nDevice: `$deviceModel` (`${deviceHash.take(16)}…`)\nFlags: `${flags.joinToString(", ")}`"
            )
        }
        return HttpResult("200 OK", respJson)
    }

    private fun handleActivity(body: String): HttpResult {
        val b = parseJson(body)
        val now = b.optLong("timestamp", System.currentTimeMillis() / 1000L)
        val username = b.optString("username", "").trim()
        synchronized(lock) {
            ensureLoadedLocked()
            if (username.isNotEmpty()) {
                val u = ensureUserLocked(
                    username = username,
                    deviceModel = b.optString("device_model", "Unknown"),
                    deviceHash = b.optString("device_hash", ""),
                    launcherVersion = b.optString("launcher_version", "1.8.1"),
                    integrityStatus = b.optString("integrity_status", "OFFICIAL_VERIFIED")
                )!!
                b.optString("device_model", "").trim().takeIf { it.isNotEmpty() }?.let { u.put("device_model", it) }
                val dh = b.optString("device_hash", "").trim()
                if (dh.isNotEmpty()) {
                    u.put("device_hash", dh)
                    linkUserToDeviceLocked(username, dh, u.optString("device_model"))
                }
                b.optString("launcher_version", "").trim().takeIf { it.isNotEmpty() }?.let { u.put("launcher_version", it) }
                b.optString("integrity_status", "").trim().takeIf { it.isNotEmpty() }?.let { u.put("integrity_status", it) }
                u.put("last_active_ping", now)
                u.put("last_heartbeat_ts", now)
                u.put("online", true)
                recordRecentServerLocked(
                    u,
                    b.optString("server_name", ""),
                    b.optString("server_address", ""),
                    now
                )
                scheduleSaveLocked()
            }
        }
        return HttpResult("200 OK", """{"ok":true}""")
    }

    private fun handlePlaytime(body: String): HttpResult {
        val b = parseJson(body)
        val serverNow = System.currentTimeMillis() / 1000L
        val rawTs = b.optLong("timestamp", 0L)
        val now = if (rawTs > 0L && kotlin.math.abs(serverNow - rawTs) <= 300L) rawTs else serverNow
        val event = b.optString("event", "heartbeat").trim().lowercase()
        if (event != "join" && event != "heartbeat" && event != "leave") {
            return HttpResult("400 Bad Request", """{"ok":false,"error":"Invalid playtime event"}""")
        }
        val username = b.optString("username", "").trim()
        val deviceHash = b.optString("device_hash", "").trim()
        val mode = b.optString("mode", "").trim()
        val serverName = b.optString("server_name", "").trim()
        val serverAddress = b.optString("server_address", "").trim()
        val sessionId = b.optString("session_id", "").trim()
        val hasElapsed = b.has("elapsed_secs") && !b.isNull("elapsed_secs")
        val elapsedSecs = if (hasElapsed) b.optLong("elapsed_secs", 0L).coerceAtLeast(0L) else 0L

        val serverKey = when {
            serverAddress.isNotEmpty() -> serverAddress
            serverName.isNotEmpty() -> serverName
            mode.isNotEmpty() -> mode
            else -> "Singleplayer"
        }

        var totalSecs = 0L
        var isOnlineNow = false
        synchronized(lock) {
            ensureLoadedLocked()
            if (username.isEmpty()) {
                return HttpResult("400 Bad Request", """{"ok":false,"error":"Missing username"}""")
            }
            val u = ensureUserLocked(
                username = username,
                deviceHash = deviceHash,
                currentServer = serverKey
            )!!
            if (deviceHash.isNotEmpty()) {
                u.put("device_hash", deviceHash)
                linkUserToDeviceLocked(username, deviceHash, u.optString("device_model"))
            }

            val prevSessionId = u.optString("active_session_id", "")
            val prevSessionSecs = u.optLong("active_session_secs", 0L).coerceAtLeast(0L)
            val prevHb = u.optLong("last_heartbeat_ts", u.optLong("last_active_ping", 0L))
            val prevTotal = u.optLong("playtime_total_secs", 0L).coerceAtLeast(0L)
            val byServer = u.optJSONObject("playtime_by_server") ?: JSONObject().also {
                u.put("playtime_by_server", it)
            }

            val delta: Long
            when (event) {
                "join" -> {
                    if (sessionId.isNotEmpty() && sessionId == prevSessionId) {
                        delta = if (hasElapsed) (elapsedSecs - prevSessionSecs).coerceIn(0L, MAX_PLAYTIME_DELTA_SECS) else 0L
                        if (hasElapsed) u.put("active_session_secs", maxOf(prevSessionSecs, elapsedSecs))
                    } else {
                        delta = if (hasElapsed && elapsedSecs in 1L..600L) elapsedSecs else 0L
                        u.put("active_session_id", sessionId)
                        u.put("active_session_secs", if (hasElapsed) elapsedSecs else 0L)
                        u.put("active_session_server", serverKey)
                    }
                    isOnlineNow = true
                }
                "heartbeat" -> {
                    delta = when {
                        sessionId.isNotEmpty() && sessionId == prevSessionId && hasElapsed -> {
                            u.put("active_session_secs", maxOf(prevSessionSecs, elapsedSecs))
                            (elapsedSecs - prevSessionSecs).coerceIn(0L, MAX_PLAYTIME_DELTA_SECS)
                        }
                        sessionId.isNotEmpty() && sessionId != prevSessionId -> {
                            u.put("active_session_id", sessionId)
                            u.put("active_session_secs", if (hasElapsed) elapsedSecs else 0L)
                            u.put("active_session_server", serverKey)
                            if (hasElapsed && elapsedSecs in 1L..600L) elapsedSecs else 0L
                        }
                        hasElapsed && elapsedSecs > prevSessionSecs -> {
                            u.put("active_session_secs", elapsedSecs)
                            (elapsedSecs - prevSessionSecs).coerceIn(0L, MAX_PLAYTIME_DELTA_SECS)
                        }
                        prevHb > 0L && now > prevHb -> {
                            (now - prevHb).coerceIn(0L, ONLINE_TIMEOUT_SECS + 30L)
                        }
                        else -> 0L
                    }
                    isOnlineNow = true
                }
                else -> { // "leave"
                    delta = when {
                        sessionId.isNotEmpty() && sessionId == prevSessionId && hasElapsed -> {
                            (elapsedSecs - prevSessionSecs).coerceIn(0L, MAX_PLAYTIME_DELTA_SECS)
                        }
                        hasElapsed && elapsedSecs > prevSessionSecs && prevSessionId.isEmpty() -> {
                            elapsedSecs.coerceIn(0L, 600L)
                        }
                        prevHb > 0L && now > prevHb && u.optBoolean("online", false) -> {
                            (now - prevHb).coerceIn(0L, ONLINE_TIMEOUT_SECS)
                        }
                        else -> 0L
                    }
                    u.put("active_session_id", "")
                    u.put("active_session_secs", 0L)
                    u.put("active_session_server", "")
                    isOnlineNow = false
                }
            }

            totalSecs = prevTotal + delta
            u.put("playtime_total_secs", totalSecs)
            if (delta > 0L) {
                val curSrvSecs = byServer.optLong(serverKey, 0L).coerceAtLeast(0L)
                byServer.put(serverKey, curSrvSecs + delta)
            } else if (!byServer.has(serverKey)) {
                byServer.put(serverKey, 0L)
            }
            if (mode.isNotEmpty()) u.put("last_mode", mode)
            u.put("last_heartbeat_ts", now)
            u.put("last_active_ping", now)
            u.put("online", isOnlineNow)
            recordRecentServerLocked(u, serverName.ifEmpty { serverKey }, serverAddress.ifEmpty { serverKey }, now)
            if (event == "leave") saveLocked() else scheduleSaveLocked()
        }
        return HttpResult(
            "200 OK",
            JSONObject()
                .put("ok", true)
                .put("event", event)
                .put("online", isOnlineNow)
                .put("playtime_total_secs", totalSecs)
                .toString()
        )
    }

    private fun handleTamperReport(body: String): HttpResult {
        val b = parseJson(body)
        val now = b.optLong("timestamp", System.currentTimeMillis() / 1000L)
        b.put("timestamp", now)
        val username = b.optString("username", "").trim()
        var webhookUrl = ""
        synchronized(lock) {
            ensureLoadedLocked()
            db.put("tamper_reports", prependLimited(db.optJSONArray("tamper_reports") ?: JSONArray(), b, 200))
            if (username.isNotEmpty()) {
                val u = ensureUserLocked(
                    username = username,
                    deviceModel = b.optString("device_model", "Unknown"),
                    deviceHash = b.optString("device_hash", ""),
                    integrityStatus = "TAMPERED"
                )!!
                u.put("integrity_status", "TAMPERED")
                u.put("client_type", "TAMPERED")
                u.put("tamper_reports", prependLimited(u.optJSONArray("tamper_reports") ?: JSONArray(), b, 20))
            }
            webhookUrl = db.getJSONObject("policy").optString("discord_webhook_url", "")
            saveLocked()
        }
        if (webhookUrl.isNotEmpty()) {
            val codes = b.optJSONArray("violation_codes")?.toString() ?: "[]"
            sendDiscordAlertAsync(
                webhookUrl,
                "🚨 Forensic Tamper Report",
                "Player: **$username**\nDevice: `${b.optString("device_model", "?")}`\nViolations: `$codes`"
            )
        }
        return HttpResult("200 OK", """{"ok":true,"stored":true}""")
    }

    private fun handleStatus(query: String): HttpResult {
        val username = queryParam(query, "username").ifEmpty { queryParam(query, "user") }
        val deviceHash = queryParam(query, "device_hash").ifEmpty { queryParam(query, "device") }
        return handleStatusValues(username, deviceHash)
    }

    private fun handleStatusValues(username: String, deviceHash: String): HttpResult {
        synchronized(lock) {
            ensureLoadedLocked()
            val policy = db.getJSONObject("policy")
            val (disabled, reason) = isDisabledLocked(username, deviceHash)
            val maint = policy.optBoolean("maintenance_mode", false)
            val resp = JSONObject()
                .put("status", if (!maint && disabled) "DISABLED" else "ACTIVE")
                .put("ban_reason", reason)
                .put("min_version_code", policy.optInt("min_version_code", 14))
                .put("latest_version_code", policy.optInt("latest_version_code", 29))
                .put("latest_version_name", policy.optString("latest_version_name", "1.8.1").ifBlank { "1.8.1" })
                .put("maintenance_mode", maint)
                .toString()
            return HttpResult("200 OK", resp)
        }
    }

    private fun handleHandshakeVerify(body: String): HttpResult {
        val b = parseJson(body)
        val username = b.optString("username", "").trim()
        val deviceHash = b.optString("device_hash", "").trim()
        val versionCode = b.optInt("version_code", 0)
        synchronized(lock) {
            ensureLoadedLocked()
            val policy = db.getJSONObject("policy")
            val (disabled, reason) = isDisabledLocked(username, deviceHash)
            if (disabled) {
                return HttpResult(
                    "200 OK",
                    JSONObject().put("allowed", false).put("code", "BANNED_DEVICE").put("reason", reason).toString()
                )
            }
            val minVer = policy.optInt("min_version_code", 14)
            if (versionCode < minVer) {
                return HttpResult(
                    "200 OK",
                    JSONObject().put("allowed", false).put("code", "FORCE_UPDATE").put("min_version_code", minVer).toString()
                )
            }
            val nonce = b.optString("nonce", "").trim()
            val nowMs = System.currentTimeMillis()
            val nonceIt = seenNonces.entries.iterator()
            while (nonceIt.hasNext()) {
                if (nowMs - nonceIt.next().value > NONCE_TTL_MS) nonceIt.remove()
            }
            if (nonce.isNotEmpty()) {
                if (seenNonces.containsKey(nonce)) {
                    return HttpResult(
                        "200 OK",
                        JSONObject()
                            .put("allowed", false)
                            .put("code", "REPLAY_NONCE")
                            .put("tag", "TAMPERED")
                            .put("reason", "Duplicate handshake nonce")
                            .toString()
                    )
                }
                if (seenNonces.size >= MAX_SEEN_NONCES) {
                    val oldest = seenNonces.entries.iterator()
                    if (oldest.hasNext()) { oldest.next(); oldest.remove() }
                }
                seenNonces[nonce] = nowMs
            }

            val userObj = if (username.isNotEmpty()) db.getJSONObject("users").optJSONObject(username.lowercase()) else null
            val requireOfficial = policy.optBoolean("require_official_launcher", false) ||
                (userObj?.optBoolean("require_official_launcher", false) == true)

            val certSha = b.optString("cert_sha256", "").trim().lowercase()
            val apkSha = b.optString("apk_sha256", "").trim().lowercase()
            val dexSha = b.optString("dex_sha256", "").trim().lowercase()
            val soSha = b.optString("so_sha256", "").trim().lowercase()
            val tamperFlags = b.optString("tamper_flags", "")
            val canonical = "$nonce|$username|$versionCode|$deviceHash|$certSha|$apkSha|$dexSha|$soSha|$tamperFlags"
            val providedHmac = b.optString("hmac", "").trim().lowercase()
            var hmacOk = false
            for (candidate in handshakeSecretsForVerifyLocked()) {
                if (constantTimeEquals(hmacHex(candidate, canonical), providedHmac)) {
                    hmacOk = true
                    break
                }
            }
            val certOk = constantTimeEquals(certSha, PINNED_CERT_SHA256)
            val buildWh = policy.optJSONObject("official_builds")?.optJSONObject(versionCode.toString())
            val knownBuild = buildWh != null
            val expApk = buildWh?.optString("apk_sha256", "")?.trim()?.lowercase().orEmpty()
            val expDex = buildWh?.optString("dex_sha256", "")?.trim()?.lowercase().orEmpty()
            val expSo = buildWh?.optString("so_sha256", "")?.trim()?.lowercase().orEmpty()
            val apkOk = if (requireOfficial) {
                knownBuild && (expApk.isEmpty() || constantTimeEquals(expApk, apkSha))
            } else {
                expApk.isEmpty() || apkSha.isEmpty() || constantTimeEquals(expApk, apkSha)
            }
            val dexOk = if (requireOfficial) {
                knownBuild && (expDex.isEmpty() || constantTimeEquals(expDex, dexSha))
            } else {
                !knownBuild || expDex.isEmpty() || constantTimeEquals(expDex, dexSha)
            }
            val soOk = if (requireOfficial) {
                knownBuild && (expSo.isEmpty() || constantTimeEquals(expSo, soSha))
            } else {
                !knownBuild || expSo.isEmpty() || constantTimeEquals(expSo, soSha)
            }
            val cleanFlags = tamperFlags.trim().isEmpty()
            val verifiedOk = hmacOk && certOk && knownBuild && apkOk && dexOk && soOk && cleanFlags
            val tag = if (verifiedOk) "OFFICIAL_VERIFIED" else "TAMPERED"
            if (requireOfficial && (!verifiedOk || nonce.isEmpty())) {
                return HttpResult(
                    "200 OK",
                    JSONObject()
                        .put("allowed", false)
                        .put("code", if (!knownBuild) "UNKNOWN_BUILD" else "OFFICIAL_REQUIRED")
                        .put("tag", tag)
                        .put("hmac_ok", hmacOk)
                        .put("cert_ok", certOk)
                        .put("apk_ok", apkOk)
                        .put("dex_ok", dexOk)
                        .put("so_ok", soOk)
                        .put("reason", "Official verified Freedom SMP launcher required")
                        .toString()
                )
            }
            return HttpResult(
                "200 OK",
                JSONObject()
                    .put("allowed", true)
                    .put("tag", tag)
                    .put("hmac_ok", hmacOk)
                    .put("cert_ok", certOk)
                    .put("apk_ok", apkOk)
                    .put("dex_ok", dexOk)
                    .put("so_ok", soOk)
                    .toString()
            )
        }
    }

    private fun computeIsOnline(u: JSONObject, nowSec: Long): Boolean {
        if (!u.optBoolean("online", false)) return false
        val lastTs = maxOf(u.optLong("last_heartbeat_ts", 0L), u.optLong("last_active_ping", 0L))
        return lastTs > 0L && (nowSec - lastTs) <= ONLINE_TIMEOUT_SECS
    }

    private fun usersListLocked(): JSONArray {
        val nowSec = System.currentTimeMillis() / 1000L
        val usersObj = db.getJSONObject("users")
        val list = mutableListOf<JSONObject>()
        val keys = usersObj.keys()
        while (keys.hasNext()) {
            usersObj.optJSONObject(keys.next())?.let { raw ->
                val snap = JSONObject(raw.toString())
                val lastTs = maxOf(raw.optLong("last_heartbeat_ts", 0L), raw.optLong("last_active_ping", 0L))
                snap.put("last_heartbeat_ts", lastTs)
                snap.put("online", computeIsOnline(raw, nowSec))
                snap.put("online_timeout_secs", ONLINE_TIMEOUT_SECS)
                if (!snap.has("playtime_total_secs")) snap.put("playtime_total_secs", 0L)
                if (!snap.has("playtime_by_server")) snap.put("playtime_by_server", JSONObject())
                list.add(snap)
            }
        }
        list.sortWith(
            compareByDescending<JSONObject> { it.optBoolean("online", false) }
                .thenByDescending { maxOf(it.optLong("last_heartbeat_ts", 0L), it.optLong("last_active_ping", 0L)) }
        )
        val arr = JSONArray()
        for (u in list) arr.put(u)
        return arr
    }

    private fun handleAdminUsers(): HttpResult {
        synchronized(lock) {
            ensureLoadedLocked()
            val allTampers = db.optJSONArray("tamper_reports") ?: JSONArray()
            val topTampers = JSONArray()
            for (i in 0 until minOf(allTampers.length(), 50)) topTampers.put(allTampers.get(i))
            val resp = JSONObject()
                .put("policy", db.getJSONObject("policy"))
                .put("users", usersListLocked())
                .put("tamper_reports", topTampers)
                .toString()
            return HttpResult("200 OK", resp)
        }
    }

    private fun handleAdminOverview(): HttpResult {
        synchronized(lock) {
            ensureLoadedLocked()
            val users = usersListLocked()
            var verified = 0
            var banned = 0
            var online = 0
            for (i in 0 until users.length()) {
                val u = users.getJSONObject(i)
                if (u.optString("integrity_status") == "OFFICIAL_VERIFIED") verified++
                if (u.optBoolean("launcher_disabled", false)) banned++
                if (u.optBoolean("online", false)) online++
            }
            val resp = JSONObject()
                .put("total_users", users.length())
                .put("online_users", online)
                .put("verified_users", verified)
                .put("banned_users", banned)
                .put("tamper_reports", (db.optJSONArray("tamper_reports") ?: JSONArray()).length())
                .put("policy", db.getJSONObject("policy"))
                .toString()
            return HttpResult("200 OK", resp)
        }
    }

    private fun handleAdminTampers(): HttpResult {
        synchronized(lock) {
            ensureLoadedLocked()
            val resp = JSONObject()
                .put("tamper_reports", db.optJSONArray("tamper_reports") ?: JSONArray())
                .toString()
            return HttpResult("200 OK", resp)
        }
    }

    private fun crashReportsFile(): File? {
        val dir = serverDirProvider() ?: return null
        val dataDir = File(dir, "data")
        if (!dataDir.exists()) dataDir.mkdirs()
        return File(dataDir, "crash_reports.json")
    }

    private fun loadCrashReportsLocked(): JSONArray {
        val f = crashReportsFile() ?: return JSONArray()
        if (!f.isFile) return JSONArray()
        return try {
            val raw = f.readText(Charsets.UTF_8).trim()
            if (raw.startsWith("[")) JSONArray(raw) else JSONArray()
        } catch (_: Throwable) {
            JSONArray()
        }
    }

    private fun saveCrashReportsLocked(arr: JSONArray) {
        val f = crashReportsFile() ?: return
        try {
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleCrashReport(body: String): HttpResult {
        val b = parseJson(body)
        val now = System.currentTimeMillis() / 1000L
        val ts = b.optLong("timestamp", now).let { if (it > 1_000_000_000_000L) it / 1000L else if (it <= 0L) now else it }
        val username = b.optString("username", "Unknown").trim().take(32).ifEmpty { "Unknown" }
        val deviceHash = b.optString("device_hash", "").trim().take(64)
        val deviceModel = b.optString("device_model", "Unknown").trim().take(80).ifEmpty { "Unknown" }
        val androidVer = b.optString("android_version", "").trim().take(40)
        val apiLevel = b.optInt("api_level", 0)
        val appVersion = b.optString("app_version", "").trim().take(32)
        val versionCode = b.optInt("version_code", 0)
        val totalRamMb = b.optInt("total_ram_mb", 0)
        val rssMb = b.optInt("rss_mb", 0)
        val activeShader = b.optString("active_shader", "").trim().take(64)
        val graphicsTier = b.optString("graphics_tier", "").trim().take(64)
        val crashType = b.optString("crash_type", "CRASH").trim().take(40).ifEmpty { "CRASH" }
        val issueCategory = b.optString("issue_category", "").trim().take(32)
        val userComment = b.optString("user_comment", "").trim().take(500)
        val specsObj = b.optJSONObject("specs") ?: JSONObject()
        val summary = b.optString("summary", "").trim().take(300)
        val logText = b.optString("log", "").take(16_384)
        val reportId = b.optString("report_id", "").trim().take(64)
            .ifEmpty { "${ts}_${username}_${crashType}".replace(Regex("[^A-Za-z0-9_\\-]"), "_") }

        val entry = JSONObject()
            .put("id", reportId)
            .put("timestamp", ts)
            .put("received_at", now)
            .put("username", username)
            .put("device_hash", deviceHash)
            .put("device_model", deviceModel)
            .put("android_version", androidVer)
            .put("api_level", apiLevel)
            .put("app_version", appVersion)
            .put("version_code", versionCode)
            .put("total_ram_mb", totalRamMb)
            .put("rss_mb", rssMb)
            .put("active_shader", activeShader)
            .put("graphics_tier", graphicsTier)
            .put("crash_type", crashType)
            .put("issue_category", issueCategory)
            .put("user_comment", userComment)
            .put("specs", specsObj)
            .put("summary", summary)
            .put("log", logText)

        var webhookUrl = ""
        var storedNew = true
        synchronized(lock) {
            ensureLoadedLocked()
            val cur = loadCrashReportsLocked()
            // Deduplicate by report_id so retries never spam duplicate entries
            var dup = false
            for (i in 0 until cur.length()) {
                val existing = cur.optJSONObject(i) ?: continue
                if (existing.optString("id") == reportId) {
                    dup = true
                    break
                }
            }
            if (!dup) {
                val updated = prependLimited(cur, entry, 100)
                saveCrashReportsLocked(updated)
            } else {
                storedNew = false
            }
            webhookUrl = db.getJSONObject("policy").optString("discord_webhook_url", "")
        }
        if (storedNew && webhookUrl.isNotEmpty()) {
            sendDiscordAlertAsync(
                webhookUrl,
                "💥 Remote Client Crash ($crashType)",
                "Player: **$username** (`v$appVersion` / `$versionCode`)\nDevice: `$deviceModel` (Android $androidVer, ${totalRamMb}MB RAM)\nShader: `${activeShader.ifEmpty { "None" }}`\nSummary: `${summary.take(180)}`"
            )
        }
        return HttpResult("200 OK", JSONObject().put("ok", true).put("stored", storedNew).put("id", reportId).toString())
    }

    private fun handleAdminCrashes(): HttpResult {
        synchronized(lock) {
            ensureLoadedLocked()
            val list = loadCrashReportsLocked()
            val resp = JSONObject()
                .put("ok", true)
                .put("count", list.length())
                .put("crashes", list)
                .toString()
            return HttpResult("200 OK", resp)
        }
    }

    private fun handleAdminClearCrashes(): HttpResult {
        synchronized(lock) {
            ensureLoadedLocked()
            saveCrashReportsLocked(JSONArray())
            return HttpResult("200 OK", """{"ok":true,"cleared":true}""")
        }
    }

    private class LivePerfEntry(
        var latest: JSONObject,
        var updatedAtSec: Long,
        val fpsHistory: java.util.ArrayDeque<Double> = java.util.ArrayDeque(32),
        var samplesTotal: Long = 0L,
        var fpsSum: Double = 0.0
    )

    private val perfLock = Any()
    private val livePerfMap = LinkedHashMap<String, LivePerfEntry>()
    private val perfSummaryMap = LinkedHashMap<String, JSONObject>()
    @Volatile private var lastPerfSummaryFlushSec: Long = 0L

    private fun perfSummaryFile(): File? {
        val dir = serverDirProvider() ?: return null
        val dataDir = File(dir, "data")
        if (!dataDir.exists()) dataDir.mkdirs()
        return File(dataDir, "perf_summary.json")
    }

    private fun handlePerfLive(body: String): HttpResult {
        val b = parseJson(body)
        val now = System.currentTimeMillis() / 1000L
        val username = b.optString("username", "Unknown").trim().take(32).ifEmpty { "Unknown" }
        val platform = b.optString("platform", "unknown").trim().lowercase().take(16).ifEmpty { "unknown" }
        val deviceModel = b.optString("device_model", "Unknown").trim().take(80).ifEmpty { "Unknown" }
        val gpu = b.optString("gpu", "").trim().take(80)
        val fps = b.optDouble("fps", 0.0).coerceIn(0.0, 999.0)
        val key = "$username|$platform|$deviceModel"

        val normalized = JSONObject()
            .put("username", username)
            .put("platform", platform)
            .put("state", b.optString("state", "IN_GAME").trim().take(24).ifEmpty { "IN_GAME" })
            .put("server", b.optString("server", "").trim().take(80))
            .put("device_model", deviceModel)
            .put("app_version", b.optString("app_version", "").take(32))
            .put("gpu", gpu)
            .put("backend", b.optString("backend", "").take(24))
            .put("fps", fps)
            .put("p1_low_fps", b.optDouble("p1_low_fps", 0.0).coerceIn(0.0, 999.0))
            .put("avg_frame_ms", b.optDouble("avg_frame_ms", 0.0).coerceIn(0.0, 2000.0))
            .put("peak_frame_ms", b.optDouble("peak_frame_ms", 0.0).coerceIn(0.0, 5000.0))
            .put("stutters_50ms", b.optInt("stutters_50ms", 0).coerceIn(0, 9999))
            .put("cpu_ms", b.optDouble("cpu_ms", 0.0).coerceIn(0.0, 2000.0))
            .put("gpu_wait_ms", b.optDouble("gpu_wait_ms", 0.0).coerceIn(0.0, 2000.0))
            .put("top_stages", b.optJSONArray("top_stages") ?: JSONArray())
            .put("draw_calls", b.optInt("draw_calls", 0).coerceIn(0, 1_000_000))
            .put("drawn_sections", b.optInt("drawn_sections", 0).coerceIn(0, 1_000_000))
            .put("terrain_pass_draws", b.optJSONArray("terrain_pass_draws") ?: JSONArray())
            .put("entity_count", b.optInt("entity_count", 0).coerceIn(0, 100_000))
            .put("render_distance", b.optInt("render_distance", 0).coerceIn(0, 64))
            .put("resolution_scale", b.optInt("resolution_scale", 100).coerceIn(25, 200))
            .put("preset", b.optString("preset", "").take(32))
            .put("shader", b.optString("shader", "").take(64))
            .put("present_mode", b.optString("present_mode", "").take(24))
            .put("ram_total_mb", b.optLong("ram_total_mb", 0L).coerceIn(0L, 1_048_576L))
            .put("rss_mb", b.optLong("rss_mb", 0L).coerceIn(0L, 1_048_576L))
            .put("thermal_status", b.optInt("thermal_status", 0).coerceIn(0, 6))
            .put("bottleneck", b.optString("bottleneck", "SMOOTH").take(40))
            .put("recommendation", b.optString("recommendation", "").take(180))
            .put("specs", b.optJSONObject("specs") ?: JSONObject())
            .put("server_ts", now)

        var shouldFlush = false
        var summarySnapshot = ""
        synchronized(perfLock) {
            val it = livePerfMap.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (now - e.value.updatedAtSec > 60L) it.remove()
            }
            if (livePerfMap.size >= 64 && !livePerfMap.containsKey(key)) {
                val oldestKey = livePerfMap.keys.firstOrNull()
                if (oldestKey != null) livePerfMap.remove(oldestKey)
            }
            val entry = livePerfMap.getOrPut(key) { LivePerfEntry(normalized, now) }
            entry.latest = normalized
            entry.updatedAtSec = now
            if (entry.fpsHistory.size >= 30) entry.fpsHistory.removeFirst()
            entry.fpsHistory.addLast(fps)
            entry.samplesTotal += 1L
            entry.fpsSum += fps

            val sumKey = "$platform|$deviceModel|$gpu"
            val agg = perfSummaryMap.getOrPut(sumKey) {
                JSONObject()
                    .put("platform", platform)
                    .put("device_model", deviceModel)
                    .put("gpu", gpu)
                    .put("samples", 0L)
                    .put("fps_sum", 0.0)
                    .put("avg_fps", 0.0)
            }
            val samples = agg.optLong("samples", 0L) + 1L
            val fpsSum = agg.optDouble("fps_sum", 0.0) + fps
            agg.put("samples", samples)
                .put("fps_sum", fpsSum)
                .put("avg_fps", kotlin.math.round((fpsSum / samples) * 10.0) / 10.0)
                .put("last_seen", now)

            if (now - lastPerfSummaryFlushSec >= 300L) {
                lastPerfSummaryFlushSec = now
                shouldFlush = true
                val arr = JSONArray()
                for (v in perfSummaryMap.values) arr.put(v)
                summarySnapshot = JSONObject().put("updated_at", now).put("devices", arr).toString()
            }
        }
        if (shouldFlush && summarySnapshot.isNotEmpty()) {
            try {
                perfSummaryFile()?.writeText(summarySnapshot)
            } catch (_: Throwable) {}
        }
        return HttpResult("200 OK", """{"ok":true}""")
    }

    private fun handleAdminPerfLive(): HttpResult {
        val now = System.currentTimeMillis() / 1000L
        val devices = JSONArray()
        val summaries = JSONArray()
        synchronized(perfLock) {
            val it = livePerfMap.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (now - e.value.updatedAtSec > 60L) {
                    it.remove()
                    continue
                }
                val copy = JSONObject(e.value.latest.toString())
                val hist = JSONArray()
                for (h in e.value.fpsHistory) hist.put(h)
                copy.put("fps_history", hist)
                copy.put("age_sec", (now - e.value.updatedAtSec).coerceAtLeast(0L))
                devices.put(copy)
            }
            for (v in perfSummaryMap.values) summaries.put(v)
        }
        val recentCrashes = JSONArray()
        val recentFeedback = JSONArray()
        val clientSpecs = JSONArray()
        synchronized(lock) {
            ensureLoadedLocked()
            val all = loadCrashReportsLocked()
            for (i in 0 until all.length()) {
                val item = all.optJSONObject(i) ?: continue
                val ct = item.optString("crash_type", "")
                if (ct == "USER_FEEDBACK") {
                    if (recentFeedback.length() < 30) recentFeedback.put(item)
                } else {
                    if (recentCrashes.length() < 20) recentCrashes.put(item)
                }
            }
            val users = usersListLocked()
            for (i in 0 until users.length()) {
                val u = users.optJSONObject(i) ?: continue
                val sp = u.optJSONObject("last_specs")
                clientSpecs.put(
                    JSONObject()
                        .put("username", u.optString("username", "Unknown"))
                        .put("device_model", u.optString("device_model", "Unknown"))
                        .put("launcher_version", u.optString("launcher_version", ""))
                        .put("last_seen", u.optLong("last_heartbeat_ts", u.optLong("last_active_ping", 0L)))
                        .put("integrity_status", u.optString("integrity_status", ""))
                        .put("specs", sp ?: JSONObject())
                )
            }
        }
        val resp = JSONObject()
            .put("ok", true)
            .put("ts", now)
            .put("active_count", devices.length())
            .put("devices", devices)
            .put("summaries", summaries)
            .put("feedback", recentFeedback)
            .put("crashes", recentCrashes)
            .put("client_specs", clientSpecs)
            .toString()
        return HttpResult("200 OK", resp)
    }

    private fun handleAdminSearch(query: String): HttpResult {
        val q = queryParam(query, "q").trim().lowercase()
        synchronized(lock) {
            ensureLoadedLocked()
            val all = usersListLocked()
            val matched = JSONArray()
            for (i in 0 until all.length()) {
                val u = all.getJSONObject(i)
                if (q.isEmpty()) {
                    matched.put(u)
                    continue
                }
                val hit = u.optString("username").lowercase().contains(q) ||
                    u.optString("device_hash").lowercase().contains(q) ||
                    u.optString("device_model").lowercase().contains(q) ||
                    u.optString("current_server").lowercase().contains(q) ||
                    run {
                        val alts = u.optJSONArray("known_alts") ?: JSONArray()
                        var f = false
                        for (j in 0 until alts.length()) {
                            if (alts.optString(j).lowercase().contains(q)) { f = true; break }
                        }
                        f
                    }
                if (hit) matched.put(u)
            }
            return HttpResult("200 OK", JSONObject().put("query", q).put("results", matched).toString())
        }
    }

    private fun handleAdminBan(body: String): HttpResult {
        val b = parseJson(body)
        val reason = b.optString("ban_reason", b.optString("reason", "")).trim()
            .ifEmpty { "Disabled by Freedom SMP admin" }
        val banAlts = if (b.has("ban_linked_alts")) b.optBoolean("ban_linked_alts", true)
        else b.optBoolean("ban_alts", true)
        val rawUsername = b.optString("username", "").trim()
        val uKey = rawUsername.lowercase()
        var devHash = b.optString("device_hash", "").trim()
        val bannedUsers = mutableListOf<String>()

        synchronized(lock) {
            ensureLoadedLocked()
            val users = db.getJSONObject("users")
            if (uKey.isNotEmpty()) {
                val u = ensureUserLocked(rawUsername)!!
                u.put("launcher_disabled", true)
                u.put("ban_reason", reason)
                if (devHash.isEmpty()) devHash = u.optString("device_hash", "")
                bannedUsers.add(u.optString("username", rawUsername))
            }
            if (devHash.isNotEmpty()) {
                val d = ensureDeviceLocked(devHash, null)!!
                d.put("launcher_disabled", true)
                d.put("ban_reason", reason)
                if (banAlts) {
                    val linked = d.optJSONArray("usernames") ?: JSONArray()
                    for (i in 0 until linked.length()) {
                        val altKey = linked.optString(i)
                        val altUser = users.optJSONObject(altKey) ?: continue
                        altUser.put("launcher_disabled", true)
                        altUser.put("ban_reason", reason)
                        val altName = altUser.optString("username", altKey)
                        if (altName !in bannedUsers) bannedUsers.add(altName)
                    }
                }
            }
            saveLocked()
        }

        // Kick banned player(s) immediately if online on Pumpkin server
        for (name in bannedUsers) {
            try { onKickPlayer(name, reason) } catch (_: Exception) {}
        }

        return HttpResult(
            "200 OK",
            JSONObject()
                .put("ok", true)
                .put("banned_users", JSONArray(bannedUsers))
                .put("device_hash", devHash)
                .toString()
        )
    }

    private fun handleAdminUnban(body: String): HttpResult {
        val b = parseJson(body)
        val uKey = b.optString("username", "").trim().lowercase()
        var devHash = b.optString("device_hash", "").trim()
        synchronized(lock) {
            ensureLoadedLocked()
            val users = db.getJSONObject("users")
            val devices = db.getJSONObject("devices")
            if (uKey.isNotEmpty()) {
                users.optJSONObject(uKey)?.let { u ->
                    u.put("launcher_disabled", false)
                    u.put("ban_reason", "")
                    if (devHash.isEmpty()) devHash = u.optString("device_hash", "")
                }
            }
            if (devHash.isNotEmpty()) {
                devices.optJSONObject(devHash)?.let { d ->
                    d.put("launcher_disabled", false)
                    d.put("ban_reason", "")
                    val linked = d.optJSONArray("usernames") ?: JSONArray()
                    for (i in 0 until linked.length()) {
                        users.optJSONObject(linked.optString(i))?.let { altU ->
                            altU.put("launcher_disabled", false)
                            altU.put("ban_reason", "")
                        }
                    }
                }
            }
            saveLocked()
        }
        return HttpResult("200 OK", """{"ok":true}""")
    }

    private fun handleAdminRequireOfficial(body: String): HttpResult {
        val b = parseJson(body)
        val uKey = b.optString("username", "").trim().lowercase()
        synchronized(lock) {
            ensureLoadedLocked()
            if (uKey.isNotEmpty()) {
                db.getJSONObject("users").optJSONObject(uKey)?.let {
                    it.put("require_official_launcher", b.optBoolean("enabled", false))
                    saveLocked()
                }
            }
        }
        return HttpResult("200 OK", """{"ok":true}""")
    }

    private fun handleAdminWatchlist(body: String): HttpResult {
        val b = parseJson(body)
        val uKey = b.optString("username", "").trim().lowercase()
        synchronized(lock) {
            ensureLoadedLocked()
            if (uKey.isNotEmpty()) {
                db.getJSONObject("users").optJSONObject(uKey)?.let {
                    val flag = if (b.has("enabled")) b.optBoolean("enabled", false) else b.optBoolean("watchlisted", false)
                    it.put("watchlist", flag)
                    saveLocked()
                }
            }
        }
        return HttpResult("200 OK", """{"ok":true}""")
    }

    private fun handleAdminGetPolicy(): HttpResult {
        synchronized(lock) {
            ensureLoadedLocked()
            return HttpResult("200 OK", JSONObject().put("ok", true).put("policy", db.getJSONObject("policy")).toString())
        }
    }

    private fun handleAdminSetConfig(body: String): HttpResult {
        val b = parseJson(body)
        synchronized(lock) {
            ensureLoadedLocked()
            val policy = db.getJSONObject("policy")
            if (b.has("min_version_code")) policy.put("min_version_code", b.optInt("min_version_code", 14).coerceAtLeast(1))
            if (b.has("latest_version_code")) policy.put("latest_version_code", b.optInt("latest_version_code", 30).coerceAtLeast(1))
            if (b.has("latest_version_name")) {
                val verName = b.optString("latest_version_name", "").trim()
                if (verName.isNotEmpty()) policy.put("latest_version_name", verName)
            }
            if (b.has("require_official_launcher")) {
                policy.put("require_official_launcher", b.optBoolean("require_official_launcher", false))
            }
            if (b.has("maintenance_mode")) policy.put("maintenance_mode", b.optBoolean("maintenance_mode", false))
            if (b.has("discord_webhook_url")) policy.put("discord_webhook_url", b.optString("discord_webhook_url", ""))
            if (b.has("apk_download_url")) policy.put("apk_download_url", b.optString("apk_download_url", ""))
            b.optJSONObject("official_builds")?.let { incoming ->
                val ob = policy.optJSONObject("official_builds") ?: JSONObject()
                val keys = incoming.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    ob.put(k, incoming.get(k))
                }
                policy.put("official_builds", ob)
            }
            saveLocked()
            return HttpResult("200 OK", JSONObject().put("ok", true).put("policy", policy).toString())
        }
    }

    companion object {
        const val PINNED_CERT_SHA256 = "df50dc3a5b35058394e544848b78589dfe5a436d508125ca0e76ed452c7db76d"
        const val V116_DEX_SHA256 = "3591aa7b05b32582078d5a2b03ee51071bbaf00578a966a46017011c33ebfd86"
        const val V116_SO_SHA256 = "70d0a61af20617cf114d3933e8bcc0babad33190cbffc8d13d0b69e76fb690b4"
        const val V117_DEX_SHA256 = "cb91e4ce646f867bcdb7b162906bfdf05e286c70df4e82b6b2621a87eba41c71"
        const val V117_SO_SHA256 = "70d0a61af20617cf114d3933e8bcc0babad33190cbffc8d13d0b69e76fb690b4"
        const val V118_DEX_SHA256 = "5e15e2d197ab80ef297ddc35b746570d86a428702eec5ed2ef6057350679b554"
        const val V118_SO_SHA256 = "70d0a61af20617cf114d3933e8bcc0babad33190cbffc8d13d0b69e76fb690b4"
        const val V120_DEX_SHA256 = "90d5949ed0dcda9e8e99fb5fb3b36970bc32b4763ec01a341c024ae1abc73be8"
        const val V120_SO_SHA256 = "efa7924af6dd1f53a1ea2aed648fa9eaaf5c01fcd5185753f54a83c69c3f18ad"
        // SHA-256 of the old shipped admin default ("sahadatq"); detected and rotated on sight.
        const val LEGACY_ADMIN_PASSWORD_SHA256 = "216eed288f9db8565e471d4ba596b57bd6f8d0032f9dcc591e146d4d04785b79"
        // Legacy launcher handshake secret comes from the hub build config (empty on node
        // builds so the literal never ships in a node APK).
        val LEGACY_HANDSHAKE_SECRET: String = AppRole.legacyHandshakeSecret
        const val LEASE_DURATION_SECS = 72L * 3600L
        const val ONLINE_TIMEOUT_SECS = 150L
        const val MAX_PLAYTIME_DELTA_SECS = 7200L
        const val PUBLIC_API_PORT = 7777
        const val UDP_PROTO_VERSION: Byte = 0x01
        const val UDP_HEADER_LEN = 12
        const val UDP_TAG_LEN = 16
        const val UDP_MAX_PAYLOAD = 1150
        const val UDP_OP_PING = 0x01
        const val UDP_OP_CHECKIN = 0x02
        const val UDP_OP_ACTIVITY = 0x03
        const val UDP_OP_TAMPER = 0x04
        const val UDP_OP_STATUS = 0x05
        const val UDP_OP_PLAYTIME = 0x06
        const val UDP_OP_API_PROXY = 0x07
        const val PROXY_SUB_REQ_CHUNK = 0x01
        const val PROXY_SUB_RESP_CHUNK = 0x02
        const val PROXY_SUB_REQ_RESEND = 0x03
        const val PROXY_SUB_REQ_ACK = 0x04
        const val PROXY_FLAG_GZIP = 0x01
        const val PROXY_CHUNK_HEADER_LEN = 10
        const val PROXY_MAX_CHUNK_DATA = UDP_MAX_PAYLOAD - PROXY_CHUNK_HEADER_LEN
        const val PROXY_MAX_CHUNKS = 128
        const val PROXY_MAX_COMPRESSED_BYTES = 131_072
        const val PROXY_MAX_RAW_BYTES = 262_144
        const val PROXY_MAX_INFLIGHT = 64
        const val PROXY_MAX_CACHE = 64
        const val PROXY_TTL_MS = 15_000L
        const val NONCE_TTL_MS = 120_000L
        const val MAX_SEEN_NONCES = 4096
    }
}
