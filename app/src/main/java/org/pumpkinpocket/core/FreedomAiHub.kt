package org.pumpkinpocket.core

import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder

/**
 * Admin AI configuration hub (`/api/admin/ai`), served ONLY on LAN `:8088`
 * behind owner/admin auth. Reads/writes `<serverDir>/data/ai_agents.json`
 * atomically with `0600` permissions and `u0_a233` ownership. Hot-reload is
 * handled by `pumpkin-voice-relay` (polls the file every ~3s).
 *
 * Security: Raw API keys are NEVER returned by GET endpoints or logged.
 * Keys are masked for display (`AIza••••7x2Q`) and modified via server-side
 * slot + `add_api_keys` / `remove_key_indices` / `clear_keys`.
 */
class FreedomAiHub(
    private val serverDirProvider: () -> File?,
    private val onRunCommand: (String) -> Boolean = { false }
) {
    private val lock = Any()

    companion object {
        private const val MASK_BULLETS = "••••"
        private const val APP_UID = 10233
        private val ALLOWED_MODES = setOf("live_audio", "text_only")
        private val ALLOWED_VENDORS = setOf("gemini", "openai", "openai_compatible")
        private val ALLOWED_RANGES = setOf("whisper", "normal", "shout")
        private val FORBIDDEN_KEY_SUBSTRS = listOf("tts", "whisper")
        private val ENV_NAME_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")
        private val SECRET_SCRUB_REGEX = Regex("(AIza[A-Za-z0-9_-]{8,}|AQ\\.[A-Za-z0-9_-]{8,}|sk-[A-Za-z0-9_-]{8,})")
        private const val VERTEX_AQ_WARNING = "Google AI Studio AQ.* key detected — valid on generativelanguage.googleapis.com v1beta. Recommended: gemini-2.5-flash-native-audio-latest (live) & gemini-3.5-flash-lite (text; gemini-2.5-flash is 404 for new users)."
        const val DEFAULT_GEMINI_LIVE_MODEL = "gemini-2.5-flash-native-audio-latest"
        private const val DEFAULT_GEMINI_TEXT_MODEL = "gemini-3.5-flash-lite"
        private const val DEFAULT_OPENAI_TEXT_MODEL = "gpt-4o-mini"

        fun isVertexAqKey(raw: String): Boolean = raw.trim().startsWith("AQ.")

        fun redactSecrets(text: String, extraSecrets: Collection<String> = emptyList()): String {
            var out = text
            for (s in extraSecrets) {
                val t = s.trim()
                if (t.length >= 6) out = out.replace(t, "<redacted>")
            }
            out = out.replace(Regex("([?&]key=)[^&\\s\"']+"), "$1<redacted>")
            out = out.replace(SECRET_SCRUB_REGEX, "<redacted>")
            return out
        }

        fun maskKey(raw: String): String {
            val k = raw.trim()
            if (k.isEmpty()) return ""
            return if (k.length <= 8) {
                MASK_BULLETS
            } else {
                "${k.take(4)}$MASK_BULLETS${k.takeLast(4)}"
            }
        }

        fun redactWsUrl(url: String): String {
            val q = url.indexOf('?')
            return if (q >= 0) "${url.substring(0, q)}?<redacted>" else url
        }

        private fun stripForbiddenKeys(obj: JSONObject) {
            val toRemove = mutableListOf<String>()
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val kl = k.lowercase()
                if (FORBIDDEN_KEY_SUBSTRS.any { kl.contains(it) }) {
                    toRemove.add(k)
                }
            }
            for (k in toRemove) obj.remove(k)
        }
    }

    private fun dataDir(): File? {
        val base = serverDirProvider() ?: return null
        val dir = File(base, "data")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun configFile(): File? = dataDir()?.let { File(it, "ai_agents.json") }
    private fun legacyFile(): File? = dataDir()?.let { File(it, "npc_ai.json") }
    private fun statusFile(): File? = dataDir()?.let { File(it, "ai_status.json") }

    private fun appUid(): Int = APP_UID

    private fun writeSecretAtomic(dst: File, text: String) {
        dst.parentFile?.mkdirs()
        val uid = try {
            if (dst.exists()) Os.stat(dst.absolutePath).st_uid.let { if (it == 0) appUid() else it } else appUid()
        } catch (_: Throwable) { appUid() }
        val gid = try {
            if (dst.exists()) Os.stat(dst.absolutePath).st_gid.let { if (it == 0) appUid() else it } else appUid()
        } catch (_: Throwable) { appUid() }
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        try {
            FileOutputStream(tmp, false).use { fos ->
                try { Os.chmod(tmp.absolutePath, 384) } catch (_: Throwable) {} // 0600 before write
                fos.write(text.toByteArray(Charsets.UTF_8))
                fos.flush()
                try { fos.fd.sync() } catch (_: Throwable) {}
            }
            try { Os.chmod(tmp.absolutePath, 384) } catch (_: Throwable) {} // 0600
            try { Os.chown(tmp.absolutePath, uid, gid) } catch (_: Throwable) {}
            if (!tmp.renameTo(dst)) {
                FileOutputStream(dst, false).use { fos ->
                    try { Os.chmod(dst.absolutePath, 384) } catch (_: Throwable) {}
                    fos.write(text.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    try { fos.fd.sync() } catch (_: Throwable) {}
                }
                tmp.delete()
                try { Os.chmod(dst.absolutePath, 384) } catch (_: Throwable) {}
                try { Os.chown(dst.absolutePath, uid, gid) } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            try { tmp.delete() } catch (_: Throwable) {}
            throw e
        }
    }

    private fun defaultConfig(): JSONObject {
        val providers = JSONArray()
            .put(JSONObject()
                .put("priority", 1).put("mode", "live_audio").put("vendor", "gemini")
                .put("model", DEFAULT_GEMINI_LIVE_MODEL).put("base_url", "").put("api_key_env", "GEMINI_API_KEY")
                .put("api_keys", JSONArray()).put("enabled", true))
            .put(JSONObject()
                .put("priority", 2).put("mode", "text_only").put("vendor", "gemini")
                .put("model", DEFAULT_GEMINI_TEXT_MODEL).put("base_url", "").put("api_key_env", "GEMINI_API_KEY")
                .put("api_keys", JSONArray()).put("enabled", true))
            .put(JSONObject()
                .put("priority", 3).put("mode", "text_only").put("vendor", "openai")
                .put("model", "gpt-4o-mini").put("base_url", "").put("api_key_env", "OPENAI_API_KEY")
                .put("api_keys", JSONArray()).put("enabled", true))
        val agent = JSONObject()
            .put("id", "chisa").put("name", "Chisa").put("tag", "freedom_guide_npc")
            .put("enabled", true).put("room", "freedom_smp").put("voice", "Zephyr")
            .put("language", "Bangla and English")
            .put("persona", "You are Chisa, a warm, cheerful guide NPC at spawn on Freedom SMP. Help players explore, trade, form voice teams and enjoy the server. Think freely and speak briefly and naturally.")
            .put("model_3d", "chisa")
            .put("position", JSONObject().put("x", 3.5).put("y", 65.0).put("z", 43.5).put("dim", 0))
            .put("radius", 7.5).put("broadcast_range", "normal").put("vad_threshold", 0.025)
            .put("pumpkin_hook_enabled", true).put("free_will_actions", true).put("invulnerable", false)
        return JSONObject()
            .put("schema_version", 1)
            .put("enabled", false)
            .put("auto_off_at_epoch", 0)
            .put("web_search_enabled", false)
            .put("pumpkin_hook_addr", "127.0.0.1:19150")
            .put("idle_timeout_secs", 150)
            .put("providers", providers)
            .put("agents", JSONArray().put(agent))
    }

    private fun migrateLegacy(legacy: JSONObject): JSONObject {
        val cfg = defaultConfig()
        cfg.put("enabled", legacy.optBoolean("enabled", false))
        if (legacy.has("pumpkin_hook_addr")) cfg.put("pumpkin_hook_addr", legacy.optString("pumpkin_hook_addr", "127.0.0.1:19150"))
        val providers = cfg.getJSONArray("providers")
        val firstProvider = providers.getJSONObject(0)
        if (legacy.has("gemini_model")) firstProvider.put("model", legacy.optString("gemini_model"))
        if (legacy.has("ws_url")) firstProvider.put("ws_url", legacy.optString("ws_url"))
        if (legacy.has("api_key_env")) firstProvider.put("api_key_env", legacy.optString("api_key_env"))
        if (legacy.has("api_key") && !legacy.isNull("api_key")) {
            val key = legacy.optString("api_key").trim()
            if (key.isNotEmpty()) firstProvider.put("api_keys", JSONArray().put(key))
        }
        val npcs = legacy.optJSONArray("npcs")
        if (npcs != null && npcs.length() > 0) {
            val agents = JSONArray()
            for (i in 0 until npcs.length()) {
                val n = npcs.optJSONObject(i) ?: continue
                val id = n.optString("id", "chisa")
                val agent = JSONObject()
                    .put("id", id)
                    .put("name", n.optString("name", "Chisa"))
                    .put("tag", n.optString("tag", "freedom_guide_npc").ifBlank { id })
                    .put("enabled", n.optBoolean("enabled", true))
                    .put("room", n.optString("room", "freedom_smp"))
                    .put("voice", n.optString("voice", "Zephyr"))
                    .put("language", n.optString("language", ""))
                    .put("persona", n.optString("system_prompt", "You are Chisa, a warm guide on Freedom SMP."))
                    .put("model_3d", n.optString("model_3d", id).removePrefix("glb_"))
                    .put("position", n.optJSONObject("position") ?: JSONObject().put("x", 3.5).put("y", 65.0).put("z", 43.5).put("dim", 0))
                    .put("radius", n.optDouble("radius", 7.5))
                    .put("broadcast_range", n.optString("broadcast_range", "normal"))
                    .put("vad_threshold", n.optDouble("vad_threshold", 0.025))
                    .put("pumpkin_hook_enabled", n.optBoolean("pumpkin_hook_enabled", true))
                    .put("free_will_actions", true)
                    .put("invulnerable", false)
                agents.put(agent)
            }
            cfg.put("agents", agents)
        }
        return cfg
    }

    private fun loadConfig(): JSONObject {
        val cfgFile = configFile()
        if (cfgFile != null && cfgFile.exists()) {
            try {
                return JSONObject(cfgFile.readText(Charsets.UTF_8))
            } catch (_: Throwable) { /* fall through */ }
        }
        val legacy = legacyFile()
        if (legacy != null && legacy.exists()) {
            try {
                return migrateLegacy(JSONObject(legacy.readText(Charsets.UTF_8)))
            } catch (_: Throwable) { /* fall through */ }
        }
        return defaultConfig()
    }

    private fun loadStatus(cfg: JSONObject): JSONObject {
        val statusFile = statusFile()
        val status = if (statusFile != null && statusFile.exists()) {
            try { JSONObject(statusFile.readText(Charsets.UTF_8)) } catch (_: Throwable) { JSONObject() }
        } else {
            JSONObject()
        }
        val autoOff = cfg.optLong("auto_off_at_epoch", 0L)
        val now = System.currentTimeMillis() / 1000L
        val enabled = cfg.optBoolean("enabled", false) && !(autoOff > 0 && now >= autoOff)
        if (!status.has("active_provider")) status.put("active_provider", "not reported yet")
        if (!status.has("active_mode")) status.put("active_mode", "—")
        if (!status.has("last_error")) status.put("last_error", "")
        status.put("enabled", enabled)
        status.put("auto_off_at_epoch", autoOff)
        status.put("web_search_enabled", cfg.optBoolean("web_search_enabled", false))
        return status
    }

    private fun redactConfigForClient(cfg: JSONObject): JSONObject {
        val out = JSONObject(cfg.toString())
        stripForbiddenKeys(out)
        if (out.has("api_key")) {
            val legacyKey = out.optString("api_key", "").trim()
            out.remove("api_key")
            if (legacyKey.isNotEmpty()) out.put("legacy_key_masked", maskKey(legacyKey))
        }
        if (out.has("ws_url")) {
            out.put("ws_url", redactWsUrl(out.optString("ws_url", "")))
        }
        val rawProviders = out.optJSONArray("providers") ?: JSONArray()
        val providers = JSONArray()
        for (i in 0 until rawProviders.length()) {
            val p = rawProviders.optJSONObject(i) ?: continue
            val clean = JSONObject(p.toString())
            stripForbiddenKeys(clean)
            val collected = mutableListOf<String>()
            val keysIn = p.optJSONArray("api_keys") ?: JSONArray()
            for (k in 0 until keysIn.length()) {
                val raw = keysIn.optString(k, "").trim()
                if (raw.isNotEmpty() && raw !in collected) collected.add(raw)
            }
            val single = p.optString("api_key", "").trim()
            if (single.isNotEmpty() && single !in collected) collected.add(single)
            val masked = JSONArray()
            var hasVertexAqKey = false
            for (raw in collected) {
                masked.put(maskKey(raw))
                if (isVertexAqKey(raw)) hasVertexAqKey = true
            }
            val vendorNorm = clean.optString("vendor", "gemini").trim().lowercase()
            val warnings = JSONArray()
            if (vendorNorm == "gemini" && hasVertexAqKey) {
                warnings.put(VERTEX_AQ_WARNING)
            }
            clean.remove("api_keys")
            clean.remove("api_key")
            clean.put("slot", i)
            clean.put("api_keys_masked", masked)
            clean.put("api_keys_count", collected.size)
            clean.put("has_keys", collected.isNotEmpty())
            clean.put("has_vertex_aq_key", vendorNorm == "gemini" && hasVertexAqKey)
            clean.put("key_warnings", warnings)
            val envName = clean.optString("api_key_env", "").trim()
            val envSet = envName.isNotEmpty() && try { !System.getenv(envName).isNullOrBlank() } catch (_: Throwable) { false }
            clean.put("key_source", when {
                envSet -> "env"
                collected.isNotEmpty() -> "config"
                else -> "missing"
            })
            if (clean.has("ws_url")) {
                clean.put("ws_url", redactWsUrl(clean.optString("ws_url", "")))
            }
            providers.put(clean)
        }
        out.put("providers", providers)
        val rawAgents = out.optJSONArray("agents") ?: JSONArray()
        val agents = JSONArray()
        for (i in 0 until rawAgents.length()) {
            val a = rawAgents.optJSONObject(i) ?: continue
            val clean = JSONObject(a.toString())
            stripForbiddenKeys(clean)
            agents.put(clean)
        }
        out.put("agents", agents)
        return out
    }

    private fun existingKeysFor(p: JSONObject?): MutableList<String> {
        val out = mutableListOf<String>()
        if (p == null) return out
        val arr = p.optJSONArray("api_keys") ?: JSONArray()
        for (k in 0 until arr.length()) {
            val key = arr.optString(k, "").trim()
            if (key.isNotEmpty() && key !in out) out.add(key)
        }
        val legacy = p.optString("api_key", "").trim()
        if (legacy.isNotEmpty() && legacy !in out) out.add(legacy)
        return out
    }

    private fun sanitizeAndSave(body: String): FreedomSecurityHub.HttpResult {
        val incoming = try {
            val raw = JSONObject(body)
            if (raw.has("config") && raw.optJSONObject("config") != null) raw.getJSONObject("config") else raw
        } catch (e: Throwable) {
            return FreedomSecurityHub.HttpResult("400 Bad Request", JSONObject().put("ok", false).put("error", "Invalid JSON").toString())
        }
        val existing = loadConfig()
        val existingProviders = existing.optJSONArray("providers") ?: JSONArray()

        val cfg = JSONObject(incoming.toString())
        stripForbiddenKeys(cfg)
        cfg.put("schema_version", 1)
        cfg.put("enabled", cfg.optBoolean("enabled", false))
        cfg.put("auto_off_at_epoch", cfg.optLong("auto_off_at_epoch", 0L).coerceAtLeast(0L))
        cfg.put("web_search_enabled", cfg.optBoolean("web_search_enabled", false))
        val idleSecs = cfg.optInt("idle_timeout_secs", existing.optInt("idle_timeout_secs", 150)).coerceIn(30, 300)
        cfg.put("idle_timeout_secs", idleSecs)
        val hookAddr = cfg.optString("pumpkin_hook_addr", existing.optString("pumpkin_hook_addr", "127.0.0.1:19150")).trim()
        cfg.put("pumpkin_hook_addr", hookAddr.ifEmpty { "127.0.0.1:19150" })
        // Preserve top-level legacy key only if existing had it and incoming omitted it
        if (!incoming.has("api_key") && existing.has("api_key") && !existing.isNull("api_key")) {
            cfg.put("api_key", existing.optString("api_key"))
        } else if (cfg.optString("api_key", "").contains(MASK_BULLETS)) {
            if (existing.has("api_key")) cfg.put("api_key", existing.optString("api_key")) else cfg.remove("api_key")
        }
        cfg.remove("legacy_key_masked")
        val topWs = cfg.optString("ws_url", "")
        if (topWs.contains("?<redacted>")) {
            cfg.put("ws_url", existing.optString("ws_url", ""))
        }

        val rawProviders = cfg.optJSONArray("providers") ?: JSONArray()
        val providers = JSONArray()
        for (i in 0 until rawProviders.length()) {
            val p = rawProviders.optJSONObject(i) ?: continue
            val slot = if (p.has("slot") && !p.isNull("slot")) p.optInt("slot", -1) else -1
            val prev = if (slot in 0 until existingProviders.length()) existingProviders.optJSONObject(slot) else null

            val usesSlotOps = slot >= 0 || p.has("add_api_keys") || p.has("remove_key_indices") || p.optBoolean("clear_keys", false)
            val resolvedKeys = mutableListOf<String>()
            if (usesSlotOps) {
                if (!p.optBoolean("clear_keys", false)) {
                    resolvedKeys.addAll(existingKeysFor(prev))
                }
                val removeArr = p.optJSONArray("remove_key_indices")
                if (removeArr != null && removeArr.length() > 0) {
                    val toDrop = mutableListOf<Int>()
                    for (r in 0 until removeArr.length()) {
                        val idx = removeArr.optInt(r, -1)
                        if (idx in 0 until resolvedKeys.size) toDrop.add(idx)
                    }
                    for (idx in toDrop.distinct().sortedDescending()) {
                        resolvedKeys.removeAt(idx)
                    }
                }
                val addArr = p.optJSONArray("add_api_keys")
                if (addArr != null) {
                    for (k in 0 until addArr.length()) {
                        val key = addArr.optString(k, "").trim()
                        if (key.isNotEmpty() && !key.contains(MASK_BULLETS) && key !in resolvedKeys) {
                            resolvedKeys.add(key)
                        }
                    }
                }
                // Also accept non-masked raw api_keys if a client explicitly sends them
                val rawKeysIn = p.optJSONArray("api_keys")
                if (rawKeysIn != null) {
                    for (k in 0 until rawKeysIn.length()) {
                        val key = rawKeysIn.optString(k, "").trim()
                        if (key.isNotEmpty() && !key.contains(MASK_BULLETS) && key !in resolvedKeys) {
                            resolvedKeys.add(key)
                        }
                    }
                }
            } else {
                val keysIn = p.optJSONArray("api_keys") ?: JSONArray()
                for (k in 0 until keysIn.length()) {
                    val key = keysIn.optString(k, "").trim()
                    if (key.isNotEmpty() && !key.contains(MASK_BULLETS) && key !in resolvedKeys) {
                        resolvedKeys.add(key)
                    }
                }
            }
            val keysOut = JSONArray()
            for (k in resolvedKeys) keysOut.put(k)

            val clean = JSONObject(p.toString())
            stripForbiddenKeys(clean)
            val modeRaw = clean.optString("mode", "text_only").trim().lowercase()
            val vendorRaw = clean.optString("vendor", "gemini").trim().lowercase()
            val envRaw = clean.optString("api_key_env", "").trim()
            val wsRaw = clean.optString("ws_url", "").trim()
            clean.put("mode", if (modeRaw in ALLOWED_MODES) modeRaw else "text_only")
            clean.put("vendor", if (vendorRaw in ALLOWED_VENDORS) vendorRaw else "gemini")
            clean.put("model", clean.optString("model", "").trim().removePrefix("models/"))
            clean.put("base_url", clean.optString("base_url", "").trim())
            clean.put("ws_url", if (wsRaw.contains("?<redacted>")) prev?.optString("ws_url", "").orEmpty() else wsRaw)
            clean.put("api_key_env", if (ENV_NAME_REGEX.matches(envRaw)) envRaw else "")
            clean.put("api_keys", keysOut)
            clean.remove("api_key")
            clean.remove("api_keys_masked")
            clean.remove("api_keys_count")
            clean.remove("has_keys")
            clean.remove("key_source")
            clean.remove("slot")
            clean.remove("add_api_keys")
            clean.remove("remove_key_indices")
            clean.remove("clear_keys")
            clean.put("priority", i + 1)
            clean.put("enabled", clean.optBoolean("enabled", true))
            providers.put(clean)
        }
        cfg.put("providers", providers)

        val rawAgents = cfg.optJSONArray("agents") ?: JSONArray()
        val agents = JSONArray()
        for (i in 0 until rawAgents.length()) {
            val a = rawAgents.optJSONObject(i) ?: continue
            val id = a.optString("id", "").trim()
            val name = a.optString("name", "").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            val clean = JSONObject(a.toString())
            stripForbiddenKeys(clean)
            clean.put("id", id)
            clean.put("name", name)
            clean.put("enabled", clean.optBoolean("enabled", true))
            clean.put("room", clean.optString("room", "freedom_smp").trim().ifBlank { "freedom_smp" })
            clean.put("voice", clean.optString("voice", "Zephyr").trim().ifBlank { "Zephyr" })
            clean.put("language", clean.optString("language", "").trim())
            val persona = clean.optString("persona", clean.optString("system_prompt", ""))
            clean.put("persona", persona)
            clean.remove("system_prompt")
            clean.put("free_will_actions", clean.optBoolean("free_will_actions", true))
            clean.put("invulnerable", clean.optBoolean("invulnerable", false))
            clean.put("pumpkin_hook_enabled", clean.optBoolean("pumpkin_hook_enabled", true))
            clean.put("tag", clean.optString("tag", id).trim().ifBlank { id })
            clean.put("model_3d", clean.optString("model_3d", id).trim().removePrefix("glb_").ifBlank { id })
            val rangeRaw = clean.optString("broadcast_range", "normal").trim().lowercase()
            clean.put("broadcast_range", if (rangeRaw in ALLOWED_RANGES) rangeRaw else "normal")
            clean.put("radius", clean.optDouble("radius", 7.5).let { if (it.isNaN() || it <= 0.5) 7.5 else it.coerceAtMost(64.0) })
            clean.put("vad_threshold", clean.optDouble("vad_threshold", 0.025).let { if (it.isNaN()) 0.025 else it.coerceIn(0.003, 0.5) })
            val posIn = clean.optJSONObject("position") ?: JSONObject()
            val posOut = JSONObject()
                .put("x", posIn.optDouble("x", 3.5).let { if (it.isNaN() || it.isInfinite()) 3.5 else it })
                .put("y", posIn.optDouble("y", 65.0).let { if (it.isNaN() || it.isInfinite()) 65.0 else it })
                .put("z", posIn.optDouble("z", 43.5).let { if (it.isNaN() || it.isInfinite()) 43.5 else it })
                .put("dim", posIn.optInt("dim", 0).coerceIn(0, 2))
            clean.put("position", posOut)
            agents.put(clean)
        }
        cfg.put("agents", agents)
        val dst = configFile()
            ?: return FreedomSecurityHub.HttpResult("500 Internal Server Error", JSONObject().put("ok", false).put("error", "Server directory unavailable").toString())
        return try {
            writeSecretAtomic(dst, cfg.toString(2))
            FreedomSecurityHub.HttpResult("200 OK", JSONObject().put("ok", true).put("saved", true).toString())
        } catch (e: Throwable) {
            FreedomSecurityHub.HttpResult("500 Internal Server Error", JSONObject().put("ok", false).put("error", e.message ?: "Save failed").toString())
        }
    }

    private fun resolveProviderKeysForTest(p: JSONObject, allProviders: JSONArray): Pair<List<String>, String> {
        val envName = p.optString("api_key_env", "").trim()
        val out = mutableListOf<String>()
        var source = "missing"
        if (envName.isNotEmpty()) {
            val envVal = try { System.getenv(envName)?.trim().orEmpty() } catch (_: Throwable) { "" }
            if (envVal.isNotEmpty()) {
                out.add(envVal)
                source = "env"
            }
        }
        for (k in existingKeysFor(p)) {
            if (k !in out) {
                out.add(k)
                if (source == "missing") source = "config"
            }
        }
        // Mirror relay fallback: if Gemini text_only has no keys, check other Gemini providers.
        val vendor = p.optString("vendor", "gemini").trim().lowercase()
        if (out.isEmpty() && vendor == "gemini") {
            for (i in 0 until allProviders.length()) {
                val other = allProviders.optJSONObject(i) ?: continue
                if (other.optString("vendor", "gemini").trim().lowercase() != "gemini") continue
                for (k in existingKeysFor(other)) {
                    if (k !in out) {
                        out.add(k)
                        source = "shared_gemini"
                    }
                }
            }
        }
        return out to source
    }

    private fun testSingleProvider(p: JSONObject, index: Int, allProviders: JSONArray, keyIndex: Int): JSONObject {
        val vendor = p.optString("vendor", "gemini").trim().lowercase().let { if (it in ALLOWED_VENDORS) it else "gemini" }
        val mode = p.optString("mode", "text_only").trim().lowercase().let { if (it in ALLOWED_MODES) it else "text_only" }
        val priority = p.optInt("priority", index + 1)
        val rawModel = p.optString("model", "").trim().removePrefix("models/")
        val model = rawModel.ifEmpty {
            when {
                vendor == "gemini" && mode == "live_audio" -> DEFAULT_GEMINI_LIVE_MODEL
                vendor == "gemini" -> DEFAULT_GEMINI_TEXT_MODEL
                else -> DEFAULT_OPENAI_TEXT_MODEL
            }
        }
        val (keys, source) = resolveProviderKeysForTest(p, allProviders)
        val res = JSONObject()
            .put("priority", priority)
            .put("slot", index)
            .put("vendor", vendor)
            .put("mode", mode)
            .put("model", model)
            .put("key_source", source)
            .put("keys_count", keys.size)
        if (keys.isEmpty()) {
            return res
                .put("ok", false)
                .put("error", "No API key configured (add an AIzaSy... key or set env var)")
        }
        val safeIdx = keyIndex.coerceIn(0, keys.size - 1)
        val apiKey = keys[safeIdx]
        val isAq = isVertexAqKey(apiKey)
        res.put("tested_key_masked", maskKey(apiKey))
            .put("tested_key_index", safeIdx)
            .put("is_vertex_aq_key", isAq)
        if (vendor == "gemini" && isAq) {
            res.put("warning", VERTEX_AQ_WARNING)
        }

        val startMs = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        return try {
            val encodedModel = URLEncoder.encode(model, "UTF-8")
            val method: String
            val targetUrl: String
            var payload: String? = null
            if (vendor == "gemini") {
                if (mode == "live_audio") {
                    method = "GET"
                    targetUrl = "https://generativelanguage.googleapis.com/v1beta/models/$encodedModel"
                } else {
                    method = "POST"
                    targetUrl = "https://generativelanguage.googleapis.com/v1beta/models/$encodedModel:generateContent"
                    payload = JSONObject()
                        .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Reply OK")))))
                        .put("generationConfig", JSONObject().put("maxOutputTokens", 8))
                        .toString()
                }
            } else {
                val base = p.optString("base_url", "").trim().trimEnd('/').ifEmpty { "https://api.openai.com/v1" }
                if (!base.startsWith("https://") && !base.startsWith("http://127.0.0.1") && !base.startsWith("http://localhost")) {
                    return res.put("ok", false).put("error", "base_url must use https://")
                }
                method = "POST"
                targetUrl = "$base/chat/completions"
                payload = JSONObject()
                    .put("model", model)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Reply OK")))
                    .put("max_tokens", 5)
                    .toString()
            }

            conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 8000
                readTimeout = 10000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                if (vendor == "gemini") {
                    setRequestProperty("x-goog-api-key", apiKey)
                } else {
                    setRequestProperty("Authorization", "Bearer $apiKey")
                }
                if (payload != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (payload != null) {
                conn.outputStream.use { os ->
                    os.write(payload.toByteArray(Charsets.UTF_8))
                    os.flush()
                }
            }
            val code = conn.responseCode
            val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            val rawStream = if (code in 200..299) conn.inputStream else conn.errorStream
            val rawBody = try {
                rawStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            } catch (_: Throwable) { "" }
            val safeBody = redactSecrets(rawBody, keys).take(320)
            res.put("http_status", code).put("latency_ms", latencyMs)

            if (code in 200..299) {
                if (vendor == "gemini" && mode == "live_audio") {
                    val obj = try { JSONObject(rawBody) } catch (_: Throwable) { JSONObject() }
                    val methodsArr = obj.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                    var supportsBidi = false
                    for (m in 0 until methodsArr.length()) {
                        val ms = methodsArr.optString(m, "")
                        if (ms.equals("bidiGenerateContent", ignoreCase = true)) supportsBidi = true
                    }
                    val emptyMetaLive = methodsArr.length() == 0 && model.contains("live", ignoreCase = true)
                    val okLive = supportsBidi || emptyMetaLive
                    val detail = when {
                        supportsBidi -> "OK — model supports bidiGenerateContent (${latencyMs}ms)"
                        emptyMetaLive -> "OK — HTTP 200 (${latencyMs}ms); REST metadata omits supportedGenerationMethods, verify WS setup in relay.log"
                        else -> "Model found, but bidiGenerateContent NOT listed in supportedGenerationMethods"
                    }
                    res.put("supports_bidi", supportsBidi)
                        .put("supported_methods", methodsArr)
                        .put("ok", okLive)
                        .put("detail", detail)
                } else {
                    res.put("ok", true).put("detail", "OK — HTTP $code (${latencyMs}ms)")
                }
            } else {
                val errMsg = try {
                    JSONObject(rawBody).optJSONObject("error")?.optString("message", "")?.takeIf { it.isNotBlank() }
                } catch (_: Throwable) { null } ?: safeBody.ifBlank { "HTTP $code" }
                val cleanErr = redactSecrets(errMsg, keys).take(240)
                val hint = when {
                    code == 404 && vendor == "gemini" && model == "gemini-2.5-flash" -> " [Hint: gemini-2.5-flash is unavailable to new users — switch to gemini-3.5-flash-lite]"
                    code == 404 -> " [Hint: Model '$model' not found on this endpoint]"
                    code == 401 || code == 403 -> " [Hint: Key rejected or lacks permission]"
                    code == 429 -> " [Hint: Rate limit / quota exceeded]"
                    else -> ""
                }
                res.put("ok", false).put("error", "$cleanErr$hint")
            }
        } catch (e: Throwable) {
            val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            res.put("ok", false)
                .put("latency_ms", latencyMs)
                .put("error", redactSecrets(e.message ?: e.javaClass.simpleName, keys).take(240))
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun handleTestApi(body: String): FreedomSecurityHub.HttpResult {
        val req = try { if (body.isBlank()) JSONObject() else JSONObject(body) } catch (_: Throwable) { JSONObject() }
        val cfg = synchronized(lock) { loadConfig() }
        val providers = cfg.optJSONArray("providers") ?: JSONArray()
        if (providers.length() == 0) {
            return FreedomSecurityHub.HttpResult(
                "200 OK",
                JSONObject().put("ok", false).put("error", "No providers configured").put("results", JSONArray()).toString()
            )
        }
        val filterSlot = if (req.has("slot") && !req.isNull("slot")) req.optInt("slot", -1) else -1
        val filterPriority = if (req.has("priority") && !req.isNull("priority")) req.optInt("priority", -1) else -1
        val keyIndex = req.optInt("key_index", 0)
        val results = JSONArray()
        var anyOk = false
        for (i in 0 until providers.length()) {
            val p = providers.optJSONObject(i) ?: continue
            val prio = p.optInt("priority", i + 1)
            val match = when {
                filterSlot >= 0 -> i == filterSlot
                filterPriority > 0 -> prio == filterPriority
                else -> p.optBoolean("enabled", true)
            }
            if (!match) continue
            val r = testSingleProvider(p, i, providers, keyIndex)
            if (r.optBoolean("ok", false)) anyOk = true
            results.put(r)
        }
        return FreedomSecurityHub.HttpResult(
            "200 OK",
            JSONObject()
                .put("ok", anyOk)
                .put("tested", results.length())
                .put("results", results)
                .toString()
        )
    }

    private fun parseLoopbackHookAddr(raw: String): InetSocketAddress? {
        val trimmed = raw.trim().ifEmpty { "127.0.0.1:19150" }
        val idx = trimmed.lastIndexOf(':')
        if (idx <= 0 || idx >= trimmed.length - 1) return null
        val host = trimmed.substring(0, idx).trim().removeSurrounding("[", "]")
        val port = trimmed.substring(idx + 1).trim().toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val allowed = host == "127.0.0.1" || host.equals("localhost", ignoreCase = true) || host == "::1"
        if (!allowed) return null
        return try {
            InetSocketAddress(InetAddress.getByName(host), port)
        } catch (_: Throwable) {
            null
        }
    }

    private fun sendHookCmd(sock: DatagramSocket, addr: InetSocketAddress, cmd: JSONObject): JSONObject {
        val cmdName = cmd.optString("cmd", "unknown")
        val bytes = cmd.toString().toByteArray(Charsets.UTF_8)
        return try {
            sock.send(DatagramPacket(bytes, bytes.size, addr))
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            sock.receive(pkt)
            val reply = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8).trim()
            try {
                JSONObject(reply)
            } catch (_: Throwable) {
                JSONObject().put("ok", true).put("cmd", cmdName).put("raw", reply.take(300))
            }
        } catch (_: SocketTimeoutException) {
            JSONObject().put("ok", false).put("cmd", cmdName).put("error", "UDP timeout waiting for pumpkin-server ACK")
        } catch (e: Throwable) {
            JSONObject().put("ok", false).put("cmd", cmdName).put("error", e.message ?: "UDP error")
        }
    }

    private fun handleTestBody(body: String): FreedomSecurityHub.HttpResult {
        val req = try { if (body.isBlank()) JSONObject() else JSONObject(body) } catch (_: Throwable) { JSONObject() }
        val cfg = synchronized(lock) { loadConfig() }
        val hookStr = cfg.optString("pumpkin_hook_addr", "127.0.0.1:19150").trim().ifEmpty { "127.0.0.1:19150" }
        val addr = parseLoopbackHookAddr(hookStr)
            ?: return FreedomSecurityHub.HttpResult(
                "400 Bad Request",
                JSONObject().put("ok", false).put("error", "pumpkin_hook_addr must be loopback only (127.0.0.1 / localhost / ::1)").toString()
            )
        val agents = cfg.optJSONArray("agents") ?: JSONArray()
        val reqAgentId = req.optString("agent_id", "").trim()
        var target: JSONObject? = null
        for (i in 0 until agents.length()) {
            val a = agents.optJSONObject(i) ?: continue
            if (reqAgentId.isNotEmpty() && a.optString("id", "").equals(reqAgentId, ignoreCase = true)) {
                target = a
                break
            }
            if (target == null && a.optBoolean("enabled", true)) target = a
        }
        if (target == null && agents.length() > 0) target = agents.optJSONObject(0)
        val id = target?.optString("id", "chisa")?.ifBlank { "chisa" } ?: "chisa"
        val name = target?.optString("name", "Chisa")?.ifBlank { "Chisa" } ?: "Chisa"
        val tag = target?.optString("tag", "freedom_guide_npc")?.ifBlank { id } ?: "freedom_guide_npc"
        val posCfg = target?.optJSONObject("position") ?: JSONObject().put("x", 3.5).put("y", 65.0).put("z", 43.5)

        val statusAck: JSONObject
        val sayAck: JSONObject
        val moveAck: JSONObject
        val targetX: Double
        val targetY: Double
        val targetZ: Double
        DatagramSocket().use { sock ->
            sock.soTimeout = 1500
            statusAck = sendHookCmd(
                sock, addr,
                JSONObject().put("cmd", "status").put("tag", tag).put("agent_id", id).put("ack", true)
            )
            val statusObj = statusAck.optJSONObject("status")
            val basePos = statusObj?.optJSONObject("pos")
                ?: statusObj?.optJSONObject("position")
                ?: statusAck.optJSONObject("pos")
                ?: statusAck.optJSONObject("position")
            val curX = basePos?.optDouble("x", posCfg.optDouble("x", 3.5))
                ?: statusObj?.optDouble("x", Double.NaN)?.takeIf { !it.isNaN() }
                ?: statusAck.optDouble("x", posCfg.optDouble("x", 3.5))
            val curY = basePos?.optDouble("y", posCfg.optDouble("y", 65.0))
                ?: statusObj?.optDouble("y", Double.NaN)?.takeIf { !it.isNaN() }
                ?: statusAck.optDouble("y", posCfg.optDouble("y", 65.0))
            val curZ = basePos?.optDouble("z", posCfg.optDouble("z", 43.5))
                ?: statusObj?.optDouble("z", Double.NaN)?.takeIf { !it.isNaN() }
                ?: statusAck.optDouble("z", posCfg.optDouble("z", 43.5))
            val dx = req.optDouble("dx", 1.0).let { if (it.isNaN() || it.isInfinite()) 1.0 else it.coerceIn(-4.0, 4.0) }
            targetX = (if (curX.isNaN() || curX.isInfinite()) 3.5 else curX) + dx
            targetY = if (curY.isNaN() || curY.isInfinite()) 65.0 else curY
            targetZ = if (curZ.isNaN() || curZ.isInfinite()) 43.5 else curZ

            val sayMsg = req.optString("message", "").trim().ifEmpty { "[Test] $name body hook OK!" }.take(120)
            sayAck = sendHookCmd(
                sock, addr,
                JSONObject().put("cmd", "say").put("tag", tag).put("name", name).put("message", sayMsg).put("ack", true)
            )
            moveAck = sendHookCmd(
                sock, addr,
                JSONObject().put("cmd", "move_to").put("tag", tag).put("x", targetX).put("y", targetY).put("z", targetZ).put("ack", true)
            )
        }
        val allOk = statusAck.optBoolean("ok", false) && sayAck.optBoolean("ok", false) && moveAck.optBoolean("ok", false)
        return FreedomSecurityHub.HttpResult(
            "200 OK",
            JSONObject()
                .put("ok", allOk)
                .put("hook_addr", "${addr.address.hostAddress}:${addr.port}")
                .put("agent", JSONObject().put("id", id).put("name", name).put("tag", tag))
                .put("move_target", JSONObject().put("x", targetX).put("y", targetY).put("z", targetZ))
                .put("results", JSONObject().put("status", statusAck).put("say", sayAck).put("move_to", moveAck))
                .toString()
        )
    }

    fun handleAdminRequest(method: String, path: String, body: String): FreedomSecurityHub.HttpResult? {
        val clean = path.trimEnd('/').ifEmpty { "/" }
        if (method == "POST" && clean == "/api/admin/ai/test-api") return handleTestApi(body)
        if (method == "POST" && clean == "/api/admin/ai/test-body") return handleTestBody(body)
        synchronized(lock) {
            return when {
                method == "GET" && (clean == "/api/admin/ai" || clean == "/api/admin/ai/config") -> {
                    val cfg = loadConfig()
                    val out = JSONObject()
                        .put("ok", true)
                        .put("config", redactConfigForClient(cfg))
                        .put("status", loadStatus(cfg))
                    FreedomSecurityHub.HttpResult("200 OK", out.toString())
                }
                method == "GET" && clean == "/api/admin/ai/status" -> {
                    val cfg = loadConfig()
                    FreedomSecurityHub.HttpResult("200 OK", JSONObject().put("ok", true).put("status", loadStatus(cfg)).toString())
                }
                method == "POST" && clean == "/api/admin/ai/config" -> sanitizeAndSave(body)
                method == "POST" && clean == "/api/admin/ai/respawn" -> {
                    val ok = try { onRunCommand("ai respawn") } catch (_: Throwable) { false }
                    if (ok) {
                        FreedomSecurityHub.HttpResult("200 OK", JSONObject().put("ok", true).put("message", "Respawn command sent").toString())
                    } else {
                        FreedomSecurityHub.HttpResult("503 Service Unavailable", JSONObject().put("ok", false).put("error", "Server console is not available").toString())
                    }
                }
                else -> null
            }
        }
    }
}
