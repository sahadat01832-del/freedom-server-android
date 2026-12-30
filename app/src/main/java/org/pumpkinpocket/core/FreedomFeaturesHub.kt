package org.pumpkinpocket.core

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Phase 3 lightweight backend features for Freedom SMP (safe for low-RAM Galaxy A6+):
 *
 * 1. Skin Sync (`<serverDir>/data/skins_db.json` + atomic PNGs in `<serverDir>/data/skins/`).
 *    - Enforces valid PNG magic header (`89 50 4E 47`) and strict 64 KB ceiling.
 * 2. Achievement-Based Permanent Custom Level (`<serverDir>/data/levels_db.json`, Lv. 1–100).
 *    - Separate from Minecraft XP; never decreases on death.
 *    - Formula: `level = (1 + floor(sqrt(ap / 25.0))).toInt().coerceIn(1, 100)`.
 *    - Safely seeds starter AP milestones from playtime and economy balance (strictly additive/deduped).
 * 3. Lightweight Live Satellite Map State (in-memory only, 30s TTL, capped size).
 *    - Optional cached read-only `map_config.json` (spawn, landmarks) and `map_grid.json` (<= 256 KB).
 * 4. 100% Manual Event & Auto-Mod System (`<serverDir>/data/events_config.json`).
 *    - Strictly OFF by default (`active = false`), zero scheduled/auto-on events.
 *    - Admin `/api/admin/events/...` routes are LAN `:8088` only.
 */
class FreedomFeaturesHub(
    private val serverDirProvider: () -> File?,
    private val securityHub: FreedomSecurityHub,
    private val economyHub: FreedomEconomyHub,
    private val onOnlinePlayers: () -> List<JSONObject> = { emptyList() },
    private val onRunCommand: (String) -> Boolean = { false },
    private val isTpaEnabled: () -> Boolean = { true },
    private val serverStatusProvider: () -> JSONObject = { JSONObject() }
) {
    data class HttpResult(
        val status: String,
        val body: String,
        val contentType: String = "application/json; charset=utf-8"
    )

    private data class PlayerPos(
        val username: String,
        val x: Double,
        val y: Double,
        val z: Double,
        val yaw: Double,
        val dimension: String,
        val updatedAtMs: Long
    )

    private val skinsLock = Any()
    private val modelsLock = Any()
    private val levelsLock = Any()
    private val eventsLock = Any()
    private val mapCacheLock = Any()
    private val mapPrivacyLock = Any()
    private val tpaLock = Any()

    private var loadedPrivacyDir: File? = null
    private var mapPrivacyDb: JSONObject = JSONObject()

    private data class TpaRequest(
        val id: String,
        val requester: String,
        val target: String,
        val mode: String, // "tpa" (requester -> target) or "tpahere" (target -> requester)
        val createdAtMs: Long,
        val expiresAtMs: Long
    )

    private val playerPositions = ConcurrentHashMap<String, PlayerPos>()
    private val tpaRequests = ConcurrentHashMap<String, TpaRequest>()
    private val worldMap = FreedomWorldMapServer(serverDirProvider)

    private var cachedMapConfigMtime: Long = -1L
    private var cachedMapConfig: JSONObject = defaultMapConfig()
    private var cachedMapGridMtime: Long = -1L
    private var cachedMapGrid: JSONObject? = null

    private var loadedSkinsDir: File? = null
    private var skinsDb: JSONObject = JSONObject()

    private var loadedLevelsDir: File? = null
    private var levelsDb: JSONObject = JSONObject()

    private var loadedEventsDir: File? = null
    private var eventsConfig: JSONObject = defaultEventConfig()

    private fun dataDir(): File? = serverDirProvider()?.let { File(it, "data") }

    private fun skinsDir(): File? = dataDir()?.let { File(it, "skins") }

    private fun writeBytesAtomic(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes)
            tmp.delete()
        }
    }

    private fun writeTextAtomic(file: File, text: String) {
        writeBytesAtomic(file, text.toByteArray(Charsets.UTF_8))
    }

    private fun ok(obj: JSONObject): HttpResult = HttpResult("200 OK", obj.toString())

    private fun err(status: String, msg: String): HttpResult =
        HttpResult(status, JSONObject().put("ok", false).put("error", msg).toString())

    private fun bad(msg: String): HttpResult = err("400 Bad Request", msg)

    private fun parseJson(body: String): JSONObject =
        if (body.isBlank()) JSONObject() else JSONObject(body)

    private fun queryParam(query: String, key: String): String {
        if (query.isBlank()) return ""
        return query.split('&').firstNotNullOfOrNull { pair ->
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == key) URLDecoder.decode(kv[1], "UTF-8") else null
        } ?: ""
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun extractSessionToken(headers: Map<String, String>, body: JSONObject?, query: String): String {
        val headerTok = headers["x-session-token"]?.trim().orEmpty()
        if (headerTok.isNotEmpty()) return headerTok
        val bodyTok = body?.optString("session_token", "")?.trim().orEmpty()
        if (bodyTok.isNotEmpty()) return bodyTok
        return queryParam(query, "session_token").trim()
    }

    private fun extractDeviceHash(body: JSONObject?, query: String): String {
        val bodyDh = body?.optString("device_hash", "")?.trim().orEmpty()
        if (bodyDh.isNotEmpty()) return bodyDh
        return queryParam(query, "device_hash").trim()
    }

    private fun verifyOptionalToken(username: String, deviceHash: String, token: String): HttpResult? {
        if (token.isEmpty()) {
            Log.w("FreedomFeatures", "Allowing request without session_token for user=$username (legacy compatibility)")
            return null
        }
        if (!PLAYER_REGEX.matches(username)) return err("401 Unauthorized", "Invalid session token")
        return if (securityHub.verifySessionToken(username, deviceHash, token)) {
            null
        } else {
            err("401 Unauthorized", "Invalid session token")
        }
    }

    private fun normalizeDimension(raw: String): String {
        return when (raw.trim().lowercase()) {
            "nether", "the_nether", "minecraft:the_nether" -> "nether"
            "end", "the_end", "minecraft:the_end" -> "end"
            else -> "overworld"
        }
    }

    private fun safeJsonRead(file: File): JSONObject? {
        if (!file.exists() || !file.isFile) return null
        return try {
            val raw = file.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) JSONObject() else JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // Public & LAN route dispatchers
    // -------------------------------------------------------------------------

    /**
     * Handles public-safe `/api/features/...` routes (both `:7777` and `:8088`).
     * `POST /api/features/achievement/award` is intentionally rejected here with 403;
     * LAN callers must go through `handleAwardAchievement` after admin/agent auth.
     */
    fun handlePublicRequest(
        method: String,
        path: String,
        query: String,
        body: String,
        headers: Map<String, String>
    ): HttpResult? {
        val cleanPath = path.trimEnd('/').ifEmpty { "/" }
        return try {
            when ("$method $cleanPath") {
                "POST /api/features/skin/set" -> handleSkinSet(parseJson(body), headers, query)
                "GET /api/features/skin/get" -> handleSkinGet(queryParam(query, "username"))
                "GET /api/features/skins/list" -> handleSkinsList(queryParam(query, "online_only") == "1")
                "POST /api/features/model/set" -> handleModelSet(parseJson(body), headers, query)
                "GET /api/features/models/list" -> handleModelsList()
                "POST /api/features/achievement/award" ->
                    err("403 Forbidden", "Admin or trusted LAN hook required")
                "GET /api/features/profile" -> handleProfile(queryParam(query, "username"))
                "GET /api/features/profiles" -> handleProfiles(queryParam(query, "include_all") == "1")
                "POST /api/features/map/pos" -> handleMapPos(parseJson(body), headers, query)
                "POST /api/features/map/privacy" -> handleMapPrivacy(parseJson(body), headers, query)
                "GET /api/features/map/players" -> handleMapPlayers(query)
                "GET /api/features/map/state" -> handleMapState(query)
                "GET /api/features/worldmap/index" -> handleWorldMapIndex()
                "GET /api/features/worldmap/region" -> handleWorldMapRegion(query)
                "GET /api/features/event/active" -> handleEventActive()
                "GET /api/features/status" -> handleServerStatus()
                "POST /api/features/tpa/send" -> handleTpaSend(parseJson(body), headers, query)
                "GET /api/features/tpa/inbox" -> {
                    val u = queryParam(query, "username").trim()
                    val tok = extractSessionToken(headers, null, query)
                    if (tok.isNotEmpty()) {
                        verifyOptionalToken(u, extractDeviceHash(null, query), tok)?.let { return it }
                    }
                    handleTpaInbox(u)
                }
                "POST /api/features/tpa/respond" -> handleTpaRespond(parseJson(body), headers, query)
                else -> null
            }
        } catch (_: Exception) {
            bad("Malformed request payload")
        }
    }

    /** Live Freedom SMP status & uptime snapshot (safe public metadata only). */
    private fun handleServerStatus(): HttpResult {
        val provided = try { serverStatusProvider() } catch (_: Exception) { JSONObject() }
        val playersOnline = if (provided.has("players_online")) {
            provided.optInt("players_online", 0).coerceAtLeast(0)
        } else {
            collectMergedPlayers().size
        }
        val maxPlayers = provided.optInt("max_players", 30).coerceAtLeast(1)
        val uptimeSecs = provided.optLong("uptime_secs", 0L).coerceAtLeast(0L)
        val tps = provided.optDouble("tps", 20.0).let { if (it.isFinite()) it else 20.0 }
        val online = provided.optBoolean("online", true)
        val out = JSONObject()
            .put("ok", true)
            .put("online", online)
            .put("players_online", playersOnline)
            .put("max_players", maxPlayers)
            .put("uptime_secs", uptimeSecs)
            .put("tps", ((tps * 10.0).toInt() / 10.0))
            .put("server_name", "Freedom SMP")
            .put("version", "2.1.0")
        return ok(out)
    }

    /** Generated server world (`.mca` regions) overview index for the launcher world map. */
    private fun handleWorldMapIndex(): HttpResult {
        val arr = worldMap.index()
        val o = JSONObject()
            .put("ok", true)
            .put("dim", "overworld")
            .put("world_epoch", worldMap.worldEpoch())
            .put("regions", arr)
        return HttpResult("200 OK", o.toString())
    }

    /** Hybrid LOD world map region tile (`lod=4` legacy 128px raw, `lod=2` 256px deflated, `lod=1` 256px 1:1 quadrant deflated). */
    private fun handleWorldMapRegion(query: String): HttpResult {
        val dim = queryParam(query, "dim").ifEmpty { "overworld" }
        if (dim != "overworld") return err("404 Not Found", "Only the overworld world map feed is available")
        val rx = queryParam(query, "rx").toIntOrNull() ?: return bad("rx required")
        val rz = queryParam(query, "rz").toIntOrNull() ?: return bad("rz required")
        val lod = queryParam(query, "lod").toIntOrNull() ?: 4
        val qx = queryParam(query, "qx").toIntOrNull() ?: 0
        val qz = queryParam(query, "qz").toIntOrNull() ?: 0
        val tile = worldMap.regionLod(rx, rz, lod, qx, qz) ?: return err("404 Not Found", "Region not generated")
        val o = JSONObject()
            .put("ok", true)
            .put("rx", rx)
            .put("rz", rz)
            .put("lod", lod)
            .put("qx", qx)
            .put("qz", qz)
            .put("rev", tile.rev)
            .put("size", tile.size)
            .put("encoding", if (tile.deflated) "deflate" else "raw")
            .put("pixels", Base64.getEncoder().encodeToString(tile.rgb565))
            .put("heights", Base64.getEncoder().encodeToString(tile.heights))
        return HttpResult("200 OK", o.toString())
    }

    /** LAN `:8088` authenticated endpoint for awarding permanent achievements. */
    fun handleAwardAchievement(method: String, body: String): HttpResult {
        if (method != "POST") return err("405 Method Not Allowed", "POST required")
        return try {
            awardAchievementInternal(parseJson(body))
        } catch (_: Exception) {
            bad("Malformed JSON payload")
        }
    }

    /** LAN `:8088`-only admin endpoints under `/api/admin/events/...`. */
    fun handleAdminEventsRequest(method: String, path: String, body: String): HttpResult? {
        val cleanPath = path.trimEnd('/').ifEmpty { "/" }
        return try {
            when ("$method $cleanPath") {
                "GET /api/admin/events/status" -> handleAdminEventStatus()
                "POST /api/admin/events/publish" -> handleAdminEventPublish(parseJson(body))
                "POST /api/admin/events/toggle" -> handleAdminEventToggle(parseJson(body))
                else -> null
            }
        } catch (_: Exception) {
            bad("Malformed JSON payload")
        }
    }

    // -------------------------------------------------------------------------
    // 1. Skin Sync (`skins_db.json` metadata + `<serverDir>/data/skins/*.png`)
    // -------------------------------------------------------------------------

    private fun ensureSkinsLoadedLocked() {
        val dir = dataDir() ?: return
        if (loadedSkinsDir != null && loadedSkinsDir == dir) return
        loadedSkinsDir = dir
        dir.mkdirs()
        val f = File(dir, "skins_db.json")
        if (f.exists() && f.isFile) {
            skinsDb = safeJsonRead(f) ?: JSONObject()
        } else {
            skinsDb = JSONObject()
        }
    }

    private fun saveSkinsDbLocked() {
        val dir = dataDir() ?: return
        try {
            writeTextAtomic(File(dir, "skins_db.json"), skinsDb.toString())
        } catch (_: Exception) {
        }
    }

    private fun isValidPng(bytes: ByteArray): String? {
        if (bytes.size < 33 || bytes.size > MAX_SKIN_BYTES) return "Invalid PNG size"
        for (i in PNG_HEADER.indices) {
            if (bytes[i] != PNG_HEADER[i]) return "Invalid PNG header (expected 89 50 4E 47)"
        }
        val ihdrLen = ((bytes[8].toInt() and 0xFF) shl 24) or
            ((bytes[9].toInt() and 0xFF) shl 16) or
            ((bytes[10].toInt() and 0xFF) shl 8) or
            (bytes[11].toInt() and 0xFF)
        if (ihdrLen != 13 ||
            bytes[12] != 'I'.code.toByte() ||
            bytes[13] != 'H'.code.toByte() ||
            bytes[14] != 'D'.code.toByte() ||
            bytes[15] != 'R'.code.toByte()
        ) {
            return "Invalid PNG IHDR chunk"
        }
        val width = ((bytes[16].toInt() and 0xFF) shl 24) or
            ((bytes[17].toInt() and 0xFF) shl 16) or
            ((bytes[18].toInt() and 0xFF) shl 8) or
            (bytes[19].toInt() and 0xFF)
        val height = ((bytes[20].toInt() and 0xFF) shl 24) or
            ((bytes[21].toInt() and 0xFF) shl 16) or
            ((bytes[22].toInt() and 0xFF) shl 8) or
            (bytes[23].toInt() and 0xFF)
        if (width != 64 || (height != 64 && height != 32)) {
            return "Skin PNG must be 64x64 or 64x32 (got ${width}x${height})"
        }
        return null
    }

    private fun handleSkinSet(body: JSONObject, headers: Map<String, String>, query: String): HttpResult {
        val username = body.optString("username", "").trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")

        val token = extractSessionToken(headers, body, query)
        val deviceHash = extractDeviceHash(body, query)
        verifyOptionalToken(username, deviceHash, token)?.let { return it }

        val modelRaw = body.optString("model", "classic").trim().lowercase().ifEmpty { "classic" }
        if (modelRaw != "classic" && modelRaw != "slim") {
            return bad("model must be \"classic\" or \"slim\"")
        }

        val skinId = body.optString("skin_id", "custom").trim().ifEmpty { "custom" }
        if (!SKIN_ID_REGEX.matches(skinId)) return bad("Invalid skin_id")

        val rawB64 = body.optString("png_b64", "").trim()
        if (rawB64.isEmpty()) return bad("png_b64 is required")
        val stripped = if (rawB64.startsWith("data:image/png;base64,", ignoreCase = true)) {
            rawB64.substringAfter(',')
        } else {
            rawB64
        }
        val compactB64 = stripped.replace("\n", "").replace("\r", "").replace(" ", "").replace("\t", "")
        if (compactB64.isEmpty() || compactB64.length > MAX_SKIN_B64_CHARS) {
            return bad("Skin PNG exceeds 64 KB limit")
        }

        val pngBytes = try {
            Base64.getDecoder().decode(compactB64)
        } catch (_: IllegalArgumentException) {
            return bad("Invalid base64 encoding for png_b64")
        }
        if (pngBytes.size > MAX_SKIN_BYTES) return bad("Skin PNG exceeds 64 KB limit")
        isValidPng(pngBytes)?.let { return bad(it) }

        val sDir = skinsDir() ?: return err("503 Service Unavailable", "Server directory unavailable")
        val key = username.lowercase()
        val sha256 = sha256Hex(pngBytes)
        val nowSec = System.currentTimeMillis() / 1000L

        val meta = JSONObject()
            .put("username", username)
            .put("model", modelRaw)
            .put("skin_id", skinId)
            .put("sha256", sha256)
            .put("size_bytes", pngBytes.size)
            .put("updated_at", nowSec)

        synchronized(skinsLock) {
            ensureSkinsLoadedLocked()
            val pngFile = File(sDir, "$key.png")
            try {
                writeBytesAtomic(pngFile, pngBytes)
            } catch (_: Exception) {
                return err("500 Internal Server Error", "Failed to save skin file")
            }
            skinsDb.put(key, meta)
            saveSkinsDbLocked()
        }

        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", username)
                .put("model", modelRaw)
                .put("skin_id", skinId)
                .put("sha256", sha256)
                .put("size_bytes", pngBytes.size)
                .put("updated_at", nowSec)
        )
    }

    private fun handleSkinGet(rawUsername: String): HttpResult {
        val username = rawUsername.trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")
        val key = username.lowercase()

        val meta: JSONObject
        val pngB64: String
        synchronized(skinsLock) {
            ensureSkinsLoadedLocked()
            val stored = skinsDb.optJSONObject(key)
                ?: return err("404 Not Found", "Skin not found")
            meta = JSONObject(stored.toString())
            val sDir = skinsDir()
            val pngFile = sDir?.let { File(it, "$key.png") }
            pngB64 = when {
                pngFile != null && pngFile.exists() && pngFile.isFile && pngFile.length() <= MAX_SKIN_BYTES -> {
                    Base64.getEncoder().encodeToString(pngFile.readBytes())
                }
                else -> stored.optString("png_b64", "")
            }
        }
        if (pngB64.isEmpty()) return err("404 Not Found", "Skin PNG data missing")

        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", meta.optString("username", username))
                .put("model", meta.optString("model", "classic"))
                .put("skin_id", meta.optString("skin_id", "custom"))
                .put("sha256", meta.optString("sha256", ""))
                .put("size_bytes", meta.optInt("size_bytes", 0))
                .put("updated_at", meta.optLong("updated_at", 0L))
                .put("png_b64", pngB64)
        )
    }

    private fun handleSkinsList(onlineOnly: Boolean): HttpResult {
        val onlineMap = collectMergedPlayers().keys
        val skins = JSONArray()
        synchronized(skinsLock) {
            ensureSkinsLoadedLocked()
            val keys = skinsDb.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val isOnline = key in onlineMap
                if (onlineOnly && !isOnline) continue
                val entry = skinsDb.optJSONObject(key) ?: continue
                skins.put(
                    JSONObject()
                        .put("username", entry.optString("username", key))
                        .put("model", entry.optString("model", "classic"))
                        .put("skin_id", entry.optString("skin_id", "custom"))
                        .put("sha256", entry.optString("sha256", ""))
                        .put("size_bytes", entry.optInt("size_bytes", 0))
                        .put("updated_at", entry.optLong("updated_at", 0L))
                        .put("online", isOnline)
                )
            }
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("count", skins.length())
                .put("skins", skins)
        )
    }

    // -------------------------------------------------------------------------
    // 1b. 3D .glb Model Assignment Sync (`data/models_db.json`, < 4 KB, no .glb uploads)
    // -------------------------------------------------------------------------

    /**
     * `POST /api/features/model/set` (`username`, `model_id`) — writes `data/models_db.json`
     * and triggers `/3dskin set <username> <model_id>` over RPC so Pumpkin saves the 3D id AND
     * applies the paired 2D fallback skin for Official Java / SKlauncher / Pojav / Bedrock.
     * Send `model_id: ""` or `"clear"` to remove the 3D skin and its 2D fallback.
     */
    private fun handleModelSet(body: JSONObject, headers: Map<String, String>, query: String): HttpResult {
        val username = body.optString("username", "").trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")
        verifyOptionalToken(
            username,
            extractDeviceHash(body, query),
            extractSessionToken(headers, body, query)
        )?.let { return it }
        val rawModel = body.optString("model_id", body.optString("model", ""))
            .trim().lowercase()
        val clear = rawModel.isEmpty() || rawModel == "clear" || rawModel == "none" || rawModel == "off"
        if (!clear && !MODEL_ID_REGEX.matches(rawModel)) return bad("Invalid model_id")
        val dir = dataDir() ?: return err("503 Service Unavailable", "Server directory unavailable")
        val key = username.lowercase()
        val nowSec = System.currentTimeMillis() / 1000L
        synchronized(modelsLock) {
            val f = File(dir, "models_db.json")
            val db = safeJsonRead(f) ?: JSONObject()
            if (clear) {
                db.remove(key)
            } else {
                db.put(
                    key,
                    JSONObject()
                        .put("username", username)
                        .put("model_id", rawModel)
                        .put("updated_at", nowSec)
                )
            }
            try {
                writeTextAtomic(f, db.toString())
            } catch (_: Exception) {
                return err("500 Internal Server Error", "Failed to save model assignment")
            }
        }
        val cmd = if (clear) "3dskin set $username clear" else "3dskin set $username $rawModel"
        val rpcSynced = try { onRunCommand(cmd) } catch (_: Exception) { false }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", username)
                .put("model_id", if (clear) "" else rawModel)
                .put("cleared", clear)
                .put("rpc_synced", rpcSynced)
                .put("updated_at", nowSec)
        )
    }

    /**
     * `GET /api/features/models/list` — compact (< 4 KB) map of active player + NPC model ids.
     * Shape: `{ ok, manifest_version, schema_version, models: {player:{username,model_id}}, npcs: {uuid:model_id} }`.
     */
    private fun handleModelsList(): HttpResult {
        val dir = dataDir() ?: return err("503 Service Unavailable", "Server directory unavailable")
        val models = synchronized(modelsLock) {
            safeJsonRead(File(dir, "models_db.json")) ?: JSONObject()
        }
        val npcs = safeJsonRead(File(dir, "models_npcs.json")) ?: JSONObject()
        val compactModels = JSONObject()
        val mKeys = models.keys()
        var mCount = 0
        while (mKeys.hasNext() && mCount < 128) {
            val k = mKeys.next()
            val v = models.optJSONObject(k) ?: continue
            val modelId = v.optString("model_id", "").trim()
            if (modelId.isEmpty()) continue
            compactModels.put(
                k,
                JSONObject()
                    .put("username", v.optString("username", k))
                    .put("model_id", modelId)
            )
            mCount++
        }
        val compactNpcs = JSONObject()
        val nKeys = npcs.keys()
        var nCount = 0
        while (nKeys.hasNext() && nCount < 64) {
            val k = nKeys.next()
            val modelId = npcs.optString(k, "").trim()
            if (modelId.isEmpty()) continue
            compactNpcs.put(k, modelId)
            nCount++
        }
        val manifestVersion = safeJsonRead(File(dir, "models_manifest.json"))
            ?.optString("manifest_version", "")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "2026-12-29.3d.2"
        return ok(
            JSONObject()
                .put("ok", true)
                .put("schema_version", 1)
                .put("manifest_version", manifestVersion)
                .put("models", compactModels)
                .put("npcs", compactNpcs)
        )
    }

    // -------------------------------------------------------------------------
    // 2. Achievement-Based Permanent Custom Level (`levels_db.json`, Lv. 1–100)
    // -------------------------------------------------------------------------

    private fun ensureLevelsLoadedLocked() {
        val dir = dataDir() ?: return
        if (loadedLevelsDir != null && loadedLevelsDir == dir) return
        loadedLevelsDir = dir
        dir.mkdirs()
        val f = File(dir, "levels_db.json")
        if (f.exists() && f.isFile) {
            levelsDb = safeJsonRead(f) ?: JSONObject()
        } else {
            levelsDb = JSONObject()
        }
    }

    private fun saveLevelsDbLocked() {
        val dir = dataDir() ?: return
        try {
            writeTextAtomic(File(dir, "levels_db.json"), levelsDb.toString())
        } catch (_: Exception) {
        }
    }

    private fun getOrCreateLevelEntryLocked(username: String): Pair<JSONObject, Boolean> {
        val key = username.lowercase()
        val existing = levelsDb.optJSONObject(key)
        if (existing != null) {
            if (!existing.has("username")) existing.put("username", username)
            if (!existing.has("ap")) existing.put("ap", 0L)
            if (!existing.has("achievements")) existing.put("achievements", JSONArray())
            return existing to false
        }
        val fresh = JSONObject()
            .put("username", username)
            .put("ap", 0L)
            .put("achievements", JSONArray())
            .put("updated_at", System.currentTimeMillis() / 1000L)
        levelsDb.put(key, fresh)
        return fresh to true
    }

    private fun hasAchievementLocked(entry: JSONObject, achId: String): Boolean {
        val arr = entry.optJSONArray("achievements") ?: return false
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            val id = when (item) {
                is JSONObject -> item.optString("id", "")
                is String -> item
                else -> ""
            }
            if (id == achId) return true
        }
        return false
    }

    private fun addAchievementLocked(
        entry: JSONObject,
        achId: String,
        apGain: Long,
        title: String,
        source: String
    ): Boolean {
        if (hasAchievementLocked(entry, achId)) return false
        val arr = entry.optJSONArray("achievements") ?: JSONArray().also { entry.put("achievements", it) }
        val nowSec = System.currentTimeMillis() / 1000L
        arr.put(
            JSONObject()
                .put("id", achId)
                .put("ap", apGain)
                .put("title", title)
                .put("source", source)
                .put("awarded_at", nowSec)
        )
        val newAp = (entry.optLong("ap", 0L).coerceAtLeast(0L) + apGain).coerceAtLeast(0L)
        entry.put("ap", newAp)
        entry.put("updated_at", nowSec)
        return true
    }

    /**
     * Safely seeds starter achievement milestones from playtime and economy activity.
     * Strictly additive and deduped per achievement ID — never wipes or reduces existing AP.
     */
    private fun seedStarterMilestonesLocked(
        entry: JSONObject,
        playtimeSecs: Long,
        balance: Long
    ): Boolean {
        var changed = false
        changed = addAchievementLocked(entry, "starter_welcome", 10L, "Freedom Pioneer", "seed") || changed
        if (playtimeSecs >= 600L) {
            changed = addAchievementLocked(entry, "playtime_10m", 15L, "First 10 Minutes", "playtime") || changed
        }
        if (playtimeSecs >= 3600L) {
            changed = addAchievementLocked(entry, "playtime_1h", 35L, "1 Hour Survivor", "playtime") || changed
        }
        if (playtimeSecs >= 18000L) {
            changed = addAchievementLocked(entry, "playtime_5h", 75L, "5 Hour Veteran", "playtime") || changed
        }
        if (playtimeSecs >= 86400L) {
            changed = addAchievementLocked(entry, "playtime_24h", 150L, "24 Hour Legend", "playtime") || changed
        }
        if (balance >= 1L) {
            changed = addAchievementLocked(entry, "eco_first_coin", 10L, "First Coin", "economy") || changed
        }
        if (balance >= 1000L) {
            changed = addAchievementLocked(entry, "eco_trader_1k", 25L, "Trader (1K)", "economy") || changed
        }
        if (balance >= 10000L) {
            changed = addAchievementLocked(entry, "eco_merchant_10k", 60L, "Merchant (10K)", "economy") || changed
        }
        if (balance >= 100000L) {
            changed = addAchievementLocked(entry, "eco_tycoon_100k", 120L, "Tycoon (100K)", "economy") || changed
        }
        return changed
    }

    private fun readBalancesSnapshot(): Map<String, Long> {
        val out = hashMapOf<String, Long>()
        val obj = try {
            synchronized(economyHub.sharedLock) {
                economyHub.readBalancesLocked()
            }
        } catch (_: Exception) {
            JSONObject()
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k.lowercase()] = obj.optLong(k, 0L)
        }
        return out
    }

    private fun readUsersSummaryMap(): Map<String, JSONObject> {
        val out = hashMapOf<String, JSONObject>()
        val arr = try {
            securityHub.getAllUsersSummarySnapshot()
        } catch (_: Exception) {
            JSONArray()
        }
        for (i in 0 until arr.length()) {
            val u = arr.optJSONObject(i) ?: continue
            val name = u.optString("username", "").trim()
            if (name.isEmpty()) continue
            out[name.lowercase()] = u
        }
        return out
    }

    private fun collectMergedPlayers(): LinkedHashMap<String, JSONObject> {
        val merged = linkedMapOf<String, JSONObject>()
        val liveList = try { onOnlinePlayers() } catch (_: Exception) { emptyList() }
        for (p in liveList) {
            val name = p.optString("username", p.optString("name", "")).trim()
            if (name.isEmpty()) continue
            val key = name.lowercase()
            merged[key] = JSONObject()
                .put("username", name)
                .put("team", p.optString("team", ""))
                .put("ping_ms", p.optInt("ping_ms", 0))
                .put("dimension", normalizeDimension(p.optString("dimension", "overworld")))
                .put("online", p.optBoolean("online", true))
        }

        val secOnline = try { securityHub.getOnlineUsersSnapshot() } catch (_: Exception) { JSONArray() }
        for (i in 0 until secOnline.length()) {
            val u = secOnline.optJSONObject(i) ?: continue
            val name = u.optString("username", "").trim()
            if (name.isEmpty()) continue
            val key = name.lowercase()
            val existing = merged[key]
            if (existing == null) {
                merged[key] = JSONObject()
                    .put("username", name)
                    .put("team", u.optString("team", ""))
                    .put("ping_ms", u.optInt("ping_ms", 0))
                    .put("dimension", normalizeDimension(u.optString("dimension", "overworld")))
                    .put("online", true)
            } else {
                if (existing.optString("team").isEmpty() && u.optString("team").isNotEmpty()) {
                    existing.put("team", u.optString("team"))
                }
                if (existing.optInt("ping_ms", 0) == 0 && u.optInt("ping_ms", 0) > 0) {
                    existing.put("ping_ms", u.optInt("ping_ms"))
                }
                val dim = u.optString("dimension", "")
                if (dim.isNotEmpty()) existing.put("dimension", normalizeDimension(dim))
                existing.put("online", true)
            }
        }

        // Merge recently active map-position reporters (auto-purged after 30s).
        val nowMs = System.currentTimeMillis()
        purgeExpiredPositions(nowMs)
        for ((key, pos) in playerPositions) {
            val existing = merged[key]
            if (existing == null) {
                merged[key] = JSONObject()
                    .put("username", pos.username)
                    .put("team", "")
                    .put("ping_ms", 0)
                    .put("dimension", pos.dimension)
                    .put("online", true)
            } else {
                existing.put("dimension", pos.dimension)
            }
        }
        return merged
    }

    private fun achievementIdsArray(entry: JSONObject): JSONArray {
        val ids = JSONArray()
        val arr = entry.optJSONArray("achievements") ?: return ids
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            val id = when (item) {
                is JSONObject -> item.optString("id", "")
                is String -> item
                else -> ""
            }
            if (id.isNotEmpty()) ids.put(id)
        }
        return ids
    }

    private fun awardAchievementInternal(body: JSONObject): HttpResult {
        val username = body.optString("username", "").trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")

        val achId = body.optString("id", body.optString("achievement_id", "")).trim()
        if (!ACHIEVEMENT_ID_REGEX.matches(achId)) return bad("Invalid achievement id")

        val apGain = body.optLong("ap", 0L)
        if (apGain !in 1L..MAX_AWARD_AP) return bad("ap must be between 1 and $MAX_AWARD_AP")

        val title = body.optString("title", achId).trim().take(80).ifEmpty { achId }
        val source = body.optString("source", "manual").trim().take(32).ifEmpty { "manual" }

        val playtimeSecs = readUsersSummaryMap()[username.lowercase()]
            ?.optLong("playtime_total_secs", 0L) ?: 0L
        val balance = readBalancesSnapshot()[username.lowercase()] ?: 0L

        val resp = JSONObject()
        synchronized(levelsLock) {
            ensureLevelsLoadedLocked()
            val (entry, created) = getOrCreateLevelEntryLocked(username)
            val seeded = seedStarterMilestonesLocked(entry, playtimeSecs, balance)
            val prevAp = entry.optLong("ap", 0L).coerceAtLeast(0L)
            val prevLevel = levelForAp(prevAp)
            val awarded = addAchievementLocked(entry, achId, apGain, title, source)
            val newAp = entry.optLong("ap", 0L).coerceAtLeast(0L)
            val newLevel = levelForAp(newAp)
            if (created || seeded || awarded) saveLevelsDbLocked()

            resp.put("ok", true)
                .put("awarded", awarded)
                .put("duplicate", !awarded)
                .put("username", entry.optString("username", username))
                .put("achievement_id", achId)
                .put("previous_level", prevLevel)
                .put("level", newLevel)
                .put("leveled_up", awarded && newLevel > prevLevel)
                .put("ap", newAp)
                .put("next_level_ap", nextLevelAp(newLevel))
                .put("achievements", achievementIdsArray(entry))
        }
        return ok(resp)
    }

    private fun handleProfile(rawUsername: String): HttpResult {
        val username = rawUsername.trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")
        val key = username.lowercase()

        val onlineInfo = collectMergedPlayers()[key]
        val secInfo = readUsersSummaryMap()[key]
        val balance = readBalancesSnapshot()[key] ?: 0L
        val playtimeSecs = secInfo?.optLong("playtime_total_secs", 0L) ?: 0L
        val team = onlineInfo?.optString("team", "")?.ifEmpty {
            secInfo?.optString("team", "").orEmpty()
        } ?: secInfo?.optString("team", "").orEmpty()
        val pingMs = onlineInfo?.optInt("ping_ms", 0)?.takeIf { it > 0 }
            ?: secInfo?.optInt("ping_ms", 0) ?: 0
        val dimension = normalizeDimension(
            onlineInfo?.optString("dimension", "")?.ifEmpty {
                secInfo?.optString("dimension", "overworld").orEmpty()
            } ?: secInfo?.optString("dimension", "overworld").orEmpty()
        )
        val online = onlineInfo?.optBoolean("online", false)
            ?: secInfo?.optBoolean("online", false) ?: false

        val ap: Long
        val level: Int
        val achievements: JSONArray
        val displayName: String
        synchronized(levelsLock) {
            ensureLevelsLoadedLocked()
            val stored = levelsDb.optJSONObject(key)
            val snapshot = if (stored != null) {
                JSONObject(stored.toString())
            } else {
                JSONObject()
                    .put("username", username)
                    .put("ap", 0L)
                    .put("achievements", JSONArray())
                    .put("updated_at", System.currentTimeMillis() / 1000L)
            }
            if (!snapshot.has("username")) snapshot.put("username", username)
            if (!snapshot.has("ap")) snapshot.put("ap", 0L)
            if (!snapshot.has("achievements")) snapshot.put("achievements", JSONArray())
            seedStarterMilestonesLocked(snapshot, playtimeSecs, balance)
            displayName = snapshot.optString("username", username)
            ap = snapshot.optLong("ap", 0L).coerceAtLeast(0L)
            level = levelForAp(ap)
            achievements = achievementIdsArray(snapshot)
        }

        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", displayName)
                .put("level", level)
                .put("ap", ap)
                .put("next_level_ap", nextLevelAp(level))
                .put("achievements", achievements)
                .put("balance", balance)
                .put("team", team)
                .put("ping_ms", pingMs)
                .put("dimension", dimension)
                .put("online", online)
                .put("playtime_secs", playtimeSecs)
        )
    }

    private fun handleProfiles(includeAll: Boolean): HttpResult {
        val onlinePlayers = collectMergedPlayers()
        val usersSummary = readUsersSummaryMap()
        val balances = readBalancesSnapshot()

        val targetKeys = linkedSetOf<String>()
        targetKeys.addAll(onlinePlayers.keys)

        val profilesArr = JSONArray()
        val profilesMap = JSONObject()

        synchronized(levelsLock) {
            ensureLevelsLoadedLocked()
            if (includeAll) {
                val lvKeys = levelsDb.keys()
                while (lvKeys.hasNext() && targetKeys.size < MAX_PROFILES_LIST) targetKeys.add(lvKeys.next())
                for (uk in usersSummary.keys) {
                    if (targetKeys.size >= MAX_PROFILES_LIST) break
                    targetKeys.add(uk)
                }
            }

            for (key in targetKeys) {
                if (profilesArr.length() >= MAX_PROFILES_LIST) break
                val onlineInfo = onlinePlayers[key]
                val secInfo = usersSummary[key]
                val existingEntry = levelsDb.optJSONObject(key)
                val displayName = onlineInfo?.optString("username", "")?.ifEmpty { null }
                    ?: secInfo?.optString("username", "")?.ifEmpty { null }
                    ?: existingEntry?.optString("username", key)
                    ?: key
                if (!PLAYER_REGEX.matches(displayName)) continue

                val balance = balances[key] ?: 0L
                val playtimeSecs = secInfo?.optLong("playtime_total_secs", 0L) ?: 0L
                val snapshot = if (existingEntry != null) {
                    JSONObject(existingEntry.toString())
                } else {
                    JSONObject()
                        .put("username", displayName)
                        .put("ap", 0L)
                        .put("achievements", JSONArray())
                        .put("updated_at", System.currentTimeMillis() / 1000L)
                }
                if (!snapshot.has("username")) snapshot.put("username", displayName)
                if (!snapshot.has("ap")) snapshot.put("ap", 0L)
                if (!snapshot.has("achievements")) snapshot.put("achievements", JSONArray())
                seedStarterMilestonesLocked(snapshot, playtimeSecs, balance)

                val ap = snapshot.optLong("ap", 0L).coerceAtLeast(0L)
                val level = levelForAp(ap)
                val team = onlineInfo?.optString("team", "")?.ifEmpty {
                    secInfo?.optString("team", "").orEmpty()
                } ?: secInfo?.optString("team", "").orEmpty()
                val pingMs = onlineInfo?.optInt("ping_ms", 0)?.takeIf { it > 0 }
                    ?: secInfo?.optInt("ping_ms", 0) ?: 0
                val dimension = normalizeDimension(
                    onlineInfo?.optString("dimension", "")?.ifEmpty {
                        secInfo?.optString("dimension", "overworld").orEmpty()
                    } ?: secInfo?.optString("dimension", "overworld").orEmpty()
                )
                val online = onlineInfo?.optBoolean("online", false) ?: false

                val item = JSONObject()
                    .put("username", snapshot.optString("username", displayName))
                    .put("level", level)
                    .put("ap", ap)
                    .put("next_level_ap", nextLevelAp(level))
                    .put("balance", balance)
                    .put("team", team)
                    .put("ping_ms", pingMs)
                    .put("dimension", dimension)
                    .put("online", online)

                profilesArr.put(item)
                profilesMap.put(key, item)
            }
        }

        return ok(
            JSONObject()
                .put("ok", true)
                .put("count", profilesArr.length())
                .put("profiles", profilesArr)
                .put("profiles_map", profilesMap)
        )
    }

    // -------------------------------------------------------------------------
    // 3. Lightweight Live Satellite Map State (in-memory, 30s TTL)
    // -------------------------------------------------------------------------

    private fun purgeExpiredPositions(nowMs: Long) {
        val cutoff = nowMs - MAP_POS_TTL_MS
        val it = playerPositions.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.updatedAtMs < cutoff) it.remove()
        }
        if (playerPositions.size > MAX_TRACKED_POSITIONS) {
            val oldest = playerPositions.entries
                .sortedBy { it.value.updatedAtMs }
                .take(playerPositions.size - MAX_TRACKED_POSITIONS)
            for (e in oldest) playerPositions.remove(e.key)
        }
    }

    private fun handleMapPos(body: JSONObject, headers: Map<String, String>, query: String): HttpResult {
        val username = body.optString("username", "").trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")

        val token = extractSessionToken(headers, body, query)
        val deviceHash = extractDeviceHash(body, query)
        verifyOptionalToken(username, deviceHash, token)?.let { return it }

        if (!body.has("x") || !body.has("y") || !body.has("z")) {
            return bad("x, y and z are required")
        }
        val x = body.optDouble("x", Double.NaN)
        val y = body.optDouble("y", Double.NaN)
        val z = body.optDouble("z", Double.NaN)
        val yaw = body.optDouble("yaw", 0.0)
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !yaw.isFinite()) {
            return bad("Coordinates must be finite numbers")
        }
        val clampedX = x.coerceIn(-30_000_000.0, 30_000_000.0)
        val clampedY = y.coerceIn(-128.0, 1024.0)
        val clampedZ = z.coerceIn(-30_000_000.0, 30_000_000.0)
        val normYaw = ((yaw % 360.0) + 360.0) % 360.0
        val dimension = normalizeDimension(body.optString("dimension", "overworld"))
        val nowMs = System.currentTimeMillis()

        purgeExpiredPositions(nowMs)
        playerPositions[username.lowercase()] = PlayerPos(
            username = username,
            x = clampedX,
            y = clampedY,
            z = clampedZ,
            yaw = normYaw,
            dimension = dimension,
            updatedAtMs = nowMs
        )

        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", username)
                .put("x", clampedX)
                .put("y", clampedY)
                .put("z", clampedZ)
                .put("yaw", normYaw)
                .put("dimension", dimension)
                .put("updated_at", nowMs / 1000L)
        )
    }

    private fun readCachedMapAssets(): Pair<JSONObject, JSONObject?> {
        val dir = dataDir() ?: return defaultMapConfig() to null
        synchronized(mapCacheLock) {
            val cfgFile = File(dir, "map_config.json")
            if (cfgFile.exists() && cfgFile.isFile && cfgFile.length() <= MAX_MAP_CONFIG_BYTES) {
                val mtime = cfgFile.lastModified()
                if (mtime != cachedMapConfigMtime) {
                    val parsed = safeJsonRead(cfgFile)
                    if (parsed != null) {
                        cachedMapConfig = parsed
                        cachedMapConfigMtime = mtime
                    }
                }
            } else if (cachedMapConfigMtime != -1L) {
                cachedMapConfig = defaultMapConfig()
                cachedMapConfigMtime = -1L
            }

            val gridFile = File(dir, "map_grid.json")
            if (gridFile.exists() && gridFile.isFile && gridFile.length() <= MAX_MAP_GRID_BYTES) {
                val mtime = gridFile.lastModified()
                if (mtime != cachedMapGridMtime) {
                    cachedMapGrid = safeJsonRead(gridFile)
                    cachedMapGridMtime = mtime
                }
            } else {
                cachedMapGrid = null
                cachedMapGridMtime = -1L
            }

            return cachedMapConfig to cachedMapGrid
        }
    }

    private fun ensureMapPrivacyLoadedLocked() {
        val dir = dataDir() ?: return
        if (loadedPrivacyDir != null && loadedPrivacyDir == dir) return
        loadedPrivacyDir = dir
        dir.mkdirs()
        val f = File(dir, "map_privacy.json")
        mapPrivacyDb = if (f.exists() && f.isFile) (safeJsonRead(f) ?: JSONObject()) else JSONObject()
    }

    private fun saveMapPrivacyLocked() {
        val dir = dataDir() ?: return
        try {
            writeTextAtomic(File(dir, "map_privacy.json"), mapPrivacyDb.toString())
        } catch (_: Exception) {}
    }

    private fun privacyFor(username: String, fallbackTeam: String = ""): Pair<Boolean, String> {
        val key = username.lowercase()
        synchronized(mapPrivacyLock) {
            ensureMapPrivacyLoadedLocked()
            val entry = mapPrivacyDb.optJSONObject(key)
            val show = entry?.optBoolean("show_location", true) ?: true
            val team = entry?.optString("team", fallbackTeam)?.trim().orEmpty().ifEmpty { fallbackTeam.trim() }
            return show to team
        }
    }

    private fun handleMapPrivacy(body: JSONObject, headers: Map<String, String>, query: String): HttpResult {
        val username = body.optString("username", "").trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")
        val token = extractSessionToken(headers, body, query)
        val deviceHash = extractDeviceHash(body, query)
        verifyOptionalToken(username, deviceHash, token)?.let { return it }

        val showLocation = if (body.has("show_location")) body.optBoolean("show_location", true) else true
        val team = body.optString("team", "").trim().take(32)
        val nowSec = System.currentTimeMillis() / 1000L
        synchronized(mapPrivacyLock) {
            ensureMapPrivacyLoadedLocked()
            mapPrivacyDb.put(
                username.lowercase(),
                JSONObject()
                    .put("username", username)
                    .put("show_location", showLocation)
                    .put("team", team)
                    .put("updated_at", nowSec)
            )
            saveMapPrivacyLocked()
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", username)
                .put("show_location", showLocation)
                .put("team", team)
        )
    }

    private fun filterPlayersForViewer(
        viewerRaw: String,
        viewerTeamRaw: String,
        onlinePlayers: Map<String, JSONObject>
    ): JSONArray {
        val viewerKey = viewerRaw.trim().lowercase()
        val storedViewerTeam = if (viewerKey.isNotEmpty()) privacyFor(viewerKey).second else ""
        val viewerTeam = viewerTeamRaw.trim().ifEmpty { storedViewerTeam }
        val playersArr = JSONArray()
        val seenKeys = hashSetOf<String>()

        fun visibleToViewer(key: String, targetTeam: String): Boolean {
            if (viewerKey.isNotEmpty() && key == viewerKey) return true
            val (show, savedTeam) = privacyFor(key, targetTeam)
            if (show) return true
            val effTeam = savedTeam.ifEmpty { targetTeam.trim() }
            return viewerTeam.isNotEmpty() && effTeam.isNotEmpty() && effTeam.equals(viewerTeam, ignoreCase = true)
        }

        for ((key, pos) in playerPositions) {
            seenKeys.add(key)
            val meta = onlinePlayers[key]
            val targetTeam = meta?.optString("team", "").orEmpty()
            if (!visibleToViewer(key, targetTeam)) continue
            val (show, savedTeam) = privacyFor(key, targetTeam)
            playersArr.put(
                JSONObject()
                    .put("username", pos.username)
                    .put("x", pos.x)
                    .put("y", pos.y)
                    .put("z", pos.z)
                    .put("yaw", pos.yaw)
                    .put("dimension", pos.dimension)
                    .put("team", savedTeam)
                    .put("show_location", show)
                    .put("has_pos", true)
                    .put("updated_at", pos.updatedAtMs / 1000L)
            )
        }

        for ((key, meta) in onlinePlayers) {
            if (key in seenKeys) continue
            val targetTeam = meta.optString("team", "")
            if (!visibleToViewer(key, targetTeam)) continue
            val (show, savedTeam) = privacyFor(key, targetTeam)
            playersArr.put(
                JSONObject()
                    .put("username", meta.optString("username", key))
                    .put("dimension", normalizeDimension(meta.optString("dimension", "overworld")))
                    .put("team", savedTeam)
                    .put("show_location", show)
                    .put("has_pos", false)
            )
        }
        return playersArr
    }

    private fun handleMapPlayers(query: String): HttpResult {
        val nowMs = System.currentTimeMillis()
        purgeExpiredPositions(nowMs)
        val viewer = queryParam(query, "viewer").trim()
        val team = queryParam(query, "team").trim()
        val onlinePlayers = collectMergedPlayers()
        val playersArr = filterPlayersForViewer(viewer, team, onlinePlayers)
        val (selfShow, selfTeam) = if (viewer.isNotEmpty()) privacyFor(viewer, team) else (true to team)
        return ok(
            JSONObject()
                .put("ok", true)
                .put("viewer", viewer)
                .put("show_location", selfShow)
                .put("team", selfTeam)
                .put("players", playersArr)
        )
    }

    private fun handleMapState(query: String = ""): HttpResult {
        val nowMs = System.currentTimeMillis()
        purgeExpiredPositions(nowMs)
        val viewer = queryParam(query, "viewer").trim()
        val team = queryParam(query, "team").trim()
        val onlinePlayers = collectMergedPlayers()
        val playersArr = filterPlayersForViewer(viewer, team, onlinePlayers)
        val (selfShow, selfTeam) = if (viewer.isNotEmpty()) privacyFor(viewer, team) else (true to team)

        val (cfg, grid) = readCachedMapAssets()
        val spawn = cfg.optJSONObject("spawn") ?: JSONObject().put("x", 0).put("y", 64).put("z", 0)
        val landmarks = cfg.optJSONArray("landmarks") ?: JSONArray()
        val tilesVersion = cfg.optString("tiles_version", "1")

        val resp = JSONObject()
            .put("ok", true)
            .put("players", playersArr)
            .put("show_location", selfShow)
            .put("team", selfTeam)
            .put("spawn", JSONObject().put("x", spawn.optDouble("x", 0.0)).put("y", spawn.optDouble("y", 64.0)).put("z", spawn.optDouble("z", 0.0)))
            .put("tiles_version", tilesVersion)
            .put("landmarks", landmarks)
        if (grid != null) resp.put("grid", grid)
        return ok(resp)
    }

    // -------------------------------------------------------------------------
    // 4. Manual Event & Auto-Mod System (`events_config.json`, STRICTLY OFF)
    // -------------------------------------------------------------------------

    private fun ensureEventsLoadedLocked() {
        val dir = dataDir() ?: return
        if (loadedEventsDir != null && loadedEventsDir == dir) return
        loadedEventsDir = dir
        dir.mkdirs()
        val f = File(dir, "events_config.json")
        if (f.exists() && f.isFile) {
            val parsed = safeJsonRead(f)
            if (parsed != null) {
                eventsConfig = sanitizeEventConfig(parsed)
                return
            }
        }
        // Strictly OFF by default; create file only if missing.
        eventsConfig = defaultEventConfig()
        if (!f.exists()) saveEventsLocked()
    }

    private fun saveEventsLocked() {
        val dir = dataDir() ?: return
        try {
            writeTextAtomic(File(dir, "events_config.json"), eventsConfig.toString(2) + "\n")
        } catch (_: Exception) {
        }
    }

    private fun sanitizeEventConfig(raw: JSONObject): JSONObject {
        val kindRaw = raw.optString("kind", "resourcepack").trim().lowercase()
        val kind = if (kindRaw == "hmod") "hmod" else "resourcepack"
        return JSONObject()
            .put("active", raw.optBoolean("active", false))
            .put("id", raw.optString("id", "").trim())
            .put("title", raw.optString("title", "").trim())
            .put("description", raw.optString("description", "").trim())
            .put("kind", kind)
            .put("pack_url", raw.optString("pack_url", "").trim())
            .put("pack_sha256", raw.optString("pack_sha256", "").trim().lowercase())
            .put("updated_at", raw.optLong("updated_at", 0L))
    }

    private fun isValidHttpsUrl(url: String): Boolean {
        if (url.length > 512 || url.any { it.isWhitespace() }) return false
        if (!url.startsWith("https://", ignoreCase = true)) return false
        return try {
            val uri = URI(url)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    private fun handleEventActive(): HttpResult {
        synchronized(eventsLock) {
            ensureEventsLoadedLocked()
            val active = eventsConfig.optBoolean("active", false)
            if (!active) {
                return HttpResult("200 OK", """{"ok":true,"active":false}""")
            }
            return ok(
                JSONObject()
                    .put("ok", true)
                    .put("active", true)
                    .put("id", eventsConfig.optString("id", ""))
                    .put("title", eventsConfig.optString("title", ""))
                    .put("description", eventsConfig.optString("description", ""))
                    .put("kind", eventsConfig.optString("kind", "resourcepack"))
                    .put("pack_url", eventsConfig.optString("pack_url", ""))
                    .put("pack_sha256", eventsConfig.optString("pack_sha256", ""))
                    .put("updated_at", eventsConfig.optLong("updated_at", 0L))
            )
        }
    }

    private fun handleAdminEventStatus(): HttpResult {
        synchronized(eventsLock) {
            ensureEventsLoadedLocked()
            return ok(JSONObject().put("ok", true).put("event", JSONObject(eventsConfig.toString())))
        }
    }

    private fun handleAdminEventPublish(body: JSONObject): HttpResult {
        val id = body.optString("id", "").trim()
        if (!EVENT_ID_REGEX.matches(id)) return bad("Invalid event id")

        val title = body.optString("title", "").trim()
        if (title.isEmpty() || title.length > 120) return bad("title must be 1..120 characters")

        val description = body.optString("description", "").trim().take(500)
        val kind = body.optString("kind", "resourcepack").trim().lowercase()
        if (kind != "hmod" && kind != "resourcepack") {
            return bad("kind must be \"hmod\" or \"resourcepack\"")
        }

        val packUrl = body.optString("pack_url", "").trim()
        val packSha = body.optString("pack_sha256", "").trim().lowercase()
        if (packUrl.isNotEmpty()) {
            if (!isValidHttpsUrl(packUrl)) return bad("pack_url must be a valid HTTPS URL")
            if (!SHA256_REGEX.matches(packSha)) return bad("pack_sha256 must be 64 lowercase hex chars when pack_url is set")
        } else if (packSha.isNotEmpty() && !SHA256_REGEX.matches(packSha)) {
            return bad("pack_sha256 must be 64 lowercase hex chars")
        }

        val nowSec = System.currentTimeMillis() / 1000L
        val saved = JSONObject()
            .put("active", false) // ALWAYS stays OFF until admin explicitly toggles ON
            .put("id", id)
            .put("title", title)
            .put("description", description)
            .put("kind", kind)
            .put("pack_url", packUrl)
            .put("pack_sha256", packSha)
            .put("updated_at", nowSec)

        synchronized(eventsLock) {
            ensureEventsLoadedLocked()
            eventsConfig = saved
            saveEventsLocked()
        }

        return ok(
            JSONObject()
                .put("ok", true)
                .put("event", JSONObject(saved.toString()))
                .put("message", "Event published (OFF until explicitly enabled)")
        )
    }

    private fun handleAdminEventToggle(body: JSONObject): HttpResult {
        if (!body.has("active")) return bad("Boolean field \"active\" is required")
        val targetActive = body.optBoolean("active", false)
        val nowSec = System.currentTimeMillis() / 1000L

        synchronized(eventsLock) {
            ensureEventsLoadedLocked()
            if (targetActive && eventsConfig.optString("id", "").isBlank()) {
                return bad("Cannot enable event before publishing metadata")
            }
            eventsConfig.put("active", targetActive)
            eventsConfig.put("updated_at", nowSec)
            saveEventsLocked()
            return ok(
                JSONObject()
                    .put("ok", true)
                    .put("active", targetActive)
                    .put("event", JSONObject(eventsConfig.toString()))
            )
        }
    }

    // -------------------------------------------------------------------------
    // 5. Zero-Typing 1-Tap TPA Queue (in-memory, 60s TTL, console /tp on accept)
    // -------------------------------------------------------------------------

    private fun purgeExpiredTpa(nowMs: Long) {
        tpaRequests.entries.removeIf { it.value.expiresAtMs <= nowMs }
        if (tpaRequests.size > 64) {
            val oldest = tpaRequests.entries.sortedBy { it.value.createdAtMs }.take(tpaRequests.size - 64)
            for (e in oldest) tpaRequests.remove(e.key)
        }
    }

    private fun handleTpaSend(body: JSONObject, headers: Map<String, String>, query: String): HttpResult {
        if (!isTpaEnabled()) return err("403 Forbidden", "TPA is currently disabled")
        val requester = body.optString("requester", "").ifEmpty { body.optString("username", "") }.trim()
        val target = body.optString("target", "").trim()
        val mode = if (body.optString("mode", "tpa").equals("tpahere", ignoreCase = true)) "tpahere" else "tpa"
        if (!PLAYER_REGEX.matches(requester) || !PLAYER_REGEX.matches(target)) {
            return bad("Invalid username")
        }
        if (requester.equals(target, ignoreCase = true)) {
            return bad("Cannot send TPA to yourself")
        }
        verifyOptionalToken(requester, extractDeviceHash(body, query), extractSessionToken(headers, body, query))?.let { return it }
        val nowMs = System.currentTimeMillis()
        val id = "tpa_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val req = TpaRequest(
            id = id,
            requester = requester,
            target = target,
            mode = mode,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + 60_000L
        )
        synchronized(tpaLock) {
            purgeExpiredTpa(nowMs)
            // Dedupe existing active request from same requester to same target
            tpaRequests.entries.removeIf {
                it.value.requester.equals(requester, ignoreCase = true) &&
                    it.value.target.equals(target, ignoreCase = true)
            }
            tpaRequests[id] = req
        }
        val label = if (mode == "tpahere") "TPAHere" else "TPA"
        return ok(
            JSONObject()
                .put("ok", true)
                .put("tpa_id", id)
                .put("mode", mode)
                .put("expires_at", req.expiresAtMs / 1000L)
                .put("message", "$label sent to $target!")
        )
    }

    private fun handleTpaInbox(usernameRaw: String): HttpResult {
        val username = usernameRaw.trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")
        val nowMs = System.currentTimeMillis()
        val incoming = JSONArray()
        synchronized(tpaLock) {
            purgeExpiredTpa(nowMs)
            for (req in tpaRequests.values.sortedByDescending { it.createdAtMs }) {
                if (req.target.equals(username, ignoreCase = true)) {
                    incoming.put(
                        JSONObject()
                            .put("tpa_id", req.id)
                            .put("requester", req.requester)
                            .put("target", req.target)
                            .put("mode", req.mode)
                            .put("expires_in_secs", ((req.expiresAtMs - nowMs) / 1000L).coerceAtLeast(0L))
                    )
                }
            }
        }
        return ok(JSONObject().put("ok", true).put("incoming", incoming))
    }

    private fun handleTpaRespond(body: JSONObject, headers: Map<String, String>, query: String): HttpResult {
        if (!isTpaEnabled()) return err("403 Forbidden", "TPA is currently disabled")
        val tpaId = body.optString("tpa_id", "").trim()
        val username = body.optString("username", "").trim()
        val action = body.optString("action", "").trim().lowercase()
        if (tpaId.isEmpty() || !PLAYER_REGEX.matches(username)) {
            return bad("Missing tpa_id or username")
        }
        if (action != "accept" && action != "deny") {
            return bad("Invalid action")
        }
        verifyOptionalToken(username, extractDeviceHash(body, query), extractSessionToken(headers, body, query))?.let { return it }
        val nowMs = System.currentTimeMillis()
        val req = synchronized(tpaLock) {
            purgeExpiredTpa(nowMs)
            val existing = tpaRequests[tpaId] ?: return err("404 Not Found", "TPA request expired or not found")
            if (!existing.target.equals(username, ignoreCase = true)) {
                return err("403 Forbidden", "Not the target of this TPA")
            }
            tpaRequests.remove(tpaId) ?: return err("404 Not Found", "TPA request already handled")
        }
        if (action == "deny") {
            return ok(JSONObject().put("ok", true).put("action", "deny").put("message", "TPA declined."))
        }
        val fromPlayer = if (req.mode == "tpahere") req.target else req.requester
        val toPlayer = if (req.mode == "tpahere") req.requester else req.target
        if (!PLAYER_REGEX.matches(fromPlayer) || !PLAYER_REGEX.matches(toPlayer)) {
            return bad("Invalid player name")
        }
        val executed = onRunCommand("tp $fromPlayer $toPlayer")
        if (!executed) {
            return err("503 Service Unavailable", "Could not execute teleport command")
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("action", "accept")
                .put("teleported", fromPlayer)
                .put("destination", toPlayer)
                .put("message", "Teleported $fromPlayer to $toPlayer!")
        )
    }

    companion object {
        val PLAYER_REGEX = Regex("^[A-Za-z0-9_.]{1,32}$")
        private val SKIN_ID_REGEX = Regex("^[A-Za-z0-9_.-]{1,64}$")
        private val MODEL_ID_REGEX = Regex("^[A-Za-z0-9_.-]{1,48}$")
        private val ACHIEVEMENT_ID_REGEX = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        private val EVENT_ID_REGEX = Regex("^[A-Za-z0-9_.-]{1,64}$")
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        private val PNG_HEADER = byteArrayOf(
            0x89.toByte(),
            0x50.toByte(),
            0x4E.toByte(),
            0x47.toByte(),
            0x0D.toByte(),
            0x0A.toByte(),
            0x1A.toByte(),
            0x0A.toByte()
        )
        const val MAX_SKIN_BYTES = 65_536
        private const val MAX_SKIN_B64_CHARS = 90_000
        private const val MAX_AWARD_AP = 5_000L
        private const val MAX_PROFILES_LIST = 100
        private const val MAP_POS_TTL_MS = 30_000L
        private const val MAX_TRACKED_POSITIONS = 512
        private const val MAX_MAP_CONFIG_BYTES = 65_536L
        private const val MAX_MAP_GRID_BYTES = 262_144L

        fun levelForAp(ap: Long): Int =
            (1 + floor(sqrt(ap.coerceAtLeast(0L) / 25.0)).toInt()).coerceIn(1, 100)

        fun nextLevelAp(level: Int): Long {
            val lv = level.coerceIn(1, 100)
            val next = if (lv >= 100) 99L else lv.toLong()
            return next * next * 25L
        }

        private fun defaultMapConfig(): JSONObject = JSONObject()
            .put("spawn", JSONObject().put("x", 0).put("y", 64).put("z", 0))
            .put("tiles_version", "1")
            .put("landmarks", JSONArray())

        private fun defaultEventConfig(): JSONObject = JSONObject()
            .put("active", false)
            .put("id", "")
            .put("title", "")
            .put("description", "")
            .put("kind", "resourcepack")
            .put("pack_url", "")
            .put("pack_sha256", "")
            .put("updated_at", 0L)
    }
}
