package org.pumpkinpocket.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * Dual-mode loopback client for Pumpkin's authenticated MSMP + Real-Time Agent Bridge (127.0.0.1:25585).
 * Uses fast HTTP POST `/rpc` for `pocket:*` endpoints and falls back cleanly to RFC 6455 WebSocket.
 */
object MsmpClient {
    private val nextId = AtomicLong(1)

    data class StatusResult(
        val started: Boolean,
        val players: List<PlayerRecord>,
        val versionName: String
    )

    data class PocketTelemetry(
        val tps: Float,
        val mspt: Float,
        val onlinePlayers: Int,
        val rssMb: Long,
        val memAvailableMb: Long,
        val activeEvents: Int,
        val eventsEnabled: Boolean,
        val eventsAutoTrigger: Boolean,
        val perfMode: String,
        val viewDistance: Int,
        val simulationDistance: Int,
        val mobCapPerPlayer: Int,
        val featuresCount: Int,
        val pendingOwners: List<PendingOwnerRecord>,
        val pregen: PregenUiState
    )

    data class EventsResult(
        val eventsEnabled: Boolean,
        val eventsAutoTrigger: Boolean,
        val events: List<EventUiRecord>
    )

    data class FeaturesResult(
        val features: List<FeatureUiRecord>,
        val logs: List<String>
    )

    private fun parsePregen(pre: JSONObject?): PregenUiState {
        if (pre == null) return PregenUiState()
        return PregenUiState(
            running = pre.optBoolean("running"),
            paused = pre.optBoolean("paused"),
            dimension = pre.optString("dimension", "overworld"),
            centerX = pre.optInt("center_x", 0),
            centerZ = pre.optInt("center_z", 0),
            radiusBlocks = pre.optInt("radius_blocks", 1000),
            rateChunksPerSec = pre.optInt("rate_chunks_per_sec", 12),
            doneChunks = pre.optLong("done_chunks"),
            totalChunks = pre.optLong("total_chunks"),
            percent = pre.optDouble("percent", 0.0).toFloat(),
            chunksPerSec = pre.optDouble("chunks_per_sec", 0.0).toFloat(),
            etaSecs = pre.optLong("eta_secs", 0L),
            worldSizeMb = pre.optDouble("world_size_mb", 0.0).toFloat(),
            canResume = pre.optBoolean("can_resume", false),
            pauseReason = pre.optString("pause_reason", "")
        )
    }

    fun fetchPocketTelemetry(port: Int, secret: String): PocketTelemetry? {
        val raw = callHttpRpc(port, secret, "pocket:telemetry", "[]") ?: return null
        return try {
            val result = JSONObject(raw).optJSONObject("result") ?: return null
            val pendingArr = result.optJSONArray("pending_owners") ?: JSONArray()
            val pending = buildList {
                for (i in 0 until pendingArr.length()) {
                    val o = pendingArr.optJSONObject(i) ?: continue
                    add(PendingOwnerRecord(o.optString("username"), o.optString("ip"), o.optLong("requested_at_secs")))
                }
            }
            PocketTelemetry(
                tps = result.optDouble("tps", 20.0).toFloat(),
                mspt = result.optDouble("mspt", 0.0).toFloat(),
                onlinePlayers = result.optInt("online_players", 0),
                rssMb = result.optLong("rss_mb", 0),
                memAvailableMb = result.optLong("mem_available_mb", 0),
                activeEvents = result.optInt("active_events", 0),
                eventsEnabled = result.optBoolean("events_enabled", false),
                eventsAutoTrigger = result.optBoolean("events_auto_trigger", false),
                perfMode = result.optString("perf_mode", "fixed"),
                viewDistance = result.optInt("view_distance", 6),
                simulationDistance = result.optInt("simulation_distance", 4),
                mobCapPerPlayer = result.optInt("mob_cap_per_player", 12),
                featuresCount = result.optInt("features_count", 0),
                pendingOwners = pending,
                pregen = parsePregen(result.optJSONObject("pregen"))
            )
        } catch (_: Exception) {
            null
        }
    }

    fun fetchPlayersDetail(port: Int, secret: String): List<PlayerRecord>? {
        val raw = callHttpRpc(port, secret, "pocket:players/detail", "[]") ?: return null
        return try {
            val arr = JSONObject(raw).optJSONArray("result") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("name", "")
                    if (name.isEmpty()) continue
                    add(
                        PlayerRecord(
                            name = name,
                            edition = o.optString("edition", if (name.startsWith(".")) "Bedrock" else "Java"),
                            ip = o.optString("ip", ""),
                            hasPin = o.optBoolean("has_pin"),
                            frozen = o.optBoolean("frozen"),
                            muted = o.optBoolean("muted")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Structured result of a `pocket:cmd` RPC.
     * - `transportOk`: the management RPC returned a JSON-RPC result object.
     * - `rpcOk`: the JSON `"ok"` boolean reported by Pumpkin (never inferred from text).
     * - `result`: Debug result string such as `Ok(1)` or `Err(...)`.
     * - `ambiguous`: the request may have been processed but no response arrived
     *   (network/read timeout), so callers must verify before refunding.
     */
    data class PocketCommandOutcome(
        val transportOk: Boolean,
        val rpcOk: Boolean,
        val result: String?,
        val ambiguous: Boolean
    ) {
        val success: Boolean get() = transportOk && rpcOk && isPocketCommandResultOk(result)
    }

    fun runPocketCommandOutcome(port: Int, secret: String, command: String): PocketCommandOutcome {
        val out = callHttpRpcOutcome(port, secret, "pocket:cmd", JSONObject().put("command", command).toString())
        val raw = out.body
            ?: return PocketCommandOutcome(false, false, null, out.timedOut || out.sent)
        return try {
            val result = JSONObject(raw).optJSONObject("result")
                ?: return PocketCommandOutcome(true, false, null, false)
            PocketCommandOutcome(
                transportOk = true,
                rpcOk = result.has("ok") && result.optBoolean("ok", false),
                result = result.optString("result"),
                ambiguous = false
            )
        } catch (_: Exception) {
            PocketCommandOutcome(false, false, null, true)
        }
    }

    fun runPocketCommand(port: Int, secret: String, command: String): String? {
        val out = runPocketCommandOutcome(port, secret, command)
        return if (out.transportOk) out.result else null
    }

    fun fetchEvents(port: Int, secret: String): EventsResult? {
        val raw = callHttpRpc(port, secret, "pocket:events/list", "[]") ?: return null
        return try {
            val res = JSONObject(raw).optJSONObject("result") ?: return null
            val defs = res.optJSONArray("definitions") ?: JSONArray()
            val activeArr = res.optJSONArray("active") ?: JSONArray()
            val activeMap = mutableMapOf<String, Boolean>()
            for (i in 0 until activeArr.length()) {
                val a = activeArr.optJSONObject(i) ?: continue
                activeMap[a.optString("id")] = a.optBoolean("paused")
            }
            val list = buildList {
                for (i in 0 until defs.length()) {
                    val d = defs.optJSONObject(i) ?: continue
                    val id = d.optString("id")
                    add(
                        EventUiRecord(
                            id = id,
                            name = d.optString("name", id),
                            trigger = d.optString("trigger", "manual"),
                            autoStart = d.optBoolean("auto_start", false),
                            active = activeMap.containsKey(id),
                            paused = activeMap[id] ?: false
                        )
                    )
                }
            }
            EventsResult(
                eventsEnabled = res.optBoolean("events_enabled", false),
                eventsAutoTrigger = res.optBoolean("events_auto_trigger", false),
                events = list
            )
        } catch (_: Exception) {
            null
        }
    }

    fun setEventsEnabled(port: Int, secret: String, enabled: Boolean): Boolean =
        callHttpRpcOk(port, secret, if (enabled) "pocket:events/enable" else "pocket:events/disable", "[]")

    fun setEventsAutoTrigger(port: Int, secret: String, enabled: Boolean): Boolean =
        callHttpRpcOk(port, secret, "pocket:events/auto_trigger", JSONObject().put("enabled", enabled).toString())

    fun setEventAutoStart(port: Int, secret: String, id: String, autoStart: Boolean): Boolean =
        callHttpRpcOk(
            port,
            secret,
            "pocket:events/auto_start",
            JSONObject().put("id", id).put("auto_start", autoStart).toString()
        )

    fun pushEventJson(port: Int, secret: String, eventJson: String, start: Boolean = false): Boolean {
        return try {
            val params = JSONObject().put("event", JSONObject(eventJson)).put("start", start).toString()
            callHttpRpcOk(port, secret, "pocket:events/push", params)
        } catch (_: Exception) {
            false
        }
    }

    fun startEvent(port: Int, secret: String, id: String): Boolean =
        callHttpRpcOk(port, secret, "pocket:events/start", JSONObject().put("id", id).toString())

    fun stopEvent(port: Int, secret: String, id: String): Boolean =
        callHttpRpcOk(port, secret, "pocket:events/stop", JSONObject().put("id", id).toString())

    fun pauseEvent(port: Int, secret: String, id: String, paused: Boolean): Boolean =
        callHttpRpcOk(port, secret, "pocket:events/pause", JSONObject().put("id", id).put("paused", paused).toString())

    fun fetchFeatures(port: Int, secret: String): FeaturesResult? {
        val raw = callHttpRpc(port, secret, "pocket:features/list", "[]") ?: return null
        return try {
            val res = JSONObject(raw).optJSONObject("result") ?: return null
            val arr = res.optJSONArray("features") ?: JSONArray()
            val logsArr = res.optJSONArray("logs") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val cmds = buildList {
                        val ca = o.optJSONArray("commands") ?: JSONArray()
                        for (j in 0 until ca.length()) add(ca.optString(j))
                    }
                    val hooks = buildList {
                        val ha = o.optJSONArray("hooks") ?: JSONArray()
                        for (j in 0 until ha.length()) add(ha.optString(j))
                    }
                    add(
                        FeatureUiRecord(
                            id = o.optString("id"),
                            name = o.optString("name", o.optString("id")),
                            description = o.optString("description", ""),
                            enabled = o.optBoolean("enabled", false),
                            commands = cmds,
                            hooks = hooks,
                            script = o.optString("script", ""),
                            errorCount = o.optInt("error_count", 0),
                            lastError = o.optString("last_error", "")
                        )
                    )
                }
            }
            val logs = buildList {
                for (i in 0 until logsArr.length()) add(logsArr.optString(i))
            }
            FeaturesResult(features = list, logs = logs)
        } catch (_: Exception) {
            null
        }
    }

    fun pushFeatureJson(port: Int, secret: String, featureJson: String): Boolean {
        return try {
            val params = JSONObject().put("feature", JSONObject(featureJson)).toString()
            callHttpRpcOk(port, secret, "pocket:features/push", params)
        } catch (_: Exception) {
            false
        }
    }

    fun setFeatureEnabled(port: Int, secret: String, id: String, enabled: Boolean): Boolean =
        callHttpRpcOk(
            port,
            secret,
            if (enabled) "pocket:features/enable" else "pocket:features/disable",
            JSONObject().put("id", id).toString()
        )

    fun reloadFeature(port: Int, secret: String, id: String = ""): Boolean =
        callHttpRpcOk(
            port,
            secret,
            "pocket:features/reload",
            if (id.isNotBlank()) JSONObject().put("id", id).toString() else "{}"
        )

    fun deleteFeature(port: Int, secret: String, id: String): Boolean =
        callHttpRpcOk(port, secret, "pocket:features/delete", JSONObject().put("id", id).toString())

    fun approveOwner(port: Int, secret: String, name: String): Boolean =
        callHttpRpcOk(port, secret, "pocket:owner/approve", JSONObject().put("name", name).toString())

    fun denyOwner(port: Int, secret: String, name: String, banIp: Boolean): Boolean =
        callHttpRpcOk(port, secret, "pocket:owner/deny", JSONObject().put("name", name).put("ban_ip", banIp).toString())

    fun resetPin(port: Int, secret: String, name: String): Boolean =
        callHttpRpcOk(port, secret, "pocket:pin/reset", JSONObject().put("name", name).toString())

    fun setMuted(port: Int, secret: String, name: String, muted: Boolean): Boolean =
        callHttpRpcOk(port, secret, "pocket:mute", JSONObject().put("name", name).put("muted", muted).toString())

    fun startPregen(
        port: Int,
        secret: String,
        dimension: String = "overworld",
        centerX: Int = 0,
        centerZ: Int = 0,
        radius: Int = 1000,
        rate: Int = 12,
        autoPauseTempEnabled: Boolean = true,
        autoPauseTempC: Float = 42.0f,
        autoPausePlayers: Boolean = true,
        resume: Boolean = false
    ): PregenUiState? {
        val params = JSONObject()
            .put("dimension", dimension)
            .put("center_x", centerX)
            .put("center_z", centerZ)
            .put("radius", radius)
            .put("rate", rate)
            .put("auto_pause_temp_enabled", autoPauseTempEnabled)
            .put("auto_pause_temp_c", autoPauseTempC.toDouble())
            .put("auto_pause_players", autoPausePlayers)
            .put("resume", resume)
            .toString()
        val raw = callHttpRpc(port, secret, "pocket:pregen/start", params) ?: return null
        return try { parsePregen(JSONObject(raw).optJSONObject("result")) } catch (_: Exception) { null }
    }

    fun resumePregen(port: Int, secret: String): PregenUiState? {
        val raw = callHttpRpc(port, secret, "pocket:pregen/resume", "[]") ?: return null
        return try { parsePregen(JSONObject(raw).optJSONObject("result")) } catch (_: Exception) { null }
    }

    fun pausePregen(port: Int, secret: String, paused: Boolean): PregenUiState? {
        val raw = callHttpRpc(port, secret, "pocket:pregen/pause", JSONObject().put("paused", paused).toString()) ?: return null
        return try { parsePregen(JSONObject(raw).optJSONObject("result")) } catch (_: Exception) { null }
    }

    fun updatePregenRate(port: Int, secret: String, rate: Int): Boolean =
        callHttpRpcOk(port, secret, "pocket:pregen/rate", JSONObject().put("rate", rate).toString())

    fun pushPregenTelemetry(port: Int, secret: String, tempC: Float): PregenUiState? {
        val raw = callHttpRpc(port, secret, "pocket:pregen/telemetry", JSONObject().put("temp_c", tempC.toDouble()).toString()) ?: return null
        return try { parsePregen(JSONObject(raw).optJSONObject("result")) } catch (_: Exception) { null }
    }

    fun stopPregen(port: Int, secret: String): Boolean =
        callHttpRpcOk(port, secret, "pocket:pregen/stop", "[]")

    fun pushPocketConfig(port: Int, secret: String, pocketConfigJson: String): Boolean {
        return try {
            val params = JSONObject().put("config", JSONObject(pocketConfigJson)).toString()
            callHttpRpcOk(port, secret, "pocket:config/set", params)
        } catch (_: Exception) {
            false
        }
    }

    fun fetchStatus(port: Int, secret: String): StatusResult? {
        val raw = call(port, secret, "minecraft:server/status", "[]") ?: return null
        return try {
            val root = JSONObject(raw)
            val result = root.optJSONObject("result") ?: return null
            val started = result.optBoolean("started", true)
            val versionName = result.optJSONObject("version")?.optString("name", "") ?: ""
            val playersArr = result.optJSONArray("players") ?: JSONArray()
            val players = buildList {
                for (i in 0 until playersArr.length()) {
                    val obj = playersArr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    if (name.isNotEmpty()) {
                        add(PlayerRecord(name = name, edition = if (name.startsWith(".")) "Bedrock" else "Java"))
                    }
                }
            }
            StatusResult(started = started, players = players, versionName = versionName)
        } catch (_: Exception) {
            null
        }
    }

    fun kickPlayer(port: Int, secret: String, name: String, reason: String = "Kicked by host"): Boolean {
        val params = JSONObject().put(
            "kick",
            JSONArray().put(
                JSONObject()
                    .put("player", JSONObject().put("name", name))
                    .put("message", JSONObject().put("literal", reason))
            )
        ).toString()
        return callOk(port, secret, "minecraft:players/kick", params)
    }

    fun banPlayer(port: Int, secret: String, name: String, reason: String = "Banned by host"): Boolean {
        val params = JSONObject().put(
            "add",
            JSONArray().put(
                JSONObject()
                    .put("player", JSONObject().put("name", name))
                    .put("reason", reason)
            )
        ).toString()
        return callOk(port, secret, "minecraft:bans/add", params)
    }

    fun banIp(port: Int, secret: String, targetIpOrPlayer: String, reason: String = "Banned by host"): Boolean {
        val clean = targetIpOrPlayer.trim()
        if (clean == "127.0.0.1" || clean == "::1") return false
        val obj = JSONObject().put("reason", reason)
        if (clean.contains('.') || clean.contains(':')) {
            obj.put("ip", clean)
        } else {
            obj.put("player", JSONObject().put("name", clean))
        }
        val params = JSONObject().put("add", JSONArray().put(obj)).toString()
        return callOk(port, secret, "minecraft:ip_bans/add", params)
    }

    fun unbanPlayer(port: Int, secret: String, name: String): Boolean =
        callOk(port, secret, "minecraft:bans/remove", JSONObject().put("remove", JSONArray().put(JSONObject().put("name", name))).toString())

    fun opPlayer(port: Int, secret: String, name: String): Boolean =
        callOk(port, secret, "minecraft:operators/add", JSONObject().put("add", JSONArray().put(JSONObject().put("player", JSONObject().put("name", name)))).toString())

    fun deopPlayer(port: Int, secret: String, name: String): Boolean =
        callOk(port, secret, "minecraft:operators/remove", JSONObject().put("remove", JSONArray().put(JSONObject().put("name", name))).toString())

    fun whitelistAdd(port: Int, secret: String, name: String): Boolean =
        callOk(port, secret, "minecraft:allowlist/add", JSONObject().put("add", JSONArray().put(JSONObject().put("name", name))).toString())

    fun whitelistRemove(port: Int, secret: String, name: String): Boolean =
        callOk(port, secret, "minecraft:allowlist/remove", JSONObject().put("remove", JSONArray().put(JSONObject().put("name", name))).toString())

    fun unbanIp(port: Int, secret: String, ip: String): Boolean =
        callOk(port, secret, "minecraft:ip_bans/remove", JSONObject().put("ip", JSONArray().put(ip.trim())).toString())

    fun fetchGamerules(port: Int, secret: String): JSONArray? {
        val raw = call(port, secret, "minecraft:gamerules", "[]") ?: return null
        return try {
            val root = JSONObject(raw)
            if (root.has("error")) null else root.optJSONArray("result")
        } catch (_: Exception) {
            null
        }
    }

    fun updateGamerule(port: Int, secret: String, key: String, value: Any): Pair<Boolean, String> {
        val params = JSONObject().put(
            "gamerule",
            JSONObject().put("key", key).put("value", value)
        ).toString()
        val raw = call(port, secret, "minecraft:gamerules/update", params)
            ?: return false to "Server management API unreachable (is the server running?)"
        return try {
            val root = JSONObject(raw)
            val err = root.optJSONObject("error")
            if (err != null) {
                false to (err.optString("data").ifBlank { err.optString("message", "Update failed") })
            } else {
                true to (root.optJSONObject("result")?.toString() ?: "Updated")
            }
        } catch (e: Exception) {
            false to (e.message ?: "Invalid response")
        }
    }

    fun fetchAllowlist(port: Int, secret: String): JSONArray? = fetchJsonArrayRpc(port, secret, "minecraft:allowlist")

    fun fetchOperators(port: Int, secret: String): JSONArray? = fetchJsonArrayRpc(port, secret, "minecraft:operators")

    fun fetchBans(port: Int, secret: String): JSONArray? = fetchJsonArrayRpc(port, secret, "minecraft:bans")

    fun fetchIpBans(port: Int, secret: String): JSONArray? = fetchJsonArrayRpc(port, secret, "minecraft:ip_bans")

    private fun fetchJsonArrayRpc(port: Int, secret: String, method: String): JSONArray? {
        val raw = call(port, secret, method, "[]") ?: return null
        return try {
            val root = JSONObject(raw)
            if (root.has("error")) null else root.optJSONArray("result")
        } catch (_: Exception) {
            null
        }
    }

    fun setViewDistance(port: Int, secret: String, distance: Int): Boolean =
        callOk(port, secret, "minecraft:serversettings/view_distance/set", JSONObject().put("distance", distance.coerceIn(4, 16)).toString())

    fun setSimulationDistance(port: Int, secret: String, distance: Int): Boolean =
        callOk(port, secret, "minecraft:serversettings/simulation_distance/set", JSONObject().put("distance", distance.coerceIn(2, 10)).toString())

    fun saveWorld(port: Int, secret: String, flush: Boolean = false): Boolean =
        callOk(port, secret, "minecraft:server/save", JSONObject().put("flush", flush).toString())

    fun stopServer(port: Int, secret: String): Boolean =
        callOk(port, secret, "minecraft:server/stop", "[]")

    private fun callHttpRpcOk(port: Int, secret: String, method: String, paramsJson: String): Boolean {
        val raw = callHttpRpc(port, secret, method, paramsJson) ?: return false
        return try {
            val obj = JSONObject(raw)
            obj.has("result") && !obj.has("error")
        } catch (_: Exception) {
            false
        }
    }

    private data class HttpRpcOutcome(val body: String?, val sent: Boolean, val timedOut: Boolean)

    private fun callHttpRpc(port: Int, secret: String, method: String, paramsJson: String): String? =
        callHttpRpcOutcome(port, secret, method, paramsJson).body

    private fun callHttpRpcOutcome(port: Int, secret: String, method: String, paramsJson: String): HttpRpcOutcome {
        if (secret.isBlank()) return HttpRpcOutcome(null, false, false)
        val id = nextId.getAndIncrement()
        val payload = """{"jsonrpc":"2.0","id":$id,"method":"$method","params":$paramsJson}"""
        var conn: HttpURLConnection? = null
        var sent = false
        return try {
            conn = (URL("http://127.0.0.1:$port/rpc").openConnection() as HttpURLConnection).apply {
                connectTimeout = 900
                readTimeout = 2200
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $secret")
            }
            conn.outputStream.use {
                it.write(payload.toByteArray(Charsets.UTF_8))
                it.flush()
            }
            sent = true
            val code = conn.responseCode
            if (code !in 200..299) return HttpRpcOutcome(null, sent, code >= 500)
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            HttpRpcOutcome(body, true, false)
        } catch (_: java.net.SocketTimeoutException) {
            HttpRpcOutcome(null, sent, true)
        } catch (_: Exception) {
            // Connect failure before send is a definitive non-execution; a failure
            // after sending leaves the outcome unknown (ambiguous).
            HttpRpcOutcome(null, sent, sent)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun callOk(port: Int, secret: String, method: String, paramsJson: String): Boolean {
        val raw = call(port, secret, method, paramsJson) ?: return false
        return try {
            val obj = JSONObject(raw)
            obj.has("result") && !obj.has("error")
        } catch (_: Exception) {
            false
        }
    }

    private fun call(port: Int, secret: String, method: String, paramsJson: String): String? {
        callHttpRpc(port, secret, method, paramsJson)?.let { return it }
        if (secret.isBlank()) return null
        val id = nextId.getAndIncrement()
        val payload = """{"jsonrpc":"2.0","id":$id,"method":"$method","params":$paramsJson}"""

        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 1200)
                socket.soTimeout = 1800
                val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val wsKey = Base64.getEncoder().encodeToString(keyBytes)
                val out = socket.getOutputStream()
                val handshake = "GET / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $wsKey\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer $secret\r\n\r\n"
                out.write(handshake.toByteArray(Charsets.UTF_8))
                out.flush()
                val input = BufferedInputStream(socket.getInputStream())
                val statusLine = readHttpHeaders(input) ?: return null
                if (!statusLine.contains("101")) return null
                writeMaskedTextFrame(out, payload)
                readTextFrame(input)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readHttpHeaders(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            val ch = b.toChar()
            sb.append(ch)
            if (sb.length > 8192) return null
            state = when (state) {
                0 -> if (ch == '\r') 1 else 0
                1 -> if (ch == '\n') 2 else 0
                2 -> if (ch == '\r') 3 else 0
                3 -> if (ch == '\n') break else 0
                else -> 0
            }
        }
        return sb.lineSequence().firstOrNull()
    }

    private fun writeMaskedTextFrame(out: OutputStream, text: String) {
        val data = text.toByteArray(Charsets.UTF_8)
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val header = ByteArrayOutputStream()
        header.write(0x81)
        when {
            data.size <= 125 -> header.write(0x80 or data.size)
            data.size <= 65535 -> {
                header.write(0x80 or 126)
                header.write((data.size ushr 8) and 0xFF)
                header.write(data.size and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) header.write(((data.size.toLong() ushr shift) and 0xFF).toInt())
            }
        }
        header.write(mask)
        val masked = ByteArray(data.size) { i -> (data[i].toInt() xor mask[i % 4].toInt()).toByte() }
        header.write(masked)
        out.write(header.toByteArray())
        out.flush()
    }

    private fun readTextFrame(input: BufferedInputStream): String? {
        repeat(8) {
            val b0 = input.read()
            val b1 = input.read()
            if (b0 == -1 || b1 == -1) return null
            val opcode = b0 and 0x0F
            val isMasked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                val hi = input.read()
                val lo = input.read()
                if (hi == -1 || lo == -1) return null
                len = ((hi shl 8) or lo).toLong()
            } else if (len == 127L) {
                len = 0L
                repeat(8) {
                    val v = input.read()
                    if (v == -1) return null
                    len = (len shl 8) or (v.toLong() and 0xFFL)
                }
            }
            val mask = if (isMasked) ByteArray(4) { input.read().toByte() } else null
            if (len > 1_048_576L) return null
            val body = ByteArray(len.toInt())
            var off = 0
            while (off < body.size) {
                val n = input.read(body, off, body.size - off)
                if (n <= 0) return null
                off += n
            }
            if (mask != null) {
                for (i in body.indices) body[i] = (body[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            if (opcode == 0x01) return String(body, Charsets.UTF_8)
            if (opcode == 0x08) return null
        }
        return null
    }
}
