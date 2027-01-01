package org.pumpkinpocket.core

import android.os.Build
import android.os.StatFs
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Hardened, LAN-subnet-only PC Remote Management Panel (`:8088`).
 * - Rejects connections outside `127.0.0.1`, `::1`, `192.168.0.0/16`, `10.0.0.0/8`, `172.16.0.0/12`.
 * - Verifies PIN/password against salted PBKDF2-HMAC-SHA256 hash (returns 401 when missing/empty).
 * - Multi-tab UI: Overview, Console, Players, Live Events (manual default OFF), Features, Playit.gg, Backups.
 */
class RemoteWebServer(
    private val portProvider: () -> Int,
    private val hashProvider: () -> Pair<String, String>,
    private val agentSecretProvider: () -> String = { "" },
    private val uiDirProvider: () -> java.io.File? = { null },
    private val serverDirProvider: () -> java.io.File? = { null },
    private val stateProvider: () -> DashboardUiState,
    private val onStart: () -> Unit,
    private val onStop: () -> Unit,
    private val onRestart: () -> Unit,
    private val onHotReloadBinary: () -> Pair<Boolean, String> = { false to "Not configured" },
    private val onSaveWorld: () -> Unit,
    private val onCommand: (String) -> Boolean,
    private val onModerate: (String, String, String) -> Unit,
    private val onOwnerAction: (String, Boolean, Boolean) -> Unit,
    private val onEventAction: (String, String, String) -> Unit,
    private val onPregenAction: (String, Int) -> Unit,
    private val onBackupAction: (String, String) -> Unit,
    private val onPlayitAction: (String) -> Unit,
    private val onFeatureAction: (String, String, String) -> Unit = { _, _, _ -> },
    private val onUpdateOptions: (JSONObject) -> Pair<Boolean, String> = { false to "Not configured" },
    private val bundledUiProvider: () -> ByteArray? = { null },
    private val onFileSaved: (String) -> Unit = {},
    private val onWorldGenerate: (JSONObject) -> Pair<Boolean, String> = { false to "Not configured" },
    private val staffFileProvider: () -> File? = { null },
    private val onShopTake: (String, String, Int) -> JSONObject = { _, _, _ ->
        JSONObject().put("ok", false).put("removed", 0).put("error", "Not configured")
    },
    private val onShopGift: (String, String, Int) -> JSONObject = { _, _, _ ->
        JSONObject().put("ok", false).put("error", "Not configured")
    },
    private val uptimeSecsProvider: () -> Long = { 0L },
    private val bundledSecurityUiProvider: () -> ByteArray? = { null },
    private val tunnelEnabledProvider: () -> Boolean = { false },
    private val tunnelSecretProvider: () -> String = { "" },
    private val tunnelMainUrlProvider: () -> String = { "" },
    private val registryFileProvider: () -> java.io.File? = { null },
    private val nodeCredSave: (String, String) -> Boolean = { _, _ -> false },
    private val nodeCredLoad: (String) -> Pair<String, Long>? = { null },
    private val nodeCredDelete: (String) -> Unit = {},
    private val nodeCredMetaProvider: () -> Map<String, Long> = { emptyMap() }
) {
    private val running = AtomicBoolean(false)
    private val adminListening = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var publicSecuritySocket: ServerSocket? = null
    private var publicSecurityUdpSocket: DatagramSocket? = null
    private var currentPort: Int = -1
    private val listenerPool = Executors.newFixedThreadPool(3)
    private val adminPool = ThreadPoolExecutor(
        4,
        24,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(64)
    )
    private val publicSecurityPool = ThreadPoolExecutor(
        4,
        16,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(128)
    )
    private val publicRateMap = ConcurrentHashMap<String, LongArray>() // [windowStartSec, count]
    private val isNodeRole: Boolean = AppRole.isNode
    private val sessionStore = SessionStore()
    private val challengeStore = ChallengeStore()
    private val authRateLimiter = AuthRateLimiter()
    private val tunnelAccess = TunnelAccessStore()
    private val nodeRegistry = TunnelNodeRegistry(registryFileProvider)

    // --- Secure tunnel store (main hub side) ---------------------------------
    // Node phones keep an outbound-only poll loop to this hub's public :7777
    // /api/security/tunnel-sync (X-Tunnel-Secret required). Owner requests to
    // /tunnel/<node>/... (or with the tunnel cookie) are queued per node; the
    // node's next poll picks them up, runs them against its own loopback LAN
    // panel, and returns the responses in the following poll. Nodes never
    // open an inbound port, and the LAN panel UI itself is unchanged.
    private data class TunnelResponse(
        val status: Int,
        val contentType: String,
        val body: ByteArray,
        val contentDisposition: String = ""
    )

    private class TunnelNodeState {
        @Volatile var nodeName: String = ""
        @Volatile var lastSeenMs: Long = 0L
        val queue = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val pending = ConcurrentHashMap<String, CompletableFuture<TunnelResponse>>()
    }

    private val tunnelNodes = ConcurrentHashMap<String, TunnelNodeState>()
    private val securityHub = FreedomSecurityHub(serverDirProvider) { name, reason ->
        onModerate("kick", name, reason)
    }
    private val economyHub = FreedomEconomyHub(
        serverDirProvider = serverDirProvider,
        securityHub = securityHub,
        onGive = onShopGift,
        onTake = onShopTake,
        onOnlinePlayers = ::liveOnlinePlayersSnapshot
    )
    private val featuresHub = FreedomFeaturesHub(
        serverDirProvider = serverDirProvider,
        securityHub = securityHub,
        economyHub = economyHub,
        onOnlinePlayers = ::liveOnlinePlayersSnapshot,
        onRunCommand = onCommand,
        isTpaEnabled = { stateProvider().settings.smpTpaEnabled },
        serverStatusProvider = {
            val st = stateProvider()
            val isOnline = st.runState == ServerRunState.RUNNING || st.msmpConnected
            JSONObject()
                .put("online", isOnline)
                .put("players_online", st.onlinePlayers.coerceAtLeast(st.players.size))
                .put("max_players", st.settings.maxPlayers)
                .put("uptime_secs", uptimeSecsProvider())
                .put("tps", st.tps.toDouble())
        }
    )
    private val aiHub = FreedomAiHub(serverDirProvider) { cmd -> onCommand(cmd) }

    init {
        // Route signed FSMP OP_API_PROXY (0x07) UDP frames internally to the exact same public handlers.
        securityHub.setApiProxyHandler { method, path, query, body ->
            val clean = path.trimEnd('/').ifEmpty { "/" }
            when {
                clean.startsWith("/api/economy/") ->
                    economyHub.handlePublicRequest(method, clean, query, body, emptyMap())
                        ?.let { FreedomSecurityHub.HttpResult(it.status, it.body, it.contentType) }
                clean.startsWith("/api/features/") && clean != "/api/features/achievement/award" ->
                    featuresHub.handlePublicRequest(method, clean, query, body, emptyMap())
                        ?.let { FreedomSecurityHub.HttpResult(it.status, it.body, it.contentType) }
                clean.startsWith("/api/security/") && clean != "/api/security/handshake-verify" ->
                    securityHub.handlePublicRequest(method, clean, query, body, allowHandshakeVerify = false)
                else -> null
            }
        }
    }

    private fun liveOnlinePlayersSnapshot(): List<JSONObject> =
        stateProvider().players.map { p ->
            JSONObject()
                .put("username", p.name)
                .put("team", "")
                .put("ping_ms", 0)
                .put("dimension", "overworld")
                .put("online", true)
        }

    fun isRunning(): Boolean = adminListening.get() || running.get()

    // --- Secure tunnel: node <-> main hub over the public :7777 handler -----
    private fun tunnelSecretOk(provided: String): Boolean {
        if (!tunnelEnabledProvider()) return false
        val secret = tunnelSecretProvider().trim()
        if (secret.isEmpty()) return false
        return constantTimeEquals(provided.trim(), secret)
    }

    private fun parseCookies(cookieHeader: String?): Map<String, String> {
        if (cookieHeader.isNullOrBlank()) return emptyMap()
        return cookieHeader.split(';').mapNotNull { part ->
            val kv = part.trim().split('=', limit = 2)
            if (kv.size == 2) kv[0].trim() to kv[1].trim() else null
        }.toMap()
    }

    private fun tunnelCookieValue(headers: Map<String, String>, name: String): String {
        val raw = parseCookies(headers["cookie"])[name].orEmpty()
        if (raw.isEmpty()) return ""
        return try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (_: Exception) {
            raw
        }
    }

    private fun writeTunnelBytes(
        out: OutputStream,
        statusCode: Int,
        contentType: String,
        bytes: ByteArray,
        contentDisposition: String = "",
        setCookies: List<String> = emptyList()
    ) {
        val reason = when (statusCode) {
            200 -> "OK"; 201 -> "Created"; 204 -> "No Content"
            400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
            404 -> "Not Found"; 413 -> "Payload Too Large"
            500 -> "Internal Server Error"; 502 -> "Bad Gateway"
            503 -> "Service Unavailable"; 504 -> "Gateway Timeout"
            else -> "Status"
        }
        val headers = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType.ifBlank { "application/octet-stream" }).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            if (contentDisposition.isNotBlank()) append("Content-Disposition: ").append(contentDisposition).append("\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Content-Type, X-Pocket-Pin, X-Pocket-Agent, X-Admin-Password, X-Session-Token, X-Tunnel-Secret, Authorization\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            setCookies.forEach { append("Set-Cookie: ").append(it).append("\r\n") }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    private fun writeTunnelJson(out: OutputStream, statusCode: Int, body: String) {
        writeTunnelBytes(out, statusCode, "application/json", body.toByteArray(Charsets.UTF_8))
    }

    /**
     * Node -> main poll endpoint. Body: {node_id, node_name, responses:[...]}.
     * Completes any owner requests waiting on this node, then returns the
     * next queued requests for the node to execute against its LAN panel.
     */
    private fun handleTunnelSync(headers: Map<String, String>, body: String): Pair<String, String> {
        if (!tunnelEnabledProvider() || tunnelSecretProvider().trim().isEmpty()) {
            return "403 Forbidden" to """{"ok":false,"error":"Tunnel disabled on this hub"}"""
        }
        val provided = headers["x-tunnel-secret"]?.trim().orEmpty()
            .ifEmpty { headers["x-cluster-secret"]?.trim().orEmpty() }
        if (!tunnelSecretOk(provided)) {
            return "401 Unauthorized" to """{"ok":false,"error":"Invalid tunnel secret"}"""
        }
        val obj = try {
            JSONObject(body)
        } catch (_: Exception) {
            return "400 Bad Request" to """{"ok":false,"error":"Invalid JSON"}"""
        }
        val nodeId = sanitizeName(obj.optString("node_id", "").ifBlank { headers["x-node-id"].orEmpty() }).take(40)
        if (nodeId.isBlank()) {
            return "400 Bad Request" to """{"ok":false,"error":"Missing node_id"}"""
        }
        if (nodeRegistry.isBlocked(nodeId)) {
            return "403 Forbidden" to """{"ok":false,"error":"Node is blocked on this hub"}"""
        }
        val state = tunnelNodes.getOrPut(nodeId) { TunnelNodeState() }
        state.nodeName = obj.optString("node_name", "").take(80)
        state.lastSeenMs = System.currentTimeMillis()
        val statusSnap = obj.optJSONObject("status")
        nodeRegistry.touch(
            nodeId = nodeId,
            nodeName = state.nodeName,
            platform = obj.optString("platform", "").take(80),
            lanPanelUrl = obj.optString("panel_url", "").take(120),
            statusJson = statusSnap?.toString().orEmpty()
        )

        val responses = obj.optJSONArray("responses")
        if (responses != null) {
            for (i in 0 until responses.length()) {
                val r = responses.optJSONObject(i) ?: continue
                val reqId = r.optString("req_id", "")
                val future = state.pending[reqId] ?: continue
                val bytes = try {
                    Base64.decode(r.optString("body_b64", ""), Base64.NO_WRAP)
                } catch (_: Exception) {
                    ByteArray(0)
                }
                future.complete(
                    TunnelResponse(
                        status = r.optInt("status", 200),
                        contentType = r.optString("content_type", "application/json"),
                        body = bytes,
                        contentDisposition = r.optString("content_disposition", "")
                    )
                )
            }
        }

        val requests = JSONArray()
        while (true) {
            val next = state.queue.poll() ?: break
            try {
                requests.put(JSONObject(next))
            } catch (_: Exception) {}
        }
        val resp = JSONObject()
            .put("ok", true)
            .put("ts", System.currentTimeMillis() / 1000L)
            .put("nodes", tunnelNodes.size)
            .put("requests", requests)
            .toString()
        return "200 OK" to resp
    }

    /**
     * Owner -> node proxy. Handles /tunnel/&lt;node&gt;/... (first visit needs
     * ?key=&lt;tunnel secret&gt;, sets the session cookie) and, with that cookie,
     * the LAN panel's own root-absolute API calls. Returns false when the
     * request is not a tunnel request (normal public routing continues).
     */
    /** Fixed by APK flavor: "main" on the hub, "node" on node builds. */
    fun tunnelRole(): String = if (isNodeRole) "node" else "main"

    fun tunnelNodesSnapshot(): List<JSONObject> {
        val now = System.currentTimeMillis()
        val credMeta = try { nodeCredMetaProvider() } catch (_: Exception) { emptyMap() }
        return nodeRegistry.snapshot(now).map { snap ->
            val id = snap.optString("node_id", "")
            snap.put("pin_known", credMeta.containsKey(id))
            snap.put("pin_set_at_ms", credMeta[id] ?: 0L)
            snap.put("panel_path", "/tunnel/$id/")
            snap
        }
    }

    fun tunnelNodesUiList(): List<TunnelNodeUi> =
        nodeRegistry.snapshot().filter { !it.optBoolean("blocked", false) }.map { o ->
            TunnelNodeUi(
                nodeId = o.optString("node_id", ""),
                nodeName = o.optString("node_name", "").ifBlank { o.optString("node_id", "") },
                online = o.optBoolean("online", false),
                ageSecs = o.optLong("age_secs", 0L)
            )
        }

    fun hubCredentialsSnapshot(): JSONObject {
        if (isNodeRole) return JSONObject()
        return try {
            JSONObject()
                .put("ok", true)
                .put("admin_password", securityHub.getAdminPassword())
                .put("handshake_secret", securityHub.getHandshakeSecret())
                .put("allow_legacy_handshake", securityHub.isLegacyHandshakeAllowed())
                .put("public_api_port", securityHub.getPublicApiPort())
                .put("github_config_url", AppRole.githubConfigUrl)
                .put("tunnel_secret", tunnelSecretProvider())
                .put("tunnel_enabled", tunnelEnabledProvider())
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private class TunnelException(val statusCode: Int, message: String) : Exception(message)

    /**
     * Queues one request for a node and waits for its tunnel response.
     * Used by the hub panel proxy and by the node commander endpoints.
     */
    private fun enqueueTunnelRequest(
        nodeId: String,
        method: String,
        path: String,
        query: String,
        headers: Map<String, String>,
        body: ByteArray
    ): TunnelResponse {
        val cleanId = sanitizeName(nodeId).take(40)
        if (nodeRegistry.isBlocked(cleanId)) {
            throw TunnelException(403, "Node '$cleanId' is blocked on this hub.")
        }
        val state = tunnelNodes[cleanId]
            ?: throw TunnelException(404, "Node '$cleanId' is not connected to this hub right now.")
        if (System.currentTimeMillis() - state.lastSeenMs > 180_000L) {
            throw TunnelException(404, "Node '$cleanId' is not connected to this hub right now.")
        }
        if (state.queue.size >= 100) {
            throw TunnelException(503, "Node tunnel queue is full, try again shortly.")
        }
        val reqId = java.util.UUID.randomUUID().toString()
        val future = CompletableFuture<TunnelResponse>()
        state.pending[reqId] = future
        val fwdHeaders = JSONObject()
        for (h in listOf("content-type", "x-requested-with")) {
            val v = headers[h]
            if (!v.isNullOrBlank()) fwdHeaders.put(h, v)
        }
        val reqJson = JSONObject()
            .put("req_id", reqId)
            .put("method", method)
            .put("path", path)
            .put("query", query)
            .put("headers", fwdHeaders)
            .put("body_b64", Base64.encodeToString(body, Base64.NO_WRAP))
        state.queue.add(reqJson.toString())
        return try {
            future.get(65, TimeUnit.SECONDS)
        } catch (_: Exception) {
            throw TunnelException(504, "Node '$cleanId' did not answer in time (it may be offline or busy).")
        } finally {
            state.pending.remove(reqId)
        }
    }

    private fun injectTunnelShim(html: String, nodeId: String): String {
        if (html.contains("__freedomTunnelShim")) return html
        val base = "/tunnel/$nodeId"
        val script = "<script>(function(){/*__freedomTunnelShim*/var B=\"$base\";" +
            "function fix(u){if(typeof u!==\"string\")return u;if(u.charAt(0)===\"/\"&&u.charAt(1)!==\"/\"&&u.indexOf(B+\"/\")!==0&&u!==B){return B+u;}return u;}" +
            "var of=window.fetch;window.fetch=function(u,o){if(typeof u===\"string\")u=fix(u);return of.call(this,u,o);};" +
            "var ox=XMLHttpRequest.prototype.open;XMLHttpRequest.prototype.open=function(m,u){var a=[m,fix(u)];for(var i=2;i<arguments.length;i++)a.push(arguments[i]);return ox.apply(this,a);};" +
            "var ow=window.open;window.open=function(u){return ow.call(window,fix(u));};" +
            "function fixEl(e){if(!e||!e.getAttribute)return;var upd=false;['src','href','action'].forEach(function(attr){var a=e.getAttribute(attr);if(!a)return;var n=fix(a);if(n!==a){e.setAttribute(attr,n);upd=true;}});if(upd&&e.tagName==='A'){e.setAttribute('data-tn','1');}}" +
            "document.addEventListener(\"click\",function(ev){var a=ev.target&&ev.target.closest?ev.target.closest(\"a[href]\"):null;if(a){var h=a.getAttribute(\"href\");var n=fix(h);if(n!==h)a.setAttribute(\"href\",n);}},true);" +
            "document.addEventListener(\"DOMContentLoaded\",function(){document.querySelectorAll(\"a[href],img[src],iframe[src],form[action]\").forEach(fixEl);" +
            "var mo=new MutationObserver(function(ms){ms.forEach(function(m){if(m.type===\"attributes\"){fixEl(m.target);}else if(m.addedNodes){m.addedNodes.forEach(function(n){if(n.nodeType===1){fixEl(n);if(n.querySelectorAll)n.querySelectorAll(\"a[href],img[src],iframe[src],form[action]\").forEach(fixEl);}});}});});" +
            "mo.observe(document.documentElement,{subtree:true,childList:true,attributes:true,attributeFilter:[\"src\",\"href\",\"action\"]});});})();</script>"
        val idx = html.indexOf("<head>", ignoreCase = true)
        return if (idx >= 0) html.substring(0, idx + 6) + script + html.substring(idx + 6) else script + html
    }

    /**
     * Hub -> node panel proxy: /tunnel/<node>/... Requests are authenticated by a
     * one-time login ticket (minted by the owner-authenticated hub API) that is
     * exchanged for an HttpOnly path-scoped session cookie, or by the hub tunnel
     * secret header for API callers. The browser never sees the tunnel secret.
     * Returns false when the request is not a tunnel request.
     */
    private fun tryHandleTunnelProxy(
        out: OutputStream,
        method: String,
        path: String,
        query: String,
        headers: Map<String, String>,
        body: ByteArray
    ): Boolean {
        if (isNodeRole) return false
        val segments = path.split("/").filter { it.isNotEmpty() }
        if (segments.firstOrNull() != "tunnel" || segments.size < 2) return false
        val nodeId = sanitizeName(segments[1]).take(40)
        val proxiedPath = "/" + segments.drop(2).joinToString("/")
        if (nodeId.isBlank()) return false
        val secret = tunnelSecretProvider().trim()
        if (!tunnelEnabledProvider() || secret.isEmpty()) {
            writeTunnelJson(out, 403, """{"ok":false,"error":"Tunnel disabled on this hub"}""")
            return true
        }
        if (nodeRegistry.isBlocked(nodeId)) {
            writeTunnelJson(out, 403, """{"ok":false,"error":"This node is blocked on the hub."}""")
            return true
        }
        val ticket = queryParam(query, "ticket").orEmpty()
        val forwardedQuery = query.split('&').filter { part ->
            val k = part.substringBefore('=')
            k.isNotBlank() && k != "ticket" && k != "key"
        }.joinToString("&")
        var setCookies: List<String> = emptyList()
        var authed = false
        if (ticket.isNotBlank()) {
            val ticketNode = tunnelAccess.redeemTicket(ticket)
            if (ticketNode == null || ticketNode != nodeId) {
                writeTunnelJson(out, 401, """{"ok":false,"error":"This panel link expired. Open the node again from the hub."}""")
                return true
            }
            val sessionToken = tunnelAccess.createSession(nodeId)
            setCookies = listOf(
                "tunnel_session=$sessionToken; Path=/tunnel/$nodeId; Max-Age=43200; HttpOnly; SameSite=Lax"
            )
            authed = true
        } else {
            val cookieSession = tunnelCookieValue(headers, "tunnel_session")
            val headerSecret = headers["x-tunnel-secret"]?.trim().orEmpty()
                .ifEmpty { headers["x-cluster-secret"]?.trim().orEmpty() }
            val sessionOk = tunnelAccess.validateSession(cookieSession, nodeId)
            val headerOk = headerSecret.isNotEmpty() && tunnelSecretOk(headerSecret)
            authed = sessionOk || headerOk
        }
        if (!authed) {
            writeTunnelJson(out, 401, """{"ok":false,"error":"Not signed in to this node. Open the node panel from the hub."}""")
            return true
        }
        return try {
            val resp = enqueueTunnelRequest(nodeId, method, proxiedPath, forwardedQuery, headers, body)
            val isHtml = resp.contentType.lowercase().contains("text/html")
            if (isHtml && resp.status in 200..299) {
                val html = String(resp.body, Charsets.UTF_8)
                val shimmed = injectTunnelShim(html, nodeId).toByteArray(Charsets.UTF_8)
                writeTunnelBytes(out, resp.status, resp.contentType, shimmed, resp.contentDisposition, setCookies)
            } else {
                writeTunnelBytes(out, resp.status, resp.contentType, resp.body, resp.contentDisposition, setCookies)
            }
            true
        } catch (e: TunnelException) {
            try {
                writeTunnelJson(out, e.statusCode, JSONObject().put("ok", false).put("error", e.message).toString())
            } catch (_: Exception) {}
            true
        } catch (_: Exception) {
            try {
                writeTunnelJson(out, 500, """{"ok":false,"error":"Tunnel proxy error"}""")
            } catch (_: Exception) {}
            true
        }
    }

    @Synchronized
    fun start() {
        val desiredPort = portProvider()
        if (running.get() && currentPort == desiredPort) return
        stop()

        running.set(true)
        adminListening.set(true)
        currentPort = desiredPort
        val publicApiPort = if (isNodeRole) 0 else securityHub.getPublicApiPort()
        listenerPool.execute {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("0.0.0.0", desiredPort))
                ss.soTimeout = 500
                serverSocket = ss

                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    try {
                        adminPool.execute { handleClient(client) }
                    } catch (_: RejectedExecutionException) {
                        try {
                            client.use { s ->
                                writeResponse(s.getOutputStream(), "503 Service Unavailable", "application/json", """{"ok":false,"error":"Admin panel busy"}""")
                            }
                        } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.w("RemoteWebServer", "Admin panel failed to bind :$desiredPort: ${e.message}")
            } finally {
                adminListening.set(false)
                try { serverSocket?.close() } catch (_: Exception) {}
                serverSocket = null
            }
        }

        // Public-safe Launcher Security API (:7777 TCP/UDP) — accepts public traffic ONLY for /api/security/* (NEVER admin UI/routes)
        // Node phones skip it entirely: launcher reports go to the main hub, and
        // no launcher listener/details run on nodes. The tunnel poller is outbound.
        val isNodeMode = isNodeRole
        if (!isNodeMode) listenerPool.execute {
            try {
                val pss = ServerSocket()
                pss.reuseAddress = true
                pss.bind(InetSocketAddress("0.0.0.0", publicApiPort))
                pss.soTimeout = 500
                publicSecuritySocket = pss

                while (running.get()) {
                    val client = try {
                        pss.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    try {
                        publicSecurityPool.execute { handlePublicSecurityClient(client, publicApiPort) }
                    } catch (_: RejectedExecutionException) {
                        try {
                            client.use { s ->
                                writeResponse(s.getOutputStream(), "503 Service Unavailable", "application/json", """{"ok":false,"error":"Server busy"}""", corsOrigin = "*")
                            }
                        } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.w("RemoteWebServer", "Public TCP API failed to bind :$publicApiPort: ${e.message}")
            } finally {
                try { publicSecuritySocket?.close() } catch (_: Exception) {}
                publicSecuritySocket = null
            }
        }

        // Public-safe Launcher Security UDP Game-Packet API (:7777 UDP) — Playit.gg free UDP tunnel compatible
        if (!isNodeMode) listenerPool.execute {
            try {
                val udp = DatagramSocket(null)
                udp.reuseAddress = true
                udp.bind(InetSocketAddress("0.0.0.0", publicApiPort))
                udp.soTimeout = 500
                publicSecurityUdpSocket = udp

                val rxBuf = ByteArray(2048)
                while (running.get()) {
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    try {
                        udp.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    val remoteAddr = pkt.address ?: continue
                    val remotePort = pkt.port
                    val remoteIp = remoteAddr.hostAddress ?: "unknown"
                    if (!allowPublicRate("udp:$remoteIp", 4800L)) continue
                    val copy = pkt.data.copyOf(pkt.length)
                    try {
                        publicSecurityPool.execute {
                            try {
                                val replies = securityHub.handleUdpPacketMulti(copy, copy.size, "$remoteIp:$remotePort")
                                for (i in replies.indices) {
                                    if (!running.get()) break
                                    val reply = replies[i]
                                    udp.send(DatagramPacket(reply, reply.size, remoteAddr, remotePort))
                                    if (replies.size > 1 && i + 1 < replies.size) {
                                        Thread.sleep(2L)
                                    }
                                }
                            } catch (_: Exception) {}
                        }
                    } catch (_: RejectedExecutionException) {
                        // Drop silently under extreme load to avoid UDP amplification
                    }
                }
            } catch (e: Exception) {
                Log.w("RemoteWebServer", "Public UDP API failed to bind :$publicApiPort: ${e.message}")
            } finally {
                try { publicSecurityUdpSocket?.close() } catch (_: Exception) {}
                publicSecurityUdpSocket = null
            }
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        adminListening.set(false)
        if (!isNodeRole) securityHub.flushNow()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { publicSecuritySocket?.close() } catch (_: Exception) {}
        publicSecuritySocket = null
        try { publicSecurityUdpSocket?.close() } catch (_: Exception) {}
        publicSecurityUdpSocket = null
    }

    private fun allowPublicRate(remoteIp: String, limit: Long = 180L): Boolean {
        val nowSec = System.currentTimeMillis() / 1000L
        if (publicRateMap.size > 4096) {
            val it = publicRateMap.entries.iterator()
            while (it.hasNext()) {
                val b = it.next().value
                val expired = synchronized(b) { nowSec - b[0] >= 60L }
                if (expired) it.remove()
            }
            if (publicRateMap.size > 8192) {
                val toDrop = publicRateMap.size - 4096
                val it2 = publicRateMap.entries.iterator()
                var dropped = 0
                while (it2.hasNext() && dropped < toDrop) {
                    it2.next()
                    it2.remove()
                    dropped++
                }
            }
        }
        val bucket = publicRateMap.computeIfAbsent(remoteIp) { longArrayOf(nowSec, 0L) }
        synchronized(bucket) {
            if (nowSec - bucket[0] >= 60L) {
                bucket[0] = nowSec
                bucket[1] = 1L
                return true
            }
            bucket[1]++
            return bucket[1] <= limit
        }
    }

    private fun handlePublicSecurityClient(socket: Socket, publicApiPort: Int) {
        socket.use { s ->
            val out = try { s.getOutputStream() } catch (_: Exception) { return }
            try {
                s.soTimeout = 10000
                val remoteIp = s.inetAddress?.hostAddress ?: "unknown"
                if (!allowPublicRate(remoteIp)) {
                    writeResponse(out, "429 Too Many Requests", "application/json", """{"ok":false,"error":"Rate limit exceeded"}""", corsOrigin = "*")
                    return
                }
                val input = BufferedInputStream(s.getInputStream())
                val rawHeader = readHeaders(input)
                if (rawHeader.isNullOrBlank()) {
                    writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Empty or invalid HTTP header"}""", corsOrigin = "*")
                    return
                }
                val lines = rawHeader.replace("\r\n", "\n").split("\n").filter { it.isNotBlank() }
                val requestParts = lines.firstOrNull()?.split(" ") ?: run {
                    writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Malformed request line"}""", corsOrigin = "*")
                    return
                }
                if (requestParts.size < 2) {
                    writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Malformed request line"}""", corsOrigin = "*")
                    return
                }
                val method = requestParts[0].uppercase()
                val fullPath = requestParts[1]
                val path = fullPath.substringBefore('?')
                val query = fullPath.substringAfter('?', "")

                if (method == "OPTIONS") {
                    writeResponse(out, "204 No Content", "text/plain", "", corsOrigin = "*")
                    return
                }

                val headers = mutableMapOf<String, String>()
                for (line in lines.drop(1)) {
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }

                val maxBody = if (path == "/api/security/tunnel-sync" || path.startsWith("/tunnel/")) 4_194_304 else 524_288
                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, maxBody) ?: 0
                val bodyBytes = ByteArray(contentLength)
                var offset = 0
                while (offset < contentLength) {
                    val n = input.read(bodyBytes, offset, contentLength - offset)
                    if (n <= 0) break
                    offset += n
                }
                val body = String(bodyBytes, 0, offset, Charsets.UTF_8).trim()

                if (method == "GET" && path == "/health") {
                    writeResponse(out, "200 OK", "application/json", """{"ok":true,"service":"freedom-security-public","port":$publicApiPort}""", corsOrigin = "*")
                    return
                }

                // Secure tunnel (node poll + owner proxy to the node's own
                // LAN panel). Backend only — the LAN panel UI is unchanged.
                if (method == "POST" && path == "/api/security/tunnel-sync") {
                    val (status, respBody) = handleTunnelSync(headers, body)
                    writeResponse(out, status, "application/json", respBody, corsOrigin = "*")
                    return
                }
                if (tryHandleTunnelProxy(out, method, path, query, headers, bodyBytes)) {
                    return
                }

                if (path.startsWith("/api/security/")) {
                    val res = securityHub.handlePublicRequest(method, path, query, body, allowHandshakeVerify = false)
                    if (res != null) {
                        writeResponse(out, res.status, res.contentType, res.body, corsOrigin = "*")
                        return
                    }
                }

                // /api/economy/* is intentionally NOT served on the public :7777 TCP listener.
                // Economy routes stay on LAN :8088 and the signed UDP API proxy only.
                if (path.startsWith("/api/features/")) {
                    val res = featuresHub.handlePublicRequest(method, path, query, body, headers)
                    if (res != null) {
                        writeResponse(out, res.status, res.contentType, res.body, corsOrigin = "*")
                        return
                    }
                }

                writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"Not found"}""", corsOrigin = "*")
            } catch (_: Exception) {
                try { writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Internal error"}""", corsOrigin = "*") } catch (_: Exception) {}
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val out = try { s.getOutputStream() } catch (_: Exception) { return }
            try {
                if (!PasswordHasher.isLanSubnetIp(s.inetAddress)) {
                    writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"LAN subnets only"}""")
                    return
                }

                s.soTimeout = 15000
                val input = BufferedInputStream(s.getInputStream())
                val rawHeader = readHeaders(input)
                if (rawHeader.isNullOrBlank()) {
                    writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Empty or invalid HTTP header"}""")
                    return
                }
                val lines = rawHeader.replace("\r\n", "\n").split("\n").filter { it.isNotBlank() }
                val requestParts = lines.firstOrNull()?.split(" ") ?: run {
                    writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Malformed request line"}""")
                    return
                }
                if (requestParts.size < 2) {
                    writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Malformed request line"}""")
                    return
                }
                val method = requestParts[0].uppercase()
                val fullPath = requestParts[1]
                val path = fullPath.substringBefore('?')
                val query = fullPath.substringAfter('?', "")

                val headers = mutableMapOf<String, String>()
                for (line in lines.drop(1)) {
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val corsOrigin = resolveAdminCorsOrigin(headers["origin"], headers["host"])

                if (method == "OPTIONS") {
                    writeResponse(out, "204 No Content", "text/plain", "", corsOrigin)
                    return
                }

                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 33_554_432) ?: 0
                val bodyBytes = ByteArray(contentLength)
                var offset = 0
                while (offset < contentLength) {
                    val n = input.read(bodyBytes, offset, contentLength - offset)
                    if (n <= 0) break
                    offset += n
                }
                val body = String(bodyBytes, 0, offset, Charsets.UTF_8).trim()

                // Hub -> node panel proxy (/tunnel/<node>/...).
                if (tryHandleTunnelProxy(out, method, path, query, headers, bodyBytes)) return

                // Panel login endpoints (challenge-response + session cookie).
                if (path.startsWith("/api/auth/")) {
                    if (handleAuthEndpoint(out, method, path, headers, body, corsOrigin)) return
                    writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"not found"}""", corsOrigin)
                    return
                }

                if (path == "/health") {
                    val st = stateProvider()
                    val hJson = JSONObject()
                        .put("ok", true)
                        .put("service", "pumpkinpocket-web")
                        .put("version", org.pumpkinpocket.BuildConfig.VERSION_NAME)
                        .put("binary_source", st.binarySource)
                        .put("ui_source", st.uiSource)
                        .toString()
                    writeResponse(out, "200 OK", "application/json", hJson)
                    return
                }

                if (method == "GET" && !path.startsWith("/api/")) {
                    val uiDir = uiDirProvider()
                    val rel = if (path == "/" || path == "") "index.html" else path.removePrefix("/")
                    if (uiDir != null && uiDir.exists()) {
                        val baseCanon = uiDir.canonicalPath
                        val target = java.io.File(uiDir, rel)
                        if (target.exists() && target.isFile && target.canonicalPath.startsWith(baseCanon + File.separator)) {
                            writeBytesResponse(out, "200 OK", guessMime(target.name), target.readBytes(), corsOrigin)
                            return
                        }
                    }
                    if (path == "/perf") {
                        writeResponse(out, "200 OK", "text/html; charset=utf-8", PERF_DASHBOARD_HTML, corsOrigin)
                        return
                    }
                    if (path == "/security" || path == "/security-tab.html") {
                        if (isNodeRole) {
                            writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"not found"}""", corsOrigin)
                            return
                        }
                        if (uiDir != null && uiDir.exists()) {
                            val baseCanon = uiDir.canonicalPath
                            val secFile = java.io.File(uiDir, "security-tab.html")
                            if (secFile.exists() && secFile.isFile && secFile.canonicalPath.startsWith(baseCanon + File.separator)) {
                                writeBytesResponse(out, "200 OK", "text/html; charset=utf-8", secFile.readBytes(), corsOrigin)
                                return
                            }
                        }
                        val secBundled = bundledSecurityUiProvider()
                        if (secBundled != null && secBundled.isNotEmpty()) {
                            writeBytesResponse(out, "200 OK", "text/html; charset=utf-8", secBundled, corsOrigin)
                            return
                        }
                    }
                    if (path == "/" || path == "/index.html") {
                        val bundled = bundledUiProvider()
                        if (bundled != null && bundled.isNotEmpty()) {
                            writeBytesResponse(out, "200 OK", "text/html; charset=utf-8", bundled, corsOrigin)
                            return
                        }
                        writeResponse(out, "200 OK", "text/html; charset=utf-8", DASHBOARD_HTML, corsOrigin)
                        return
                    }
                }

                // Launcher security endpoints exist on the hub only. Nodes 404 them.
                if (isNodeRole && (path.startsWith("/api/security/") || path.startsWith("/api/admin/security/"))) {
                    writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"not found"}""", corsOrigin)
                    return
                }

                // Public launcher security endpoints on LAN (:8088) — handshake-verify restricted to loopback 127.0.0.1 / ::1
                if (path.startsWith("/api/security/")) {
                    val isLoopback = s.inetAddress?.isLoopbackAddress == true
                    val res = securityHub.handlePublicRequest(method, path, query, body, allowHandshakeVerify = isLoopback)
                    if (res != null) {
                        writeResponse(out, res.status, res.contentType, res.body, corsOrigin)
                        return
                    }
                }

                // Public Phase 2 economy & P2P trade endpoints on LAN (:8088)
                if (path.startsWith("/api/economy/")) {
                    val res = economyHub.handlePublicRequest(method, path, query, body, headers)
                    if (res != null) {
                        writeResponse(out, res.status, res.contentType, res.body, corsOrigin)
                        return
                    }
                }

                // Public Phase 3 feature endpoints on LAN (:8088); achievement/award requires LAN admin/agent auth below
                val cleanFeaturePath = path.trimEnd('/').ifEmpty { "/" }
                if (path.startsWith("/api/features/") && cleanFeaturePath != "/api/features/achievement/award") {
                    val res = featuresHub.handlePublicRequest(method, path, query, body, headers)
                    if (res != null) {
                        writeResponse(out, res.status, res.contentType, res.body, corsOrigin)
                        return
                    }
                }

                val (saltHex, hashHex) = hashProvider()
                val agentSecret = agentSecretProvider()
                val bearerToken = headers["authorization"]
                    ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                    ?.substring(7)
                    ?.trim()
                val queryPin = query.split('&').firstNotNullOfOrNull {
                    val kv = it.split('=', limit = 2)
                    if (kv.size == 2 && kv[0] == "pin") java.net.URLDecoder.decode(kv[1], "UTF-8") else null
                }
                val providedPin = headers["x-pocket-pin"] ?: bearerToken ?: queryPin ?: ""
                val agentHeader = headers["x-pocket-agent"].orEmpty()
                val agentAuthOk = agentSecret.isNotBlank() && (
                    constantTimeEquals(agentHeader, agentSecret) ||
                        (bearerToken != null && constantTimeEquals(bearerToken, agentSecret))
                    )
                val pinAuthOk = providedPin.isNotEmpty() && PasswordHasher.verify(providedPin, saltHex, hashHex)
                val cookieSession = sessionStore.validate(rawSessionCookie(headers))
                val headerAuthOk = pinAuthOk || agentAuthOk
                val isOwner = headerAuthOk || (cookieSession != null && cookieSession.role == "owner")
                val matchedStaff = when {
                    isOwner -> null
                    cookieSession != null && cookieSession.role == "staff" ->
                        cookieSession.name to cookieSession.tabs
                    providedPin.isNotEmpty() -> verifyStaffPin(providedPin)
                    else -> null
                }
                // Failed-auth rate limiting (applies to header PIN and header staff PIN guesses).
                val authRateKeys = listOf(if (isNodeRole) "global-node" else "global-hub")
                if (!isOwner && matchedStaff == null && !path.startsWith("/api/admin/")) {
                    val lockMs = authRateLimiter.lockRemainingMs(authRateKeys)
                    if (lockMs > 0L) {
                        val secs = ((lockMs + 999) / 1000).coerceAtLeast(1)
                        writeResponse(out, "429 Too Many Requests", "application/json",
                            JSONObject().put("ok", false).put("error", "Too many attempts. Wait ${secs}s.").toString(), corsOrigin)
                        return
                    }
                }
                if (isOwner) authRateLimiter.recordSuccess(authRateKeys)
                else if (path != "/api/status" && path != "/api/icon" && providedPin.isNotEmpty()) authRateLimiter.recordFailure(authRateKeys)
                // CSRF: cookie-session auth on state-changing requests requires the custom header.
                if (cookieSession != null && !headerAuthOk && method in setOf("POST", "PUT", "PATCH", "DELETE")) {
                    val xrw = headers["x-requested-with"].orEmpty()
                    val originOk = headers["origin"].isNullOrBlank() || corsOrigin != null
                    if (!xrw.equals("FreedomPanel", ignoreCase = true) || !originOk) {
                        writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"CSRF check failed"}""", corsOrigin)
                        return
                    }
                }

                // Admin AI Agents endpoints (/api/admin/ai/*) — LAN-only (:8088) + owner/admin auth
                if (path == "/api/admin/ai" || path.startsWith("/api/admin/ai/")) {
                    if (!adminPasswordOk(headers, isOwner)) {
                        writeResponse(out, "401 Unauthorized", "application/json", """{"ok":false,"error":"Unauthorized"}""", corsOrigin)
                        return
                    }
                    val res = aiHub.handleAdminRequest(method, path, body)
                    if (res != null) {
                        writeResponse(out, res.status, res.contentType, res.body, corsOrigin)
                        return
                    }
                    writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"Not found"}""", corsOrigin)
                    return
                }

                // Admin Security & Launcher endpoints (/api/admin/security/*) — LAN-only + owner PIN / X-Admin-Password (or staff with "security" tab for read-only GET)
                if (path.startsWith("/api/admin/security/")) {
                    val staffSecurityReadOk = matchedStaff != null && "security" in matchedStaff.second && method == "GET"
                    if (!staffSecurityReadOk && !adminPasswordOk(headers, isOwner)) {
                        writeResponse(out, "401 Unauthorized", "application/json", """{"ok":false,"error":"Unauthorized"}""", corsOrigin)
                        return
                    }
                    val res = securityHub.handleAdminRequest(method, path, query, body)
                    if (res != null) {
                        writeResponse(out, res.status, res.contentType, res.body, corsOrigin)
                        return
                    }
                    writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"Not found"}""", corsOrigin)
                    return
                }

                // Manual Event & Auto-Mod admin endpoints (/api/admin/events/*) — strictly LAN :8088 only
                if (path.startsWith("/api/admin/events/")) {
                    if (!adminPasswordOk(headers, isOwner)) {
                        writeResponse(out, "401 Unauthorized", "application/json", """{"ok":false,"error":"Unauthorized"}""", corsOrigin)
                        return
                    }
                    val res = featuresHub.handleAdminEventsRequest(method, path, body)
                    if (res != null) {
                        writeResponse(out, res.status, res.contentType, res.body, corsOrigin)
                        return
                    }
                    writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"Not found"}""", corsOrigin)
                    return
                }

                // Achievement award endpoint — LAN admin or trusted local hook (agent secret / owner PIN / X-Admin-Password)
                if (cleanFeaturePath == "/api/features/achievement/award") {
                    if (!adminPasswordOk(headers, isOwner)) {
                        writeResponse(out, "401 Unauthorized", "application/json", """{"ok":false,"error":"Unauthorized"}""", corsOrigin)
                        return
                    }
                    val res = featuresHub.handleAwardAchievement(method, body)
                    writeResponse(out, res.status, res.contentType, res.body, corsOrigin)
                    return
                }

                if (!isOwner && matchedStaff == null) {
                    writeResponse(out, "401 Unauthorized", "application/json", """{"ok":false,"error":"Invalid PIN/password"}""", corsOrigin)
                    return
                }

                val authRole = if (isOwner) "owner" else "staff"
                val authName = if (isOwner) "Owner" else matchedStaff!!.first
                val allTabs = if (isNodeRole) ALL_TABS - setOf("security", "nodes") else ALL_TABS
                val allowedTabs = if (isOwner) allTabs else matchedStaff!!.second
                val route = "$method $path"

                if (isNodeRole && (path.startsWith("/api/admin/tunnel/") || path.startsWith("/api/admin/hub/"))) {
                    writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"not found"}""", corsOrigin)
                    return
                }
                if (route == "POST /api/auth/revoke-all") {
                    sessionStore.revokeAll()
                    writeResponse(out, "200 OK", "application/json", """{"ok":true}""", corsOrigin)
                    return
                }

                if (!isOwner && !isRouteAllowed(route, allowedTabs)) {
                    writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"Staff PIN does not have permission for this action"}""")
                    return
                }

                when (route) {
                    "GET /api/status" -> {
                        val st = stateProvider()
                        val effectiveState = if (st.msmpConnected && st.runState == ServerRunState.STARTING) {
                            ServerRunState.RUNNING.name
                        } else st.runState.name
                        val json = JSONObject()
                            .put("ok", true)
                            .put("version", org.pumpkinpocket.BuildConfig.VERSION_NAME)
                            .put("version_code", org.pumpkinpocket.BuildConfig.VERSION_CODE)
                            .put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                            .put("android_version", Build.VERSION.RELEASE)
                            .put("device_abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown")
                            .put("app_uptime_secs", uptimeSecsProvider())
                            .put("crash_auto_restart", st.settings.crashAutoRestart)
                            .put("storage_free_mb", runCatching {
                                val stFs = StatFs((serverDirProvider() ?: java.io.File("/data")).path)
                                stFs.availableBytes / (1024L * 1024L)
                            }.getOrDefault(0L))
                            .put("storage_total_mb", runCatching {
                                val stFs = StatFs((serverDirProvider() ?: java.io.File("/data")).path)
                                stFs.totalBytes / (1024L * 1024L)
                            }.getOrDefault(0L))
                            .put("auth_role", authRole)
                            .put("app_role", if (isNodeRole) "node" else "hub")
                            .put("auth_name", authName)
                            .put("allowed_tabs", JSONArray(allowedTabs.toList()))
                            .put("uptime_secs", uptimeSecsProvider())
                            .put("crash_auto_restart", st.settings.crashAutoRestart)
                            .put("scheduled_restart_hours", st.settings.scheduledRestartHours)
                            .put("auto_backup_enabled", st.settings.autoBackupEnabled)
                            .put("auto_backup_interval_hours", st.settings.autoBackupIntervalHours)
                            .put("binary_source", st.binarySource)
                            .put("ui_source", st.uiSource)
                            .put("hot_swap_available", st.hotSwapAvailable)
                            .put("state", effectiveState)
                            .put("abi", st.deviceAbi)
                            .put("wasm_supported", st.wasmSupported)
                            .put("perf_mode", st.settings.perfMode)
                            .put("events_enabled", st.settings.eventsEnabled)
                            .put("events_auto_trigger", st.settings.eventsAutoTrigger)
                            .put("multiversion_enabled", st.settings.multiversionEnabled)
                            .put("java_versions", if (st.settings.multiversionEnabled) "1.7.2 - 26.4.1" else "26.4.1")
                            .put("bedrock_version", "1.26.70 (NetherNet)")
                            .put("online_players", st.onlinePlayers)
                            .put("max_players", st.settings.maxPlayers)
                            .put("tps", st.tps.toDouble())
                            .put("mspt", st.mspt.toDouble())
                            .put("server_rss_mb", st.serverRssMb)
                            .put("ram_available_mb", st.ramAvailableMb)
                            .put("ram_total_mb", st.ramTotalMb)
                            .put("cpu_load", st.cpuLoadPercent.toDouble())
                            .put("temp_c", st.batteryTempC.toDouble())
                            .put("view_distance", st.effectiveViewDistance)
                            .put("simulation_distance", st.effectiveSimulationDistance)
                            .put("mob_cap_per_player", st.effectiveMobCap)
                            .put("anti_xray", st.settings.antiXrayEnabled)
                            .put("ear_enabled", st.settings.earEnabled)
                            .put("cracked_java", !st.settings.javaOnlineMode)
                            .put("cracked_bedrock", !st.settings.bedrockOnlineMode)
                            .put("java_lan", "${st.lanIp}:${st.settings.javaPort}")
                            .put("bedrock_lan", "${st.lanIp}:${st.settings.bedrockPort}")
                            .put("playit_status", st.playit.status)
                            .put("playit_claim_url", st.playit.claimUrl)
                            .put("playit_java", st.playit.javaPublicAddress)
                            .put("playit_bedrock", st.playit.bedrockPublicAddress)
                            .put("public_ip", st.playit.publicIp)
                            .put("pregen", JSONObject()
                                .put("running", st.pregen.running)
                                .put("paused", st.pregen.paused)
                                .put("dimension", st.pregen.dimension)
                                .put("done", st.pregen.doneChunks)
                                .put("total", st.pregen.totalChunks)
                                .put("percent", st.pregen.percent.toDouble())
                                .put("chunks_per_sec", st.pregen.chunksPerSec.toDouble())
                                .put("eta_secs", st.pregen.etaSecs)
                                .put("world_size_mb", st.pregen.worldSizeMb.toDouble())
                            )
                            .put("pending_owners", JSONArray(st.pendingOwners.map {
                                JSONObject().put("username", it.username).put("ip", it.ip)
                            }))
                            .put("players", JSONArray(st.players.map {
                                JSONObject().put("name", it.name).put("edition", it.edition).put("ip", it.ip)
                                    .put("has_pin", it.hasPin).put("frozen", it.frozen).put("muted", it.muted)
                            }))
                            .put("events", JSONArray(st.events.map {
                                JSONObject().put("id", it.id).put("name", it.name).put("trigger", it.trigger)
                                    .put("auto_start", it.autoStart).put("active", it.active).put("paused", it.paused)
                            }))
                            .put("features", JSONArray(st.features.map {
                                JSONObject().put("id", it.id).put("name", it.name).put("enabled", it.enabled)
                                    .put("commands", JSONArray(it.commands)).put("error_count", it.errorCount)
                            }))
                            .put("backups", JSONArray(st.backups.map {
                                JSONObject().put("name", it.fileName).put("size_kb", it.sizeBytes / 1024)
                            }))
                            .put("logs", JSONArray(st.logs.takeLast(250)))
                        if (!isNodeRole) json.put("tunnel_role", "main")
                        writeResponse(out, "200 OK", "application/json", json.toString())
                    }
                    "GET /api/admin/update" -> {
                        val cfgUrl = AppRole.githubConfigUrl.replace("nodes.json", "config.json")
                        val res = JSONObject()
                        try {
                            val conn = (URL(cfgUrl).openConnection() as HttpURLConnection).apply {
                                connectTimeout = 5000
                                readTimeout = 5000
                                requestMethod = "GET"
                                setRequestProperty("Accept", "application/json")
                            }
                            try {
                                if (conn.responseCode == 200) {
                                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                                    val cfg = JSONObject(body)
                                    res.put("ok", true)
                                        .put("latest_version_name", cfg.optString("latest_version_name", ""))
                                        .put("latest_version_code", cfg.optInt("latest_version_code", 0))
                                        .put("min_supported_version_code", cfg.optInt("min_supported_version_code", 0))
                                        .put("maintenance", cfg.optBoolean("maintenance", false))
                                        .put("maintenance_message", cfg.optString("maintenance_message", ""))
                                        .put("announcement", cfg.optString("announcement", ""))
                                        .put("update_changelog", cfg.optString("update_changelog", ""))
                                        .put("apk_download_url", cfg.optString("direct_apk_url", ""))
                                        .put("kill_switch", cfg.optBoolean("kill_switch", false))
                                        .put("kill_switch_message", cfg.optString("kill_switch_message", ""))
                                } else {
                                    res.put("ok", false).put("error", "HTTP ${conn.responseCode}")
                                }
                            } finally {
                                conn.disconnect()
                            }
                        } catch (e: Exception) {
                            res.put("ok", false).put("error", e.message ?: "network error")
                        }
                        writeResponse(out, "200 OK", "application/json", res.toString())
                    }
                    "GET /api/admin/tunnel/nodes" -> {
                        val arr = JSONArray()
                        tunnelNodesSnapshot().forEach { arr.put(it) }
                        val json = JSONObject()
                            .put("ok", true)
                            .put("role", "main")
                            .put("count", arr.length())
                            .put("online_count", tunnelNodesSnapshot().count { it.optBoolean("online", false) })
                            .put("github_config_url", AppRole.githubConfigUrl)
                            .put("nodes", arr)
                            .toString()
                        writeResponse(out, "200 OK", "application/json", json)
                    }
                    "POST /api/admin/tunnel/command" -> {
                        val obj = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                        val nodeId = obj.optString("node_id", "").trim()
                        val action = obj.optString("action", "").trim().lowercase()
                        val command = obj.optString("command", "").trim()
                        val nodeName = obj.optString("name", "").trim()
                        val allowedActions = setOf(
                            "status", "start", "stop", "restart", "save", "command",
                            "set_pin", "pin_info", "set_name", "rename", "info"
                        )
                        if (nodeId.isEmpty() || action !in allowedActions) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"node_id and a valid action are required"}""")
                        } else {
                            try {
                                val cmdObj = JSONObject().put("action", action).put("command", command)
                                when (action) {
                                    "set_pin" -> {
                                        val wantedPin = obj.optString("pin", "").trim()
                                        cmdObj.put("action", "set_pin")
                                        cmdObj.put("pin", if (wantedPin.length >= 4) wantedPin else SecurityUtils.randomNumericPin(6))
                                    }
                                    "rename" -> {
                                        if (nodeName.isEmpty()) {
                                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"name is required"}""")
                                            return
                                        }
                                        cmdObj.put("action", "set_name").put("name", nodeName.take(80))
                                    }
                                }
                                val cmdBody = cmdObj.toString().toByteArray(Charsets.UTF_8)
                                val resp = enqueueTunnelRequest(nodeId, "POST", "/__command__", "", emptyMap(), cmdBody)
                                val respText = String(resp.body, Charsets.UTF_8)
                                if (resp.status in 200..299) {
                                    val parsed = try { JSONObject(respText) } catch (_: Exception) { JSONObject() }
                                    if (parsed.optBoolean("ok", false)) {
                                        when (action) {
                                            "set_pin" -> {
                                                val pin = parsed.optString("pin", "")
                                                if (pin.isNotEmpty()) {
                                                    val saved = nodeCredSave(nodeId, pin)
                                                    parsed.put("stored_on_hub", saved)
                                                }
                                            }
                                            "rename", "set_name" -> {
                                                val newName = parsed.optString("node_name", nodeName).ifBlank { nodeName }
                                                if (newName.isNotBlank()) nodeRegistry.rename(nodeId, newName)
                                            }
                                        }
                                    }
                                    writeResponse(out, "200 OK", "application/json", parsed.toString())
                                } else {
                                    val status = when (resp.status) {
                                        400 -> "400 Bad Request"
                                        403 -> "403 Forbidden"
                                        404 -> "404 Not Found"
                                        else -> "502 Bad Gateway"
                                    }
                                    writeResponse(out, status, "application/json", respText.ifBlank { JSONObject().put("ok", false).put("node_id", nodeId).put("error", "Node command failed").toString() })
                                }
                            } catch (e: TunnelException) {
                                val status = when (e.statusCode) {
                                    404 -> "404 Not Found"
                                    403 -> "403 Forbidden"
                                    503 -> "503 Service Unavailable"
                                    504 -> "504 Gateway Timeout"
                                    else -> "500 Internal Server Error"
                                }
                                writeResponse(out, status, "application/json",
                                    JSONObject().put("ok", false).put("node_id", nodeId).put("action", action).put("error", e.message).toString())
                            }
                        }
                    }
                    "POST /api/admin/tunnel/nodes/all-stop" -> {
                        val targets = tunnelNodesSnapshot().filter { it.optBoolean("online", false) && !it.optBoolean("blocked", false) }
                        val futures = targets.map { snap ->
                            val id = snap.optString("node_id", "")
                            CompletableFuture.supplyAsync({
                                try {
                                    val cmdBody = JSONObject().put("action", "stop").put("command", "").toString()
                                        .toByteArray(Charsets.UTF_8)
                                    val resp = enqueueTunnelRequest(id, "POST", "/__command__", "", emptyMap(), cmdBody)
                                    val parsed = try { JSONObject(String(resp.body, Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                                    JSONObject()
                                        .put("node_id", id)
                                        .put("ok", resp.status in 200..299 && parsed.optBoolean("ok", false))
                                        .put("message", parsed.optString("message", if (resp.status in 200..299) "Stop requested" else "Stop failed"))
                                } catch (e: Exception) {
                                    JSONObject().put("node_id", id).put("ok", false).put("error", e.message ?: "Node offline")
                                }
                            }, publicSecurityPool)
                        }
                        val results = JSONArray()
                        var failed = 0
                        for (f in futures) {
                            val r = try { f.get(70, TimeUnit.SECONDS) } catch (_: Exception) {
                                JSONObject().put("node_id", "").put("ok", false).put("error", "Timed out waiting for node")
                            }
                            if (!r.optBoolean("ok", false)) failed++
                            results.put(r)
                        }
                        val json = JSONObject()
                            .put("ok", failed == 0)
                            .put("stopped_count", futures.size - failed)
                            .put("failed_count", failed)
                            .put("results", results)
                            .toString()
                        writeResponse(out, "200 OK", "application/json", json)
                    }
                    "POST /api/admin/tunnel/ticket" -> {
                        val obj = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                        val nodeId = sanitizeName(obj.optString("node_id", "")).take(40)
                        val rec = nodeRegistry.get(nodeId)
                        if (rec == null || rec.blocked) {
                            writeResponse(out, "404 Not Found", "application/json", JSONObject().put("ok", false).put("error", "Unknown or blocked node").toString())
                        } else if (!nodeRegistry.isOnline(nodeId)) {
                            writeResponse(out, "409 Conflict", "application/json", JSONObject().put("ok", false).put("error", "Node is offline right now").toString())
                        } else {
                            val ticket = tunnelAccess.mintTicket(nodeId)
                            val path = "/tunnel/$nodeId/?ticket=" + java.net.URLEncoder.encode(ticket, "UTF-8")
                            writeResponse(out, "200 OK", "application/json",
                                JSONObject().put("ok", true).put("node_id", nodeId).put("path", path).put("expires_in_secs", 60).toString())
                        }
                    }
                    "POST /api/admin/tunnel/node/block" -> {
                        val obj = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                        val nodeId = sanitizeName(obj.optString("node_id", "")).take(40)
                        val blocked = obj.optBoolean("blocked", true)
                        if (nodeRegistry.get(nodeId) == null) {
                            writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"Unknown node"}""")
                        } else {
                            nodeRegistry.setBlocked(nodeId, blocked)
                            if (blocked) {
                                tunnelAccess.revokeAllForNode(nodeId)
                                tunnelNodes.remove(nodeId)
                            }
                            writeResponse(out, "200 OK", "application/json",
                                JSONObject().put("ok", true).put("node_id", nodeId).put("blocked", blocked).toString())
                        }
                    }
                    "POST /api/admin/tunnel/node/remove" -> {
                        val obj = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                        val nodeId = sanitizeName(obj.optString("node_id", "")).take(40)
                        nodeRegistry.remove(nodeId)
                        nodeCredDelete(nodeId)
                        tunnelAccess.revokeAllForNode(nodeId)
                        tunnelNodes.remove(nodeId)
                        writeResponse(out, "200 OK", "application/json",
                            JSONObject().put("ok", true).put("node_id", nodeId).toString())
                    }
                    "GET /api/admin/tunnel/credentials" -> {
                        val nodeId = sanitizeName(queryParam(query, "node_id").orEmpty()).take(40)
                        val cred = if (nodeId.isNotEmpty()) nodeCredLoad(nodeId) else null
                        val json = JSONObject().put("ok", true).put("node_id", nodeId)
                        if (cred == null) {
                            json.put("pin_set", false).put("pin", "").put("set_at_ms", 0L)
                        } else {
                            json.put("pin_set", true).put("pin", cred.first).put("set_at_ms", cred.second)
                        }
                        writeResponse(out, "200 OK", "application/json", json.toString())
                    }
                    "GET /api/admin/hub/credentials" -> {
                        writeResponse(out, "200 OK", "application/json", hubCredentialsSnapshot().toString())
                    }
                    "POST /api/admin/hub/credentials" -> {
                        val obj = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                        if (obj.optBoolean("rotate_admin", false) || obj.has("admin_password")) {
                            securityHub.setAdminPassword(obj.optString("admin_password", "").takeIf { it.isNotBlank() })
                        }
                        if (obj.optBoolean("rotate_handshake", false) || obj.has("handshake_secret")) {
                            securityHub.setHandshakeSecret(obj.optString("handshake_secret", "").takeIf { it.isNotBlank() })
                        }
                        if (obj.has("allow_legacy_handshake")) {
                            securityHub.setLegacyHandshakeAllowed(obj.optBoolean("allow_legacy_handshake", true))
                        }
                        writeResponse(out, "200 OK", "application/json", hubCredentialsSnapshot().toString())
                    }
                    "POST /api/server/hot-reload-binary" -> {
                        val (ok, msg) = onHotReloadBinary()
                        val code = if (ok) "200 OK" else "400 Bad Request"
                        val resp = JSONObject().put("ok", ok).put("message", msg).toString()
                        writeResponse(out, code, "application/json", resp)
                    }
                    "POST /api/command" -> {
                        // Honest result: the relay credits shop purchases only on a real
                        // execution, so a dropped command must NOT report success.
                        val ok = body.isNotBlank() && onCommand(body)
                        writeResponse(
                            out,
                            if (ok) "200 OK" else "503 Service Unavailable",
                            "application/json",
                            JSONObject().put("ok", ok)
                                .put("message", if (ok) "Command executed" else "Command could not be executed (server not reachable)")
                                .toString()
                        )
                    }
                    "POST /api/start" -> { onStart(); writeResponse(out, "200 OK", "application/json", """{"ok":true}""") }
                    "POST /api/stop" -> { onStop(); writeResponse(out, "200 OK", "application/json", """{"ok":true}""") }
                    "POST /api/restart" -> { onRestart(); writeResponse(out, "200 OK", "application/json", """{"ok":true}""") }
                    "POST /api/save" -> { onSaveWorld(); writeResponse(out, "200 OK", "application/json", """{"ok":true}""") }
                    "POST /api/player" -> {
                        val obj = JSONObject(body)
                        onModerate(obj.optString("action"), obj.optString("name"), obj.optString("reason"))
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "POST /api/owner" -> {
                        val obj = JSONObject(body)
                        onOwnerAction(obj.optString("name"), obj.optBoolean("approve"), obj.optBoolean("ban_ip"))
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "POST /api/event" -> {
                        val obj = JSONObject(body)
                        onEventAction(obj.optString("action"), obj.optString("id"), obj.optString("payload"))
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "POST /api/feature" -> {
                        val obj = JSONObject(body)
                        onFeatureAction(obj.optString("action"), obj.optString("id"), obj.optString("payload"))
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "POST /api/pregen" -> {
                        val obj = JSONObject(body)
                        onPregenAction(obj.optString("action"), obj.optInt("radius", 1000))
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "POST /api/backup" -> {
                        val obj = JSONObject(body)
                        onBackupAction(obj.optString("action"), obj.optString("name"))
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "POST /api/playit" -> {
                        val obj = JSONObject(body)
                        onPlayitAction(obj.optString("action"))
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "GET /api/options" -> {
                        val s = stateProvider().settings
                        val optJson = JSONObject()
                            .put("ok", true)
                            .put("motd", s.motd)
                            .put("world_name", s.worldName)
                            .put("world_seed", s.worldSeed)
                            .put("gamemode", s.gameMode)
                            .put("difficulty", s.difficulty)
                            .put("hardcore", s.hardcore)
                            .put("force_gamemode", s.forceGameMode)
                            .put("pvp", s.pvpEnabled)
                            .put("allow_nether", s.allowNether)
                            .put("allow_end", s.allowEnd)
                            .put("spawn_protection", s.spawnProtection)
                            .put("max_players", s.maxPlayers)
                            .put("view_distance", s.viewDistance)
                            .put("simulation_distance", s.simulationDistance)
                            .put("java_online_mode", s.javaOnlineMode)
                            .put("bedrock_online_mode", s.bedrockOnlineMode)
                            .put("whitelist", s.whitelistEnabled)
                            .put("enforce_whitelist", s.enforceWhitelist)
                            .put("perf_mode", s.perfMode)
                            .put("mob_cap_per_player", s.mobCapPerPlayer)
                            .put("ear_enabled", s.earEnabled)
                            .put("anti_xray", s.antiXrayEnabled)
                            .put("random_spawn", s.randomSpawnEnabled)
                            .put("multiversion", s.multiversionEnabled)
                            .put("smp_spawn", s.smpSpawnEnabled)
                            .put("smp_home", s.smpHomeEnabled)
                            .put("smp_tpa", s.smpTpaEnabled)
                            .put("smp_claim", s.smpClaimEnabled)
                            .put("resource_pack_enabled", s.resourcePackEnabled)
                            .put("resource_pack_url", s.resourcePackUrl)
                            .put("resource_pack_sha1", s.resourcePackSha1)
                            .put("resource_pack_force", s.resourcePackForce)
                            .put("resource_pack_prompt", s.resourcePackPrompt)
                            .put("auto_backup_enabled", s.autoBackupEnabled)
                            .put("auto_backup_interval_hours", s.autoBackupIntervalHours)
                            .put("crash_auto_restart", s.crashAutoRestart)
                            .put("scheduled_restart_hours", s.scheduledRestartHours)
                            .put("auto_sleep_enabled", s.autoSleepEnabled)
                            .put("auto_sleep_idle_minutes", s.autoSleepIdleMinutes)
                            .toString()
                        writeResponse(out, "200 OK", "application/json", optJson)
                    }
                    "POST /api/options" -> {
                        val obj = JSONObject(body)
                        val (ok, msg) = onUpdateOptions(obj)
                        val code = if (ok) "200 OK" else "400 Bad Request"
                        writeResponse(out, code, "application/json", JSONObject().put("ok", ok).put("message", msg).toString())
                    }
                    "GET /api/log/full" -> {
                        val dir = serverDirProvider()
                        val logFile = if (dir != null) File(dir, "logs/latest.log") else null
                        val text = if (logFile != null && logFile.exists() && logFile.isFile) {
                            // Phase 4: read only the last 64 KB of latest.log instead of
                            // loading the whole file into RAM.
                            try {
                                val length = logFile.length()
                                val tailBytes = 64L * 1024L
                                val startAt = maxOf(0L, length - tailBytes)
                                val slice = ByteArray((length - startAt).toInt())
                                java.io.RandomAccessFile(logFile, "r").use { raf ->
                                    raf.seek(startAt)
                                    raf.readFully(slice)
                                }
                                String(slice, Charsets.UTF_8)
                            } catch (_: Exception) {
                                ""
                            }
                        } else {
                            stateProvider().logs.joinToString("\n")
                        }
                        writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("content", text).toString())
                    }
                    "GET /api/files" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val rel = queryParam(query, "path") ?: ""
                        val target = safeResolve(root, rel)
                        if (target == null || !target.exists() || !target.isDirectory) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid directory"}""")
                            return
                        }
                        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                        val arr = JSONArray()
                        (target.listFiles() ?: emptyArray())
                            .filter { isOwner || !isSensitiveFile(it) }
                            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                            .forEach { f ->
                                arr.put(
                                    JSONObject()
                                        .put("name", f.name)
                                        .put("is_dir", f.isDirectory)
                                        .put("size", if (f.isDirectory) 0L else f.length())
                                        .put("modified", sdf.format(Date(f.lastModified())))
                                )
                            }
                        writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("path", rel).put("items", arr).toString())
                    }
                    "GET /api/file/read" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val rel = queryParam(query, "path") ?: ""
                        val target = safeResolve(root, rel)
                        if (target == null || !target.exists() || !target.isFile) {
                            writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"File not found"}""")
                            return
                        }
                        if (!isOwner && isSensitiveFile(target)) {
                            writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"Owner permission required for this file"}""")
                            return
                        }
                        if (target.length() > 1_048_576L) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"File exceeds 1 MB editor limit; download instead"}""")
                            return
                        }
                        val content = target.readText(Charsets.UTF_8)
                        writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("path", rel).put("content", content).toString())
                    }
                    "GET /api/file/download" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val rel = queryParam(query, "path") ?: ""
                        val target = safeResolve(root, rel)
                        if (target == null || !target.exists() || !target.isFile) {
                            writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"File not found"}""")
                            return
                        }
                        if (!isOwner && isSensitiveFile(target)) {
                            writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"Owner permission required for this file"}""")
                            return
                        }
                        writeFileStreamResponse(out, guessMime(target.name), target, corsOrigin)
                    }
                    "POST /api/file/write" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val relPath = obj.optString("path").trim().trimStart('/', '\\')
                        val target = safeResolve(root, relPath)
                        if (target == null || target.canonicalPath == root.canonicalPath) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid path"}""")
                            return
                        }
                        if (!isOwner && isSensitiveFile(target)) {
                            writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"Owner permission required for this file"}""")
                            return
                        }
                        target.parentFile?.mkdirs()
                        target.writeText(obj.optString("content", ""), Charsets.UTF_8)
                        onFileSaved(relPath)
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "POST /api/file/create" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val target = safeResolve(root, obj.optString("path"))
                        if (target == null || target.canonicalPath == root.canonicalPath) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid path"}""")
                            return
                        }
                        if (!isOwner && isSensitiveFile(target)) {
                            writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"Owner permission required for this file"}""")
                            return
                        }
                        if (obj.optString("kind") == "dir") {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            if (!target.exists()) target.createNewFile()
                        }
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "POST /api/file/rename" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val src = safeResolve(root, obj.optString("from"))
                        val dst = safeResolve(root, obj.optString("to"))
                        if (src == null || dst == null || !src.exists() || src.canonicalPath == root.canonicalPath) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid rename path"}""")
                            return
                        }
                        if (!isOwner && (isSensitiveFile(src) || isSensitiveFile(dst))) {
                            writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"Owner permission required for this file"}""")
                            return
                        }
                        val ok = src.renameTo(dst)
                        writeResponse(out, if (ok) "200 OK" else "400 Bad Request", "application/json", JSONObject().put("ok", ok).toString())
                    }
                    "POST /api/file/delete" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val target = safeResolve(root, obj.optString("path"))
                        if (target == null || !target.exists() || target.canonicalPath == root.canonicalPath) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid delete path"}""")
                            return
                        }
                        if (!isOwner && isSensitiveFile(target)) {
                            writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"Owner permission required for this file"}""")
                            return
                        }
                        val ok = target.deleteRecursively()
                        writeResponse(out, if (ok) "200 OK" else "400 Bad Request", "application/json", JSONObject().put("ok", ok).toString())
                    }
                    "POST /api/file/upload" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val target = safeResolve(root, obj.optString("path"))
                        if (target == null || target.canonicalPath == root.canonicalPath) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid upload path"}""")
                            return
                        }
                        if (!isOwner && isSensitiveFile(target)) {
                            writeResponse(out, "403 Forbidden", "application/json", """{"ok":false,"error":"Owner permission required for this file"}""")
                            return
                        }
                        val bytes = Base64.decode(obj.optString("data_b64", ""), Base64.DEFAULT)
                        target.parentFile?.mkdirs()
                        target.writeBytes(bytes)
                        writeResponse(out, "200 OK", "application/json", """{"ok":true}""")
                    }
                    "GET /api/worlds" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val arr = JSONArray()
                        (root.listFiles() ?: emptyArray())
                            .filter { it.isDirectory && (File(it, "level.dat").exists() || File(it, "region").exists() || File(it, "chunks").exists() || it.name.startsWith("world")) }
                            .sortedBy { it.name.lowercase() }
                            .forEach { w ->
                                val sizeBytes = w.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                                arr.put(JSONObject().put("name", w.name).put("size_mb", String.format(Locale.US, "%.2f", sizeBytes / 1_048_576.0)))
                            }
                        writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("worlds", arr).toString())
                    }
                    "GET /api/world/download" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val name = File(queryParam(query, "name") ?: "").name
                        val wdir = safeResolve(root, name)
                        if (wdir == null || !wdir.exists() || !wdir.isDirectory) {
                            writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"World not found"}""")
                            return
                        }
                        streamWorldZipResponse(out, wdir, corsOrigin)
                    }
                    "POST /api/world/delete" -> {
                        if (stateProvider().runState != ServerRunState.STOPPED) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Stop the server before deleting a world"}""")
                            return
                        }
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val name = File(obj.optString("name")).name
                        val wdir = safeResolve(root, name)
                        if (wdir == null || !wdir.exists() || !wdir.isDirectory || wdir.canonicalPath == root.canonicalPath) {
                            writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"World not found"}""")
                            return
                        }
                        val ok = wdir.deleteRecursively()
                        writeResponse(out, if (ok) "200 OK" else "400 Bad Request", "application/json", JSONObject().put("ok", ok).toString())
                    }
                    "POST /api/world/upload" -> {
                        if (stateProvider().runState != ServerRunState.STOPPED) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Stop the server before uploading a world"}""")
                            return
                        }
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val cleanName = sanitizeName(obj.optString("name", stateProvider().settings.worldName.ifBlank { "world" }))
                        if (cleanName.isBlank()) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid world name"}""")
                            return
                        }
                        val bytes = try {
                            Base64.decode(obj.optString("data_b64", ""), Base64.DEFAULT)
                        } catch (_: IllegalArgumentException) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid base64 ZIP data"}""")
                            return
                        }
                        if (bytes.isEmpty()) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Empty ZIP file"}""")
                            return
                        }
                        val destDir = safeResolve(root, cleanName) ?: run {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid world path"}""")
                            return
                        }
                        val tmpZip = File.createTempFile("world_upload_", ".zip", root)
                        val stagingDir = File(root, ".world_stage_${cleanName}_${System.currentTimeMillis()}")
                        try {
                            tmpZip.writeBytes(bytes)
                            stagingDir.mkdirs()
                            val extracted = extractZipFileSafely(tmpZip, stagingDir, flattenSingleRoot = true)
                            if (extracted <= 0) {
                                stagingDir.deleteRecursively()
                                writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"ZIP archive contains no valid files"}""")
                                return
                            }
                            val backupDir = File(root, ".world_old_${cleanName}_${System.currentTimeMillis()}")
                            val hadExisting = destDir.exists()
                            if (hadExisting && !destDir.renameTo(backupDir)) {
                                stagingDir.deleteRecursively()
                                writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Could not swap existing world directory"}""")
                                return
                            }
                            if (!stagingDir.renameTo(destDir)) {
                                if (hadExisting) backupDir.renameTo(destDir)
                                stagingDir.deleteRecursively()
                                writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Could not activate uploaded world"}""")
                                return
                            }
                            if (hadExisting) backupDir.deleteRecursively()
                            writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("world", cleanName).toString())
                        } catch (e: Exception) {
                            stagingDir.deleteRecursively()
                            writeResponse(out, "400 Bad Request", "application/json", JSONObject().put("ok", false).put("error", e.message ?: "Invalid world ZIP").toString())
                        } finally {
                            tmpZip.delete()
                        }
                    }
                    "POST /api/world/generate" -> {
                        if (stateProvider().runState != ServerRunState.STOPPED) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Stop the server before generating a new world"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val (ok, msg) = onWorldGenerate(obj)
                        val code = if (ok) "200 OK" else "400 Bad Request"
                        writeResponse(out, code, "application/json", JSONObject().put("ok", ok).put("message", msg).toString())
                    }
                    "GET /api/gamerules" -> {
                        val s = stateProvider().settings
                        val arr = MsmpClient.fetchGamerules(s.managementPort, s.managementSecret)
                        if (arr != null) {
                            writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("online", true).put("gamerules", arr).toString())
                        } else {
                            writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("online", false).put("gamerules", JSONArray()).put("error", "Start the server to load live gamerules").toString())
                        }
                    }
                    "POST /api/gamerules" -> {
                        val s = stateProvider().settings
                        val obj = JSONObject(body)
                        val key = obj.optString("key").trim()
                        if (key.isBlank()) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Missing gamerule key"}""")
                            return
                        }
                        val type = obj.optString("type", "")
                        val value: Any = when (type) {
                            "boolean" -> obj.optBoolean("value", obj.optString("value").equals("true", true))
                            "integer" -> obj.optLong("value", obj.optString("value").toLongOrNull() ?: 0L)
                            else -> obj.opt("value") ?: ""
                        }
                        val (ok, msg) = MsmpClient.updateGamerule(s.managementPort, s.managementSecret, key, value)
                        val code = if (ok) "200 OK" else "400 Bad Request"
                        writeResponse(out, code, "application/json", JSONObject().put("ok", ok).put("message", msg).toString())
                    }
                    "GET /api/lists" -> {
                        val s = stateProvider().settings
                        val root = serverDirProvider()
                        val dataDir = if (root != null) File(root, "data") else null
                        val wlRpc = MsmpClient.fetchAllowlist(s.managementPort, s.managementSecret)
                        val opsRpc = MsmpClient.fetchOperators(s.managementPort, s.managementSecret)
                        val bansRpc = MsmpClient.fetchBans(s.managementPort, s.managementSecret)
                        val ipBansRpc = MsmpClient.fetchIpBans(s.managementPort, s.managementSecret)
                        val online = wlRpc != null || opsRpc != null
                        val resp = JSONObject()
                            .put("ok", true)
                            .put("online", online)
                            .put("whitelist", normalizeList(wlRpc ?: readJsonArrayFile(dataDir, "whitelist.json"), "whitelist"))
                            .put("ops", normalizeList(opsRpc ?: readJsonArrayFile(dataDir, "ops.json"), "ops"))
                            .put("bans", normalizeList(bansRpc ?: readJsonArrayFile(dataDir, "banned-players.json"), "bans"))
                            .put("ip_bans", normalizeList(ipBansRpc ?: readJsonArrayFile(dataDir, "banned-ips.json"), "ip_bans"))
                            .toString()
                        writeResponse(out, "200 OK", "application/json", resp)
                    }
                    "POST /api/lists" -> {
                        val s = stateProvider().settings
                        val obj = JSONObject(body)
                        val listType = obj.optString("list").trim().lowercase()
                        val action = obj.optString("action").trim().lowercase()
                        val target = obj.optString("target").trim()
                        val reason = obj.optString("reason", "Banned by admin").trim().ifBlank { "Banned by admin" }
                        if (target.isBlank()) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Target cannot be empty"}""")
                            return
                        }
                        var ok = when ("$listType:$action") {
                            "whitelist:add" -> MsmpClient.whitelistAdd(s.managementPort, s.managementSecret, target)
                            "whitelist:remove" -> MsmpClient.whitelistRemove(s.managementPort, s.managementSecret, target)
                            "ops:add" -> MsmpClient.opPlayer(s.managementPort, s.managementSecret, target)
                            "ops:remove" -> MsmpClient.deopPlayer(s.managementPort, s.managementSecret, target)
                            "bans:add" -> MsmpClient.banPlayer(s.managementPort, s.managementSecret, target, reason)
                            "bans:remove" -> MsmpClient.unbanPlayer(s.managementPort, s.managementSecret, target)
                            "ip_bans:add" -> MsmpClient.banIp(s.managementPort, s.managementSecret, target, reason)
                            "ip_bans:remove" -> MsmpClient.unbanIp(s.managementPort, s.managementSecret, target)
                            else -> false
                        }
                        if (!ok) {
                            val root = serverDirProvider()
                            val dataDir = if (root != null) File(root, "data").apply { mkdirs() } else null
                            if (dataDir != null) {
                                ok = mutateOfflineList(dataDir, listType, action, target, reason)
                            }
                        }
                        val code = if (ok) "200 OK" else "400 Bad Request"
                        writeResponse(out, code, "application/json", JSONObject().put("ok", ok).put("message", if (ok) "Updated $listType ($action $target)" else "Failed to update $listType").toString())
                    }
                    "GET /api/datapacks" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val worldName = stateProvider().settings.worldName.ifBlank { "world" }
                        val dpDir = File(root, "$worldName/datapacks").apply { mkdirs() }
                        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                        val arr = JSONArray()
                        (dpDir.listFiles() ?: emptyArray())
                            .sortedBy { it.name.lowercase() }
                            .forEach { f ->
                                val sz = if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length()
                                val hasMcmeta = if (f.isDirectory) File(f, "pack.mcmeta").exists() else f.name.endsWith(".zip", true)
                                arr.put(
                                    JSONObject()
                                        .put("name", f.name)
                                        .put("is_dir", f.isDirectory)
                                        .put("size", sz)
                                        .put("valid", hasMcmeta)
                                        .put("modified", sdf.format(Date(f.lastModified())))
                                )
                            }
                        writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("world", worldName).put("datapacks", arr).toString())
                    }
                    "POST /api/datapacks/upload" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val origName = File(obj.optString("name", "datapack.zip")).name
                        val unzip = obj.optBoolean("unzip", true)
                        val bytes = Base64.decode(obj.optString("data_b64", ""), Base64.DEFAULT)
                        if (bytes.isEmpty()) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Empty datapack file"}""")
                            return
                        }
                        val worldName = stateProvider().settings.worldName.ifBlank { "world" }
                        val dpDir = File(root, "$worldName/datapacks").apply { mkdirs() }
                        val installedName: String
                        if (unzip && origName.endsWith(".zip", ignoreCase = true)) {
                            val folderName = sanitizeName(origName.removeSuffix(".zip").removeSuffix(".ZIP")).ifBlank { "datapack" }
                            val targetDir = safeResolve(dpDir, folderName) ?: run {
                                writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid datapack name"}""")
                                return
                            }
                            if (targetDir.exists()) targetDir.deleteRecursively()
                            targetDir.mkdirs()
                            extractZipSafely(bytes, targetDir, flattenSingleRoot = true)
                            installedName = folderName
                        } else {
                            val clean = sanitizeName(origName).ifBlank { "datapack.zip" }
                            val targetFile = safeResolve(dpDir, clean) ?: run {
                                writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid file name"}""")
                                return
                            }
                            targetFile.writeBytes(bytes)
                            installedName = clean
                        }
                        if (stateProvider().runState == ServerRunState.RUNNING) {
                            onCommand("reload")
                        }
                        writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("name", installedName).put("reloaded", stateProvider().runState == ServerRunState.RUNNING).toString())
                    }
                    "POST /api/datapacks/delete" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val name = File(obj.optString("name")).name
                        val worldName = stateProvider().settings.worldName.ifBlank { "world" }
                        val dpDir = File(root, "$worldName/datapacks")
                        val target = safeResolve(dpDir, name)
                        if (target == null || !target.exists() || target.canonicalPath == dpDir.canonicalPath) {
                            writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"Datapack not found"}""")
                            return
                        }
                        val ok = target.deleteRecursively()
                        if (ok && stateProvider().runState == ServerRunState.RUNNING) onCommand("reload")
                        writeResponse(out, if (ok) "200 OK" else "400 Bad Request", "application/json", JSONObject().put("ok", ok).toString())
                    }
                    "POST /api/datapacks/reload" -> {
                        onCommand("reload")
                        writeResponse(out, "200 OK", "application/json", """{"ok":true,"message":"Triggered /reload"}""")
                    }
                    "GET /api/plugins" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val pluginsDir = File(root, "plugins").apply { mkdirs() }
                        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                        val arr = JSONArray()
                        (pluginsDir.listFiles() ?: emptyArray())
                            .filter { it.isFile }
                            .sortedBy { it.name.lowercase() }
                            .forEach { f ->
                                arr.put(
                                    JSONObject()
                                        .put("name", f.name)
                                        .put("size", f.length())
                                        .put("modified", sdf.format(Date(f.lastModified())))
                                )
                            }
                        writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("plugins", arr).toString())
                    }
                    "POST /api/plugins/upload" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val clean = sanitizeName(File(obj.optString("name", "")).name)
                        val bytes = Base64.decode(obj.optString("data_b64", ""), Base64.DEFAULT)
                        if (clean.isBlank() || bytes.isEmpty()) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid plugin file"}""")
                            return
                        }
                        if (clean.endsWith(".json", ignoreCase = true)) {
                            val featDir = File(root, "features").apply { mkdirs() }
                            val target = safeResolve(featDir, clean) ?: run {
                                writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid feature path"}""")
                                return
                            }
                            target.writeBytes(bytes)
                            onFeatureAction("reload", "", "")
                            writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("kind", "feature").put("name", clean).toString())
                        } else {
                            val pluginsDir = File(root, "plugins").apply { mkdirs() }
                            val target = safeResolve(pluginsDir, clean) ?: run {
                                writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid plugin path"}""")
                                return
                            }
                            target.writeBytes(bytes)
                            writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("kind", "plugin").put("name", clean).toString())
                        }
                    }
                    "POST /api/plugins/delete" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val name = File(obj.optString("name")).name
                        val pluginsDir = File(root, "plugins")
                        val target = safeResolve(pluginsDir, name)
                        if (target == null || !target.exists() || !target.isFile) {
                            writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"Plugin not found"}""")
                            return
                        }
                        val ok = target.delete()
                        writeResponse(out, if (ok) "200 OK" else "400 Bad Request", "application/json", JSONObject().put("ok", ok).toString())
                    }
                    "GET /api/icon" -> {
                        val root = serverDirProvider()
                        val iconFile = if (root != null) File(root, "server-icon.png") else null
                        if (iconFile != null && iconFile.exists() && iconFile.isFile) {
                            writeBytesResponse(out, "200 OK", "image/png", iconFile.readBytes())
                        } else {
                            writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"No server-icon.png"}""")
                        }
                    }
                    "POST /api/icon/upload" -> {
                        val root = serverDirProvider() ?: run {
                            writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":"Server dir unavailable"}""")
                            return
                        }
                        val obj = JSONObject(body)
                        val bytes = Base64.decode(obj.optString("data_b64", ""), Base64.DEFAULT)
                        if (bytes.size < 8) {
                            writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Invalid PNG file"}""")
                            return
                        }
                        File(root, "server-icon.png").writeBytes(bytes)
                        writeResponse(out, "200 OK", "application/json", """{"ok":true,"message":"Saved server-icon.png (restart to refresh)"}""")
                    }
                    "GET /api/staff" -> {
                        val arr = readStaffArray()
                        val safe = JSONArray()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            safe.put(
                                JSONObject()
                                    .put("id", o.optString("id"))
                                    .put("name", o.optString("name"))
                                    .put("tabs", o.optJSONArray("tabs") ?: JSONArray())
                                    .put("created_at", o.optString("created_at", ""))
                            )
                        }
                        writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("staff", safe).toString())
                    }
                    "POST /api/staff" -> {
                        val obj = JSONObject(body)
                        val action = obj.optString("action").trim().lowercase()
                        val arr = readStaffArray()
                        when (action) {
                            "add" -> {
                                val name = obj.optString("name").trim()
                                val pinVal = obj.optString("pin").trim()
                                val tabsArr = obj.optJSONArray("tabs") ?: JSONArray()
                                if (name.isBlank() || pinVal.length < 4) {
                                    writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Name required and PIN must be at least 4 characters"}""")
                                    return
                                }
                                val cleanTabs = JSONArray()
                                for (i in 0 until tabsArr.length()) {
                                    val t = tabsArr.optString(i).trim().lowercase()
                                    if (t in ALL_TABS && t != "staff" && t != "ai") cleanTabs.put(t)
                                }
                                if (cleanTabs.length() == 0) cleanTabs.put("server")
                                val hashed = PasswordHasher.hash(pinVal)
                                val id = "st_" + System.currentTimeMillis()
                                val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                                arr.put(
                                    JSONObject()
                                        .put("id", id)
                                        .put("name", name)
                                        .put("salt", hashed.saltHex)
                                        .put("hash", hashed.hashHex)
                                        .put("tabs", cleanTabs)
                                        .put("created_at", sdf.format(Date()))
                                )
                                writeStaffArray(arr)
                                writeResponse(out, "200 OK", "application/json", JSONObject().put("ok", true).put("id", id).put("message", "Added staff member $name").toString())
                            }
                            "update_tabs" -> {
                                val id = obj.optString("id").trim()
                                val tabsArr = obj.optJSONArray("tabs") ?: JSONArray()
                                val cleanTabs = JSONArray()
                                for (i in 0 until tabsArr.length()) {
                                    val t = tabsArr.optString(i).trim().lowercase()
                                    if (t in ALL_TABS && t != "staff" && t != "ai") cleanTabs.put(t)
                                }
                                var found = false
                                for (i in 0 until arr.length()) {
                                    val o = arr.optJSONObject(i) ?: continue
                                    if (o.optString("id") == id) {
                                        o.put("tabs", cleanTabs)
                                        found = true
                                        break
                                    }
                                }
                                if (!found) {
                                    writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"Staff account not found"}""")
                                    return
                                }
                                writeStaffArray(arr)
                                writeResponse(out, "200 OK", "application/json", """{"ok":true,"message":"Updated staff permissions"}""")
                            }
                            "delete" -> {
                                val id = obj.optString("id").trim()
                                val next = JSONArray()
                                var removed = false
                                for (i in 0 until arr.length()) {
                                    val o = arr.optJSONObject(i) ?: continue
                                    if (o.optString("id") == id) removed = true else next.put(o)
                                }
                                writeStaffArray(next)
                                writeResponse(out, if (removed) "200 OK" else "404 Not Found", "application/json", JSONObject().put("ok", removed).put("message", if (removed) "Removed staff PIN" else "Staff account not found").toString())
                            }
                            else -> writeResponse(out, "400 Bad Request", "application/json", """{"ok":false,"error":"Unknown staff action"}""")
                        }
                    }
                    "GET /api/shop" -> {
                        val resp = synchronized(shopLock) {
                            val catalog = readShopCatalog()
                            for (i in 0 until catalog.length()) {
                                val e = catalog.optJSONObject(i) ?: continue
                                e.put("sell_price", e.optLong("sell_price", 0L))
                                e.put("price", e.optLong("price", 0L))
                            }
                            JSONObject()
                                .put("ok", true)
                                .put("catalog", catalog)
                                .put("balances", readShopBalances())
                                .put("logs", readShopLogs())
                        }
                        writeResponse(out, "200 OK", "application/json", resp.toString())
                    }
                    "POST /api/shop/item" -> {
                        val obj = JSONObject(body)
                        val action = obj.optString("action", "").trim().lowercase()
                        val (code, resp) = synchronized(shopLock) { handleShopItem(obj, action) }
                        writeResponse(out, code, "application/json", resp.toString())
                    }
                    "POST /api/shop/balance" -> {
                        val obj = JSONObject(body)
                        val (code, resp) = synchronized(shopLock) { handleShopBalance(obj, authName) }
                        writeResponse(out, code, "application/json", resp.toString())
                    }
                    "POST /api/shop/gift" -> {
                        val obj = JSONObject(body)
                        val player = obj.optString("player", "").trim()
                        val itemKey = obj.optString("item_key", "").trim()
                        val qty = obj.optInt("qty", 0)
                        if (!shopPlayerRegex.matches(player)) {
                            writeResponse(out, "400 Bad Request", "application/json", JSONObject().put("ok", false).put("error", "Invalid player name").toString())
                        } else if (!shopItemKeyRegex.matches(itemKey)) {
                            writeResponse(out, "400 Bad Request", "application/json", JSONObject().put("ok", false).put("error", "Invalid item_key").toString())
                        } else if (qty !in 1..64) {
                            writeResponse(out, "400 Bad Request", "application/json", JSONObject().put("ok", false).put("error", "qty must be 1..64").toString())
                        } else {
                            val resp = onShopGift(player, itemKey, qty)
                            val ok = resp.optBoolean("ok", false)
                            val pending = !ok && resp.optBoolean("pending", false)
                            if (ok || pending) {
                                synchronized(shopLock) {
                                    appendShopAudit(
                                        JSONObject()
                                            .put("ts", System.currentTimeMillis() / 1000)
                                            .put("player", player)
                                            .put("action", if (pending) "gift_pending" else "gift")
                                            .put("item_key", itemKey)
                                            .put("qty", qty)
                                            .put("by", authName)
                                            .put("pending", pending)
                                    )
                                }
                            }
                            writeResponse(
                                out,
                                when { ok -> "200 OK"; pending -> "202 Accepted"; else -> "400 Bad Request" },
                                "application/json",
                                resp.toString()
                            )
                        }
                    }
                    "POST /api/shop/take" -> {
                        val obj = JSONObject(body)
                        val player = obj.optString("player", "").trim()
                        val itemKey = obj.optString("item_key", "").trim()
                        val qty = obj.optInt("qty", 0)
                        if (!shopPlayerRegex.matches(player)) {
                            writeResponse(out, "400 Bad Request", "application/json", JSONObject().put("ok", false).put("removed", 0).put("error", "Invalid player name").toString())
                        } else if (!shopItemKeyRegex.matches(itemKey)) {
                            writeResponse(out, "400 Bad Request", "application/json", JSONObject().put("ok", false).put("removed", 0).put("error", "Invalid item_key").toString())
                        } else if (qty !in 1..64) {
                            writeResponse(out, "400 Bad Request", "application/json", JSONObject().put("ok", false).put("removed", 0).put("error", "qty must be 1..64").toString())
                        } else {
                            val resp = onShopTake(player, itemKey, qty)
                            writeResponse(out, "200 OK", "application/json", resp.toString())
                        }
                    }
                    else -> writeResponse(out, "404 Not Found", "application/json", """{"ok":false,"error":"not found"}""")
                }
            } catch (t: Throwable) {
                try {
                    val msg = JSONObject.quote(t.message ?: t.javaClass.simpleName)
                    writeResponse(out, "500 Internal Server Error", "application/json", """{"ok":false,"error":$msg}""")
                } catch (_: Exception) {}
            }
        }
    }

    private fun adminPasswordOk(headers: Map<String, String>, isOwner: Boolean): Boolean {
        if (isOwner) return true
        if (isNodeRole) return false
        return securityHub.verifyAdminPassword(headers, false)
    }

    private fun verifyStaffProof(nonce: String, proof: String): Pair<String, Set<String>>? {
        val arr = readStaffArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val hash = o.optString("hash", "")
            if (!AuthProof.verifyProof(hash, nonce, proof)) continue
            val tabsArr = o.optJSONArray("tabs") ?: JSONArray()
            val tabs = linkedSetOf<String>()
            for (j in 0 until tabsArr.length()) {
                val t = tabsArr.optString(j).trim().lowercase()
                if (t in ALL_TABS && t != "staff" && t != "ai" && !(isNodeRole && (t == "security" || t == "nodes"))) tabs.add(t)
            }
            if (tabs.isEmpty()) tabs.add("server")
            return o.optString("name", "Staff") to tabs
        }
        return null
    }

    private fun rawSessionCookie(headers: Map<String, String>): String =
        parseCookies(headers["cookie"])["pp_session"].orEmpty()

    private fun handleAuthEndpoint(
        out: OutputStream,
        method: String,
        path: String,
        headers: Map<String, String>,
        body: String,
        corsOrigin: String?
    ): Boolean {
        val remoteKey = "ip:" + (headers["x-forwarded-for"]?.substringBefore(',')?.trim().orEmpty())
        if (remoteKey == "ip:") { /* local direct call: still rate limited globally */ }
        val rateKeys = listOf("global" + (if (isNodeRole) "-node" else "-hub"))
        when ("$method $path") {
            "POST /api/auth/challenge" -> {
                val lockMs = authRateLimiter.lockRemainingMs(rateKeys)
                if (lockMs > 0L) {
                    val secs = ((lockMs + 999) / 1000).coerceAtLeast(1)
                    writeResponse(out, "429 Too Many Requests", "application/json",
                        JSONObject().put("ok", false).put("error", "Too many attempts. Wait ${secs}s.").put("retry_after", secs).toString(), corsOrigin)
                    return true
                }
                val (saltHex, hashHex) = hashProvider()
                if (saltHex.isBlank() || hashHex.isBlank()) {
                    writeResponse(out, "503 Service Unavailable", "application/json", """{"ok":false,"error":"Panel PIN not ready"}""", corsOrigin)
                    return true
                }
                val ch = challengeStore.issue()
                writeResponse(out, "200 OK", "application/json",
                    JSONObject().put("ok", true).put("sid", ch.id).put("nonce", ch.nonce)
                        .put("salt", saltHex).put("iterations", AuthProof.ITERATIONS).toString(), corsOrigin)
                return true
            }
            "POST /api/auth/login" -> {
                val lockMs = authRateLimiter.lockRemainingMs(rateKeys)
                if (lockMs > 0L) {
                    val secs = ((lockMs + 999) / 1000).coerceAtLeast(1)
                    writeResponse(out, "429 Too Many Requests", "application/json",
                        JSONObject().put("ok", false).put("error", "Too many attempts. Wait ${secs}s.").put("retry_after", secs).toString(), corsOrigin)
                    return true
                }
                val obj = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                val sid = obj.optString("sid", "")
                val proof = obj.optString("proof", "").trim().lowercase()
                val ch = challengeStore.consume(sid)
                if (ch == null || proof.isEmpty()) {
                    authRateLimiter.recordFailure(rateKeys)
                    writeResponse(out, "401 Unauthorized", "application/json", """{"ok":false,"error":"Login failed. Try again."}""", corsOrigin)
                    return true
                }
                val (_, ownerHash) = hashProvider()
                val ownerOk = AuthProof.verifyProof(ownerHash, ch.nonce, proof)
                if (ownerOk) {
                    authRateLimiter.recordSuccess(rateKeys)
                    val session = sessionStore.create("owner", "Owner", emptySet())
                    val cookie = "Set-Cookie: pp_session=${session.token}; Path=/; HttpOnly; SameSite=Strict; Max-Age=43200"
                    writeResponse(out, "200 OK", "application/json",
                        JSONObject().put("ok", true).put("role", "owner").put("name", "Owner").toString(),
                        corsOrigin, listOf(cookie))
                    return true
                }
                val staff = verifyStaffProof(ch.nonce, proof)
                if (staff != null) {
                    authRateLimiter.recordSuccess(rateKeys)
                    val session = sessionStore.create("staff", staff.first, staff.second)
                    val cookie = "Set-Cookie: pp_session=${session.token}; Path=/; HttpOnly; SameSite=Strict; Max-Age=43200"
                    writeResponse(out, "200 OK", "application/json",
                        JSONObject().put("ok", true).put("role", "staff").put("name", staff.first).toString(),
                        corsOrigin, listOf(cookie))
                    return true
                }
                authRateLimiter.recordFailure(rateKeys)
                writeResponse(out, "401 Unauthorized", "application/json", """{"ok":false,"error":"Wrong PIN or password"}""", corsOrigin)
                return true
            }
            "POST /api/auth/logout" -> {
                val token = rawSessionCookie(headers)
                if (token.isNotEmpty()) sessionStore.revoke(token)
                writeResponse(out, "200 OK", "application/json", """{"ok":true}""", corsOrigin,
                    listOf("Set-Cookie: pp_session=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0"))
                return true
            }
            "GET /api/auth/session" -> {
                val session = sessionStore.validate(rawSessionCookie(headers))
                val agentSecret = agentSecretProvider().trim()
                val agentHeader = headers["x-pocket-agent"]?.trim().orEmpty()
                val agentAuthed = agentSecret.isNotEmpty() && constantTimeEquals(agentHeader, agentSecret)
                val obj = JSONObject().put("ok", true)
                if (session != null) {
                    obj.put("authed", true).put("role", session.role).put("name", session.name)
                } else if (agentAuthed) {
                    obj.put("authed", true).put("role", "owner").put("name", "Owner")
                } else {
                    obj.put("authed", false)
                }
                writeResponse(out, "200 OK", "application/json", obj.toString(), corsOrigin)
                return true
            }
            else -> return false
        }
    }

    private fun queryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        return query.split('&').firstNotNullOfOrNull { pair ->
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == key) URLDecoder.decode(kv[1], "UTF-8") else null
        }
    }

    private fun safeResolve(root: File, rel: String): File? {
        return try {
            val clean = rel.trim().trimStart('/', '\\')
            val baseCanon = root.canonicalPath
            val target = if (clean.isEmpty()) root else File(root, clean)
            val targetCanon = target.canonicalPath
            if (targetCanon == baseCanon || targetCanon.startsWith(baseCanon + File.separator)) target else null
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeName(raw: String): String =
        raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.')

    private fun constantTimeEquals(a: String, b: String): Boolean =
        a.isNotEmpty() && b.isNotEmpty() && MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )

    private fun isSensitiveFile(file: File): Boolean {
        val name = file.name.lowercase(Locale.US)
        return name in SENSITIVE_FILES || name.removeSuffix(".tmp") in SENSITIVE_FILES
    }

    private fun resolveAdminCorsOrigin(originHeader: String?, hostHeader: String?): String? {
        val origin = originHeader?.trim().orEmpty()
        if (origin.isEmpty()) return null
        return try {
            val uri = URI(origin)
            val oHost = uri.host?.lowercase(Locale.US) ?: return null
            val hRaw = hostHeader?.trim().orEmpty()
            val hHost = hRaw.substringBefore(':').lowercase(Locale.US)
            if ((hHost.isNotEmpty() && oHost == hHost) || oHost == "localhost" || oHost == "127.0.0.1") {
                origin
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractZipFileSafely(zipFile: File, destDir: File, flattenSingleRoot: Boolean): Int =
        BufferedInputStream(FileInputStream(zipFile), IO_BUF_SIZE).use { bis ->
            ZipInputStream(bis).use { zis ->
                extractZipStreamSafely(zis, destDir, flattenSingleRoot)
            }
        }

    private fun extractZipSafely(bytes: ByteArray, destDir: File, flattenSingleRoot: Boolean): Int =
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            extractZipStreamSafely(zis, destDir, flattenSingleRoot)
        }

    private fun extractZipStreamSafely(zis: ZipInputStream, destDir: File, flattenSingleRoot: Boolean): Int {
        val baseCanon = destDir.canonicalPath
        val basePrefix = baseCanon + File.separator
        val buffer = ByteArray(16_384)
        var entryCount = 0
        var totalBytes = 0L
        var extractedFiles = 0
        var entry = zis.nextEntry
        while (entry != null) {
            entryCount++
            if (entryCount > MAX_ZIP_ENTRIES) {
                throw IllegalArgumentException("ZIP exceeds max entry count ($MAX_ZIP_ENTRIES)")
            }
            val entryName = entry.name.replace('\\', '/').trimStart('/')
            if (entryName.isNotEmpty() && !entryName.startsWith("__MACOSX/") && !entryName.contains("..")) {
                val outFile = File(destDir, entryName)
                val outCanon = outFile.canonicalPath
                if (outCanon == baseCanon || outCanon.startsWith(basePrefix)) {
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        var entryBytes = 0L
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val n = zis.read(buffer)
                                if (n <= 0) break
                                entryBytes += n
                                totalBytes += n
                                if (entryBytes > MAX_ZIP_ENTRY_BYTES || totalBytes > MAX_ZIP_TOTAL_BYTES) {
                                    throw IllegalArgumentException("ZIP exceeds extracted size safety limit")
                                }
                                fos.write(buffer, 0, n)
                            }
                        }
                        extractedFiles++
                    }
                }
            }
            zis.closeEntry()
            entry = zis.nextEntry
        }
        if (flattenSingleRoot) {
            val children = (destDir.listFiles() ?: emptyArray()).filter { it.name != "__MACOSX" }
            if (children.size == 1 && children[0].isDirectory) {
                val inner = children[0]
                if (File(inner, "pack.mcmeta").exists() || File(inner, "level.dat").exists() || File(inner, "region").exists() || File(inner, "dimensions").exists()) {
                    val tmp = File(destDir.parentFile, "${destDir.name}_flat_${System.currentTimeMillis()}")
                    if (inner.renameTo(tmp)) {
                        destDir.deleteRecursively()
                        tmp.renameTo(destDir)
                    }
                }
            }
        }
        return extractedFiles
    }

    private fun readJsonArrayFile(dataDir: File?, fileName: String): JSONArray {
        if (dataDir == null) return JSONArray()
        val f = File(dataDir, fileName)
        if (!f.exists() || !f.isFile) return JSONArray()
        return try {
            JSONArray(f.readText(Charsets.UTF_8).trim().ifBlank { "[]" })
        } catch (_: Exception) {
            JSONArray()
        }
    }

    private fun normalizeList(raw: JSONArray, listType: String): JSONArray {
        val out = JSONArray()
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: continue
            val row = JSONObject()
            when (listType) {
                "whitelist" -> {
                    row.put("name", item.optString("name", item.optJSONObject("player")?.optString("name", "") ?: ""))
                    row.put("uuid", item.optString("id", item.optString("uuid", "")))
                }
                "ops" -> {
                    val p = item.optJSONObject("player")
                    row.put("name", p?.optString("name", "") ?: item.optString("name", ""))
                    row.put("uuid", p?.optString("id", "") ?: item.optString("uuid", ""))
                    row.put("level", item.optInt("permissionLevel", item.optInt("level", 4)))
                }
                "bans" -> {
                    val p = item.optJSONObject("player")
                    row.put("name", p?.optString("name", "") ?: item.optString("name", ""))
                    row.put("uuid", p?.optString("id", "") ?: item.optString("uuid", ""))
                    row.put("reason", item.optString("reason", ""))
                    row.put("source", item.optString("source", ""))
                }
                "ip_bans" -> {
                    row.put("ip", item.optString("ip", ""))
                    row.put("reason", item.optString("reason", ""))
                    row.put("source", item.optString("source", ""))
                }
            }
            out.put(row)
        }
        return out
    }

    private fun mutateOfflineList(dataDir: File, listType: String, action: String, target: String, reason: String): Boolean {
        val fileName = when (listType) {
            "whitelist" -> "whitelist.json"
            "ops" -> "ops.json"
            "bans" -> "banned-players.json"
            "ip_bans" -> "banned-ips.json"
            else -> return false
        }
        val arr = readJsonArrayFile(dataDir, fileName)
        val next = JSONArray()
        var found = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val key = if (listType == "ip_bans") o.optString("ip") else o.optString("name")
            if (key.equals(target, ignoreCase = true)) {
                found = true
                if (action == "remove") continue
            }
            next.put(o)
        }
        if (action == "add" && !found) {
            val entry = JSONObject()
            val offlineUuid = java.util.UUID.nameUUIDFromBytes("OfflinePlayer:$target".toByteArray(Charsets.UTF_8)).toString()
            when (listType) {
                "whitelist" -> entry.put("uuid", offlineUuid).put("name", target)
                "ops" -> entry.put("uuid", offlineUuid).put("name", target).put("level", 4).put("bypassesPlayerLimit", false)
                "bans" -> entry.put("uuid", offlineUuid).put("name", target).put("created", "").put("source", "Panel").put("expires", "forever").put("reason", reason)
                "ip_bans" -> entry.put("ip", target).put("created", "").put("source", "Panel").put("expires", "forever").put("reason", reason)
            }
            next.put(entry)
        }
        File(dataDir, fileName).writeText(next.toString(2), Charsets.UTF_8)
        return true
    }

    private fun readStaffArray(): JSONArray {
        val f = staffFileProvider() ?: return JSONArray()
        if (!f.exists() || !f.isFile) return JSONArray()
        return try {
            JSONArray(f.readText(Charsets.UTF_8).trim().ifBlank { "[]" })
        } catch (_: Exception) {
            JSONArray()
        }
    }

    @Synchronized
    private fun writeStaffArray(arr: JSONArray) {
        val f = staffFileProvider() ?: return
        try {
            f.parentFile?.mkdirs()
            f.writeText(arr.toString(2), Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    // --- Shop & Economy (server-authoritative; shares lock/storage with FreedomEconomyHub) ---
    private val shopLock get() = economyHub.sharedLock
    private val shopItemKeyRegex = FreedomEconomyHub.ITEM_KEY_REGEX
    private val shopPlayerRegex = FreedomEconomyHub.PLAYER_REGEX

    private fun readShopCatalog(): JSONArray = economyHub.readCatalogLocked()

    private fun saveShopCatalog(arr: JSONArray) = economyHub.saveCatalogLocked(arr)

    private fun readShopBalances(): JSONObject = economyHub.readBalancesLocked()

    private fun saveShopBalances(obj: JSONObject) = economyHub.saveBalancesLocked(obj)

    private fun appendShopAudit(entry: JSONObject) = economyHub.appendAuditLocked(entry)

    private fun readShopLogs(): JSONArray = economyHub.readLogsLocked()

    private fun handleShopItem(obj: JSONObject, action: String): Pair<String, JSONObject> =
        economyHub.acquireFileLock("shop_catalog.json").use { handleShopItemLocked(obj, action) }

    private fun handleShopItemLocked(obj: JSONObject, action: String): Pair<String, JSONObject> {
        val catalog = readShopCatalog()
        fun bad(msg: String) = "400 Bad Request" to JSONObject().put("ok", false).put("error", msg)
        fun indexById(id: Int): Int {
            for (i in 0 until catalog.length()) {
                if (catalog.optJSONObject(i)?.optInt("id", -1) == id) return i
            }
            return -1
        }
        fun indexByKey(key: String): Int {
            for (i in 0 until catalog.length()) {
                if (catalog.optJSONObject(i)?.optString("item_key") == key) return i
            }
            return -1
        }
        when (action) {
            "delete" -> {
                val id = obj.optInt("id", 0)
                val idx = indexById(id)
                if (idx < 0) return "404 Not Found" to JSONObject().put("ok", false).put("error", "Shop item not found")
                val next = JSONArray()
                for (i in 0 until catalog.length()) if (i != idx) next.put(catalog.optJSONObject(i))
                saveShopCatalog(next)
                return "200 OK" to JSONObject().put("ok", true).put("message", "Deleted shop item $id")
            }
            "toggle" -> {
                val id = obj.optInt("id", 0)
                val idx = indexById(id)
                if (idx < 0) return "404 Not Found" to JSONObject().put("ok", false).put("error", "Shop item not found")
                val entry = catalog.optJSONObject(idx) ?: return bad("Invalid shop item")
                val enabled = if (obj.has("enabled")) obj.optBoolean("enabled", true) else !entry.optBoolean("enabled", true)
                entry.put("enabled", enabled)
                saveShopCatalog(catalog)
                return "200 OK" to JSONObject().put("ok", true).put("item", entry).put("message", "Shop item ${entry.optString("name")} ${if (enabled) "enabled" else "disabled"}")
            }
            else -> {
                val itemKey = obj.optString("item_key", "").trim().lowercase()
                if (!shopItemKeyRegex.matches(itemKey)) return bad("item_key must match ^[a-z0-9_]+\$")
                val qty = obj.optInt("qty", 1)
                if (qty !in 1..64) return bad("qty must be between 1 and 64")
                val price = obj.optLong("price", -1L)
                if (price < 0 || price > 4_294_967_295L) return bad("price must be >= 0")
                val name = obj.optString("name", "").trim().ifBlank { itemKey }
                val category = obj.optString("category", "").trim().ifBlank { "Misc" }
                val idProvided = obj.optInt("id", 0)
                var idx = if (idProvided > 0) indexById(idProvided) else -1
                if (idx < 0) idx = indexByKey(itemKey)
                val existingSell = if (idx >= 0) catalog.optJSONObject(idx)?.optLong("sell_price", 0L) ?: 0L else 0L
                val sellPrice = if (obj.has("sell_price")) obj.optLong("sell_price", -1L) else existingSell
                if (sellPrice < 0 || sellPrice > 4_294_967_295L) return bad("sell_price must be >= 0")
                val entry: JSONObject
                if (idx >= 0) {
                    entry = catalog.optJSONObject(idx) ?: JSONObject()
                    entry.put("item_key", itemKey).put("name", name).put("category", category)
                        .put("qty", qty).put("price", price).put("sell_price", sellPrice)
                    if (obj.has("enabled")) entry.put("enabled", obj.optBoolean("enabled", true))
                } else {
                    val maxId = (0 until catalog.length()).maxOfOrNull { catalog.optJSONObject(it)?.optInt("id", 0) ?: 0 } ?: 0
                    val newId = if (idProvided > 0) idProvided else maxId + 1
                    entry = JSONObject()
                        .put("id", newId).put("item_key", itemKey).put("name", name)
                        .put("category", category).put("qty", qty).put("price", price)
                        .put("sell_price", sellPrice)
                        .put("enabled", obj.optBoolean("enabled", true))
                    catalog.put(entry)
                }
                saveShopCatalog(catalog)
                return "200 OK" to JSONObject().put("ok", true).put("item", entry).put("message", "Saved $name (${qty}x) for $price coins")
            }
        }
    }

    private fun handleShopBalance(obj: JSONObject, byName: String): Pair<String, JSONObject> =
        economyHub.acquireFileLock("shop_balances.json").use { handleShopBalanceLocked(obj, byName) }

    private fun handleShopBalanceLocked(obj: JSONObject, byName: String): Pair<String, JSONObject> {
        fun bad(msg: String) = "400 Bad Request" to JSONObject().put("ok", false).put("error", msg)
        val player = obj.optString("player", "").trim()
        if (!shopPlayerRegex.matches(player)) return bad("Invalid player name")
        val action = obj.optString("action", "").trim().lowercase()
        if (action !in setOf("add", "set", "take", "transfer")) return bad("action must be add, set, take or transfer")
        val amount = obj.optLong("amount", -1L)
        if (amount < 0) return bad("amount must be >= 0")
        if (action == "transfer") {
            val to = obj.optString("to", "").trim()
            if (!shopPlayerRegex.matches(to)) return bad("Invalid recipient name")
            if (amount <= 0) return bad("amount must be > 0")
            if (to.equals(player, ignoreCase = true)) return bad("Cannot transfer to yourself")
            val balances = readShopBalances()
            val fromKey = player.lowercase()
            val toKey = to.lowercase()
            val fromBal = balances.optLong(fromKey, 0L)
            if (fromBal < amount) return bad("Insufficient balance")
            val toBal = balances.optLong(toKey, 0L) + amount
            balances.put(fromKey, fromBal - amount).put(toKey, toBal)
            saveShopBalances(balances)
            appendShopAudit(
                JSONObject()
                    .put("ts", System.currentTimeMillis() / 1000)
                    .put("player", player)
                    .put("action", "transfer")
                    .put("to", to)
                    .put("amount", amount)
                    .put("balance_after", fromBal - amount)
                    .put("to_balance_after", toBal)
                    .put("by", byName)
            )
            return "200 OK" to JSONObject().put("ok", true).put("player", player).put("to", to)
                .put("balance", fromBal - amount).put("to_balance", toBal)
                .put("message", "Transferred $amount coins from $player to $to")
        }
        val key = player.lowercase()
        val balances = readShopBalances()
        val cur = balances.optLong(key, 0L)
        val nextBal = when (action) {
            "add" -> cur + amount
            "set" -> amount
            else -> maxOf(0L, cur - amount)
        }
        balances.put(key, nextBal)
        saveShopBalances(balances)
        appendShopAudit(
            JSONObject()
                .put("ts", System.currentTimeMillis() / 1000)
                .put("player", player)
                .put("action", "balance_$action")
                .put("amount", amount)
                .put("balance_after", nextBal)
                .put("by", byName)
        )
        return "200 OK" to JSONObject().put("ok", true).put("player", player).put("balance", nextBal)
            .put("message", "$player balance $action $amount -> $nextBal")
    }

    private fun verifyStaffPin(candidate: String): Pair<String, Set<String>>? {
        val arr = readStaffArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val salt = o.optString("salt", "")
            val hash = o.optString("hash", "")
            if (PasswordHasher.verify(candidate, salt, hash)) {
                val tabsArr = o.optJSONArray("tabs") ?: JSONArray()
                val tabs = linkedSetOf<String>()
                for (j in 0 until tabsArr.length()) {
                    val t = tabsArr.optString(j).trim().lowercase()
                    if (t in ALL_TABS && t != "staff" && t != "ai" && !(isNodeRole && (t == "security" || t == "nodes"))) tabs.add(t)
                }
                if (tabs.isEmpty()) tabs.add("server")
                return o.optString("name", "Staff") to tabs
            }
        }
        return null
    }

    private fun isRouteAllowed(route: String, tabs: Set<String>): Boolean {
        if (route == "GET /api/status" || route == "GET /api/icon") return true
        val reqTab = when {
            route in setOf("POST /api/start", "POST /api/stop", "POST /api/restart", "POST /api/save", "POST /api/pregen") -> "server"
            route == "POST /api/command" -> "console"
            route == "GET /api/log/full" -> "log"
            route in setOf("GET /api/options", "POST /api/options", "POST /api/icon/upload") -> "options"
            route in setOf("GET /api/gamerules", "POST /api/gamerules") -> "gamerules"
            route in setOf("POST /api/player", "GET /api/lists", "POST /api/lists") -> "players"
            route.startsWith("GET /api/file") || route.startsWith("POST /api/file") || route == "GET /api/files" -> "files"
            route.startsWith("GET /api/world") || route.startsWith("POST /api/world") -> "worlds"
            route.startsWith("GET /api/datapacks") || route.startsWith("POST /api/datapacks") ||
                route.startsWith("GET /api/plugins") || route.startsWith("POST /api/plugins") -> "packs"
            route == "POST /api/backup" -> "backups"
            route == "POST /api/feature" -> "features"
            route == "POST /api/event" -> "events"
            route == "POST /api/playit" -> "playit"
            route.startsWith("GET /api/admin/security/") -> "security"
            route in setOf("GET /api/shop", "POST /api/shop/item", "POST /api/shop/balance", "POST /api/shop/take", "POST /api/shop/gift") -> "shop"
            else -> return false
        }
        return reqTab in tabs
    }

    private class ChunkedOutputStream(private val target: OutputStream) : OutputStream() {
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            target.write("${Integer.toHexString(len)}\r\n".toByteArray(Charsets.US_ASCII))
            target.write(b, off, len)
            target.write("\r\n".toByteArray(Charsets.US_ASCII))
        }

        override fun flush() {
            target.flush()
        }

        fun finish() {
            target.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            target.flush()
        }
    }

    private fun writeFileStreamResponse(out: OutputStream, type: String, file: File, corsOrigin: String? = null) {
        val safeName = file.name.replace("\"", "_")
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Disposition: attachment; filename=\"").append(safeName).append("\"\r\n")
            append("Content-Length: ").append(file.length()).append("\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            if (corsOrigin != null) {
                append("Access-Control-Allow-Origin: ").append(corsOrigin).append("\r\n")
                if (corsOrigin != "*") append("Vary: Origin\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        val buf = ByteArray(IO_BUF_SIZE)
        BufferedInputStream(FileInputStream(file), IO_BUF_SIZE).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        out.flush()
    }

    private fun streamWorldZipResponse(out: OutputStream, wdir: File, corsOrigin: String? = null) {
        val safeName = "${wdir.name}.zip".replace("\"", "_")
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/zip\r\n")
            append("Content-Disposition: attachment; filename=\"").append(safeName).append("\"\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            if (corsOrigin != null) {
                append("Access-Control-Allow-Origin: ").append(corsOrigin).append("\r\n")
                if (corsOrigin != "*") append("Vary: Origin\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        val chunked = ChunkedOutputStream(out)
        val buf = ByteArray(IO_BUF_SIZE)
        val zos = ZipOutputStream(chunked)
        try {
            wdir.walkTopDown().filter { it.isFile }.forEach { f ->
                val relEntry = wdir.name + "/" + f.relativeTo(wdir).path.replace('\\', '/')
                zos.putNextEntry(ZipEntry(relEntry))
                BufferedInputStream(FileInputStream(f), IO_BUF_SIZE).use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        zos.write(buf, 0, n)
                    }
                }
                zos.closeEntry()
            }
            zos.finish()
        } finally {
            chunked.finish()
        }
    }

    private fun writeAttachmentResponse(out: OutputStream, type: String, fileName: String, bytes: ByteArray, corsOrigin: String? = null) {
        val safeName = fileName.replace("\"", "_")
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Disposition: attachment; filename=\"").append(safeName).append("\"\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            if (corsOrigin != null) {
                append("Access-Control-Allow-Origin: ").append(corsOrigin).append("\r\n")
                if (corsOrigin != "*") append("Vary: Origin\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    private fun guessMime(fileName: String): String = when {
        fileName.endsWith(".html", true) -> "text/html; charset=utf-8"
        fileName.endsWith(".css", true) -> "text/css; charset=utf-8"
        fileName.endsWith(".js", true) || fileName.endsWith(".mjs", true) -> "application/javascript; charset=utf-8"
        fileName.endsWith(".json", true) -> "application/json; charset=utf-8"
        fileName.endsWith(".svg", true) -> "image/svg+xml"
        fileName.endsWith(".png", true) -> "image/png"
        fileName.endsWith(".jpg", true) || fileName.endsWith(".jpeg", true) -> "image/jpeg"
        fileName.endsWith(".ico", true) -> "image/x-icon"
        else -> "application/octet-stream"
    }

    private fun readHeaders(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prev = 0
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isNotEmpty()) sb.toString() else null
            if (b == '\r'.code) continue
            val ch = b.toChar()
            sb.append(ch)
            if (sb.length > 16_384) return null
            if (prev == '\n'.code && b == '\n'.code) break
            prev = b
        }
        return sb.toString()
    }

    private fun writeResponse(
        out: OutputStream,
        status: String,
        type: String,
        body: String,
        corsOrigin: String? = null,
        extraHeaders: List<String> = emptyList()
    ) = writeBytesResponse(out, status, type, body.toByteArray(Charsets.UTF_8), corsOrigin, extraHeaders)

    private fun writeBytesResponse(
        out: OutputStream,
        status: String,
        type: String,
        bytes: ByteArray,
        corsOrigin: String? = null,
        extraHeaders: List<String> = emptyList()
    ) {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            for (extra in extraHeaders) append(extra).append("\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            if (corsOrigin != null) {
                append("Access-Control-Allow-Origin: ").append(corsOrigin).append("\r\n")
                if (corsOrigin != "*") append("Vary: Origin\r\n")
                append("Access-Control-Allow-Headers: Content-Type, X-Pocket-Pin, X-Pocket-Agent, X-Admin-Password, X-Session-Token, X-Cluster-Secret, X-Tunnel-Secret, Authorization\r\n")
                append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    companion object {
        private const val IO_BUF_SIZE = 1 shl 16
        private const val MAX_ZIP_ENTRIES = 25_000
        private const val MAX_ZIP_ENTRY_BYTES = 256L * 1024L * 1024L
        private const val MAX_ZIP_TOTAL_BYTES = 1_500_000_000L
        private val SENSITIVE_FILES = setOf(
            "pumpkin.toml",
            "security_config.json",
            "security_db.json",
            "staff_pins.json",
            "ai_agents.json",
            "npc_ai.json"
        )
        private val ALL_TABS = linkedSetOf(
            "server", "console", "log", "options", "gamerules",
            "players", "files", "worlds", "packs", "backups",
            "features", "events", "playit", "security", "staff", "shop", "ai", "nodes"
        )

        private val PERF_DASHBOARD_HTML = """
<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Freedom SMP — Live Launcher &amp; Perf Monitor</title>
<style>
body{margin:0;background:#05080f;color:#f8fafc;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;padding:16px}
.hdr{display:flex;flex-wrap:wrap;justify-content:space-between;align-items:center;gap:10px;border-bottom:1px solid #1e3048;padding-bottom:12px;margin-bottom:14px}
.title{font-size:20px;font-weight:700;color:#5eead4}.sub{color:#94a3b8;font-size:12px}
input,button{background:#0f1724;color:#f8fafc;border:1px solid #1e3048;border-radius:8px;padding:7px 10px;font-size:13px}
button{cursor:pointer;background:#162235;color:#5eead4}
.stats{display:flex;flex-wrap:wrap;gap:8px;margin-bottom:16px}
.pill{background:#0f1724;border:1px solid #1e3048;border-radius:999px;padding:5px 12px;font-size:12px;color:#cbd5e1}
.pill b{color:#5eead4}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(350px,1fr));gap:14px}
.card{background:#0f1724;border:1px solid #1e3048;border-radius:12px;padding:14px}
.row{display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap}
.badge{font-size:11px;padding:2px 8px;border-radius:999px;font-weight:600;background:#1e293b;color:#cbd5e1}
.b-ok{background:#064e3b;color:#6ee7b7}.b-warn{background:#78350f;color:#fcd34d}.b-bad{background:#7f1d1d;color:#fca5a5}
.b-state{background:#0c4a6e;color:#7dd3fc}.b-launch{background:#3b0764;color:#d8b4fe}
.fps{font-size:28px;font-weight:800;font-variant-numeric:tabular-nums}
.bar-bg{height:8px;background:#1e293b;border-radius:6px;overflow:hidden;margin:6px 0}
.bar{height:100%;border-radius:6px}
.stage{display:flex;justify-content:space-between;font-size:11px;color:#cbd5e1;margin-top:4px}
.hint{margin-top:10px;font-size:12px;color:#fcd34d;background:#172033;border-left:3px solid #f59e0b;padding:7px 10px;border-radius:6px}
.mono{font-family:ui-monospace,SFMono-Regular,Consolas,monospace;font-size:11px;color:#94a3b8}
pre{white-space:pre-wrap;word-break:break-word;background:#090e18;padding:8px;border-radius:6px;max-height:220px;overflow:auto;font-size:11px;color:#cbd5e1}
h3{margin:22px 0 10px;color:#5eead4;font-size:15px}
table{width:100%;border-collapse:collapse;font-size:12px;background:#0f1724;border:1px solid #1e3048;border-radius:10px;overflow:hidden}
th,td{padding:8px 10px;border-bottom:1px solid #1e3048;text-align:left;vertical-align:top}
th{background:#0a111d;color:#5eead4;font-weight:600;position:sticky;top:0}
.tbl-wrap{overflow-x:auto;border-radius:10px}
</style></head><body>
<div class="hdr"><div><div class="title">Freedom SMP • Live Launcher &amp; Perf Monitor</div>
<div class="sub" id="status">LAN :8088 • Auto-refresh every 3s (pauses when a log is open)</div></div>
<div><input id="pin" type="password" placeholder="Admin PIN"><button onclick="savePin()">Connect</button></div></div>
<div class="stats" id="stats"></div>
<h3>1. Live Active Users &amp; FPS</h3>
<div id="devices" class="grid"></div>
<h3>2. User Problem Comments &amp; Feedback</h3>
<div id="feedback"></div>
<h3>3. Crash Logs (PC &amp; Android)</h3>
<div id="crashes"></div>
<div class="row" style="margin-top:22px"><h3 style="margin:0">4. All Client Specs Directory</h3><input id="specSearch" placeholder="Search player / GPU / CPU..." oninput="renderSpecs()" style="width:240px"></div>
<div class="tbl-wrap" style="margin-top:10px" id="specsTbl"></div>
<script>
function esc(s){return String(s==null?'':s).replace(/[&<>"']/g,function(c){return({'&':'&amp;','<':'&lt;','>':'&gt','"':'&quot;',"'":'&#39;'})[c];});}
function fmtSpecs(sp){if(!sp||typeof sp!=='object')return '';var p=[];if(sp.cpu)p.push(sp.cpu+(sp.cores?' ('+sp.cores+'c)':''));if(sp.gpu)p.push(sp.gpu);if(sp.ram_total_mb)p.push(Math.round(sp.ram_total_mb/1024*10)/10+'GB');if(sp.os)p.push(sp.os);return p.join(' • ');}
function anyDetailsOpen(){var list=document.querySelectorAll('details');for(var i=0;i<list.length;i++){if(list[i].open)return true;}return false;}
var pin=sessionStorage.getItem('fsmp_perf_pin')||'';
var lastSpecs=[];
document.getElementById('pin').value=pin;
function savePin(){pin=document.getElementById('pin').value.trim();sessionStorage.setItem('fsmp_perf_pin',pin);poll(true);}
function spark(arr){
  if(!arr||arr.length<2)return '';
  var w=140,h=28,mx=60;
  for(var i=0;i<arr.length;i++){if(arr[i]>mx)mx=arr[i];}
  var pts=arr.map(function(v,i){return (i/(arr.length-1)*w).toFixed(1)+','+(h-(Math.min(v,mx)/mx)*(h-2)-1).toFixed(1);}).join(' ');
  return '<svg width="'+w+'" height="'+h+'" viewBox="0 0 '+w+' '+h+'"><polyline fill="none" stroke="#38bdf8" stroke-width="2" points="'+pts+'"/></svg>';
}
function renderSpecs(){
  var q=(document.getElementById('specSearch').value||'').trim().toLowerCase();
  var rows=lastSpecs.filter(function(u){
    if(!q)return true;
    var s=JSON.stringify(u).toLowerCase();
    return s.indexOf(q)>=0;
  }).map(function(u){
    var sp=u.specs||{};
    var ts=u.last_seen?new Date(u.last_seen*1000).toLocaleString():'—';
    return '<tr><td><strong>'+esc(u.username)+'</strong><div class="mono">'+esc(u.integrity_status||'')+'</div></td>'
      +'<td>'+esc(sp.cpu||'—')+(sp.cores?' <span class="mono">('+esc(sp.cores)+'c)</span>':'')+'</td>'
      +'<td>'+esc(sp.gpu||u.device_model||'—')+'</td>'
      +'<td>'+esc(sp.backend||'—')+'</td>'
      +'<td>'+(sp.ram_total_mb?Math.round(sp.ram_total_mb/1024*10)/10+' GB':'—')+'</td>'
      +'<td>'+esc(sp.os||'—')+'</td>'
      +'<td>v'+esc(u.launcher_version||sp.app_version||'—')+'</td>'
      +'<td class="mono">'+esc(ts)+'</td></tr>';
  }).join('');
  document.getElementById('specsTbl').innerHTML='<table><thead><tr><th>Player</th><th>CPU / SoC</th><th>GPU / Device</th><th>Backend</th><th>RAM</th><th>OS</th><th>Version</th><th>Last Seen</th></tr></thead><tbody>'+(rows||'<tr><td colspan="8" class="mono">No client specs recorded yet.</td></tr>')+'</tbody></table>';
}
async function poll(force){
  if(!force&&anyDetailsOpen()){document.getElementById('status').textContent='Auto-refresh paused (log open) • Close details to resume';return;}
  try{
    var h=pin?{'X-Pocket-Pin':pin}:{};
    var r=await fetch('/api/admin/security/perf-live',{headers:h});
    if(r.status===401){document.getElementById('status').textContent='Enter LAN Admin PIN above to view live telemetry';return;}
    var d=await r.json();
    var devs=d.devices||[];
    var cGame=0,cTitle=0,cLaunch=0,cAnd=0,cWin=0,cLin=0;
    for(var i=0;i<devs.length;i++){
      var st=String(devs[i].state||'IN_GAME').toUpperCase();
      if(st==='LAUNCHER')cLaunch++;else if(st==='TITLE_MENU')cTitle++;else cGame++;
      var pl=String(devs[i].platform||'').toLowerCase();
      if(pl==='android')cAnd++;else if(pl==='windows')cWin++;else if(pl==='linux')cLin++;
    }
    document.getElementById('stats').innerHTML=
      '<span class="pill">Active Now: <b>'+devs.length+'</b></span>'
      +'<span class="pill">In-Game: <b>'+cGame+'</b></span>'
      +'<span class="pill">Title Menu: <b>'+cTitle+'</b></span>'
      +'<span class="pill">Pre-Game Launcher: <b>'+cLaunch+'</b></span>'
      +'<span class="pill">Android: <b>'+cAnd+'</b></span>'
      +'<span class="pill">Windows: <b>'+cWin+'</b></span>'
      +'<span class="pill">Linux: <b>'+cLin+'</b></span>';
    document.getElementById('status').textContent=(d.active_count||0)+' live user(s) • Updated '+new Date().toLocaleTimeString()+' • Auto-refresh 3s';
    document.getElementById('devices').innerHTML=devs.length?devs.map(function(x){
      var fps=Number(x.fps||0),col=fps>=55?'#34d399':fps>=35?'#fbbf24':'#fb7185';
      var st=String(x.state||'IN_GAME');
      var stCls=st==='LAUNCHER'?'b-launch':'b-state';
      var bCls=x.bottleneck==='SMOOTH'?'b-ok':(fps<30?'b-bad':'b-warn');
      var pct=Math.min(100,Math.round(fps/60*100));
      var spText=fmtSpecs(x.specs);
      var stages=(x.top_stages||[]).map(function(s){
        return '<div class="stage"><span>'+esc(s.stage)+'</span><span>'+s.avg_wall_ms+'ms wall / '+s.avg_cpu_ms+'ms cpu (max '+s.max_ms+')</span></div>';
      }).join('');
      return '<div class="card">'
        +'<div class="row"><strong>'+esc(x.username)+'</strong><div><span class="badge '+stCls+'">'+esc(st)+'</span> <span class="badge">'+esc(x.platform)+' • v'+esc(x.app_version)+'</span></div></div>'
        +'<div class="mono" style="margin-top:4px">Server: '+esc(x.server||'—')+' • '+esc(x.device_model)+' • '+esc(x.gpu)+' ('+esc(x.backend)+')</div>'
        +(spText?'<div class="mono" style="color:#7dd3fc">Specs: '+esc(spText)+'</div>':'')
        +'<div class="row" style="margin-top:8px"><div><span class="fps" style="color:'+col+'">'+fps.toFixed(1)+'</span> <span class="mono">FPS • 1% '+Number(x.p1_low_fps||0).toFixed(0)+'</span></div>'+spark(x.fps_history)+'</div>'
        +'<div class="bar-bg"><div class="bar" style="width:'+pct+'%;background:'+col+'"></div></div>'
        +'<div class="mono">Frame '+x.avg_frame_ms+'ms (peak '+x.peak_frame_ms+'ms) • CPU '+x.cpu_ms+'ms / Wait '+x.gpu_wait_ms+'ms • Stutters '+x.stutters_50ms+'</div>'
        +'<div class="mono">DC '+x.draw_calls+' • Sec '+x.drawn_sections+' • RD '+x.render_distance+' • Scale '+x.resolution_scale+'% • '+esc(x.preset)+' • Shader: '+esc(x.shader||'OFF')+'</div>'
        +'<div class="mono">RAM '+x.rss_mb+'/'+x.ram_total_mb+'MB • Thermal '+x.thermal_status+' • '+esc(x.present_mode)+' • '+x.age_sec+'s ago</div>'
        +'<div style="margin-top:8px"><span class="badge '+bCls+'">'+esc(x.bottleneck)+'</span></div>'
        +(stages?'<div style="margin-top:8px;border-top:1px solid #1e3048;padding-top:6px">'+stages+'</div>':'')
        +(x.recommendation?'<div class="hint">'+esc(x.recommendation)+'</div>':'')
        +'</div>';
    }).join(''):'<div class="card mono">No active launcher users streaming /api/security/perf-live in the last 60s.</div>';
    var fb=d.feedback||[];
    document.getElementById('feedback').innerHTML=fb.length?fb.map(function(f){
      var sp=fmtSpecs(f.specs);
      var ts=f.timestamp?new Date(f.timestamp*1000).toLocaleString():'';
      return '<div class="card" style="margin-bottom:10px">'
        +'<div class="row"><strong>'+esc(f.username)+'</strong><div><span class="badge b-warn">'+esc(f.issue_category||'Feedback')+'</span> <span class="badge">v'+esc(f.app_version)+' • '+esc(f.graphics_tier||'')+'</span></div></div>'
        +'<div style="margin:6px 0;font-size:13px;color:#f8fafc">'+esc(f.user_comment||f.summary||'')+'</div>'
        +'<div class="mono">'+esc(ts)+' • '+esc(sp||f.device_model||'')+' • Shader: '+esc(f.active_shader||'OFF')+'</div>'
        +'<details style="margin-top:6px"><summary style="cursor:pointer;color:#60a5fa;font-size:12px">View Perf Snapshot &amp; Log Tail</summary><pre>'+esc(f.log||'')+'</pre></details>'
        +'</div>';
    }).join(''):'<div class="card mono">No user problem reports yet.</div>';
    var cr=d.crashes||[];
    document.getElementById('crashes').innerHTML=cr.length?cr.map(function(c){
      var sp=fmtSpecs(c.specs);
      return '<div class="card" style="margin-bottom:10px">'
        +'<div class="row"><strong>'+esc(c.username)+' — '+esc(c.crash_type)+'</strong><span class="badge">v'+esc(c.app_version)+' • '+esc(c.device_model)+'</span></div>'
        +'<div class="mono">'+esc(c.summary)+' • Shader: '+esc(c.active_shader||'OFF')+'</div>'
        +(sp?'<div class="mono" style="color:#7dd3fc">Specs: '+esc(sp)+'</div>':'')
        +'<details style="margin-top:6px"><summary style="cursor:pointer;color:#60a5fa;font-size:12px">View Stack Trace / Log Tail</summary><pre>'+esc(c.log||'')+'</pre></details>'
        +'</div>';
    }).join(''):'<div class="card mono">No crash or diagnostic reports yet.</div>';
    lastSpecs=d.client_specs||[];
    renderSpecs();
  }catch(e){document.getElementById('status').textContent='Connection error: '+e.message;}
}
poll(true);setInterval(function(){poll(false);},3000);
</script></body></html>
        """.trimIndent()

        internal val DASHBOARD_HTML = """
<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Freedom Server v0.4.0 Live Panel</title>
<style>
  :root{--bg:#0f1116;--card:#181b23;--line:#262b38;--acc:#ff7a22;--ok:#34d399;--warn:#f59e0b;--bad:#ef4444;--txt:#eef1f6;--mut:#95a0b3}
  *{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--txt);font-family:system-ui,-apple-system,sans-serif;padding:18px}
  .wrap{max-width:1100px;margin:0 auto}.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:16px;margin-bottom:14px}
  h1{margin:0;color:var(--acc);font-size:21px}.row{display:flex;gap:10px;flex-wrap:wrap;align-items:center}
  .tabs{display:flex;gap:8px;flex-wrap:wrap;margin:14px 0}.tab{background:#1f2430;color:var(--txt);border:1px solid var(--line);padding:8px 14px;border-radius:9px;cursor:pointer;font-weight:600}
  .tab.active{background:var(--acc);border-color:var(--acc);color:#fff}
  .grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:10px}
  .m{background:#12151c;border:1px solid var(--line);border-radius:10px;padding:12px}.lbl{font-size:11px;color:var(--mut);text-transform:uppercase}.val{font-size:20px;font-weight:700;margin-top:3px}
  button{background:var(--acc);border:0;color:#fff;padding:8px 13px;border-radius:8px;font-weight:600;cursor:pointer}
  button.sec{background:#282e3f}button.bad{background:var(--bad)}button.ok{background:#10b981}
  input,textarea{background:#11141b;border:1px solid #30374a;color:#fff;padding:8px 10px;border-radius:8px;font-family:inherit}
  pre{background:#0b0d12;border:1px solid var(--line);border-radius:10px;padding:12px;height:330px;overflow:auto;font-size:12px;line-height:1.45;margin:10px 0 0}
  table{width:100%;border-collapse:collapse;font-size:13px}td,th{padding:8px;border-bottom:1px solid var(--line);text-align:left}
  .hide{display:none}
</style></head><body><div class="wrap">
  <div class="card row" style="justify-content:space-between">
    <div><h1>Freedom Server v0.4.0 • Live Hot-Swap Panel</h1><div id="hdr-sub" style="color:var(--mut);font-size:12px">Editable UI • LAN subnet restricted • PBKDF2-protected</div></div>
    <div class="row">
      <input id="pin" type="password" placeholder="PIN / Password" style="width:140px"/>
      <button onclick="refresh()">Unlock</button>
    </div>
  </div>
  <div id="owners" class="card hide" style="border-color:var(--warn)"></div>
  <div class="tabs">
    <button class="tab active" onclick="showTab('overview',this)">Overview</button>
    <button class="tab" onclick="showTab('console',this)">Console</button>
    <button class="tab" onclick="showTab('players',this)">Players</button>
    <button class="tab" onclick="showTab('events',this)">Events</button>
    <button class="tab" onclick="showTab('features',this)">Agent Studio</button>
    <button class="tab" onclick="showTab('playit',this)">Playit.gg</button>
    <button class="tab" onclick="showTab('backups',this)">Backups</button>
  </div>
  <div id="t-overview">
    <div class="card row">
      <button class="ok" onclick="post('/api/start')">Start / Wake</button>
      <button class="sec" onclick="post('/api/restart')">Restart</button>
      <button class="sec" onclick="post('/api/save')">Save World</button>
      <button class="bad" onclick="post('/api/stop')">Stop</button>
      <button class="sec" onclick="cmd('time set day')">Day</button>
      <button class="sec" onclick="cmd('time set night')">Night</button>
      <button class="sec" onclick="cmd('weather clear')">Clear</button>
      <button class="sec" onclick="postJson('/api/pregen',{action:'start',radius:1000})">Pre-gen ±1000</button>
    </div>
    <div class="card grid">
      <div class="m"><div class="lbl">State</div><div class="val" id="m-state">—</div></div>
      <div class="m"><div class="lbl">Players</div><div class="val" id="m-players">—</div></div>
      <div class="m"><div class="lbl">TPS / MSPT</div><div class="val" id="m-tps">—</div></div>
      <div class="m"><div class="lbl">RSS / Free RAM</div><div class="val" id="m-ram">—</div></div>
      <div class="m"><div class="lbl">Temp / CPU</div><div class="val" id="m-temp">—</div></div>
      <div class="m"><div class="lbl">Pre-gen</div><div class="val" id="m-pre">—</div></div>
    </div>
    <div class="card">
      <div class="lbl" style="margin-bottom:6px">Join Addresses & Protection</div>
      <div id="addr-info" style="font-size:14px;line-height:1.7">Unlock with PIN to load live addresses.</div>
      <div class="row" style="margin-top:10px">
        <input id="bc" placeholder="Broadcast message to all players..." style="flex:1"/>
        <button onclick="let v=document.getElementById('bc');if(v.value){cmd('say '+v.value);v.value='';}">Broadcast</button>
      </div>
    </div>
  </div>
  <div id="t-console" class="hide card">
    <div class="row">
      <input id="cmdin" placeholder="Enter console command..." style="flex:1" onkeydown="if(event.key==='Enter')sendCmd()"/>
      <button onclick="sendCmd()">Send</button>
    </div>
    <pre id="logs">Waiting for logs...</pre>
  </div>
  <div id="t-players" class="hide card">
    <div class="row" style="margin-bottom:10px">
      <input id="ptgt" placeholder="Username or IP"/><input id="preason" placeholder="Reason (optional)" style="flex:1"/>
      <button onclick="pmod('kick')">Kick</button><button class="sec" onclick="pmod('ban')">Ban</button>
      <button class="bad" onclick="pmod('ban_ip')">Real-IP Ban</button><button class="sec" onclick="pmod('op')">OP</button>
      <button class="sec" onclick="pmod('pin_reset')">Reset PIN</button><button class="sec" onclick="pmod('mute')">Mute</button>
    </div>
    <table><thead><tr><th>Player</th><th>Edition</th><th>IP</th><th>PIN</th><th>Actions</th></tr></thead><tbody id="ptbody"></tbody></table>
  </div>
  <div id="t-events" class="hide card">
    <div class="row" style="margin-bottom:10px;justify-content:space-between">
      <div id="ev-hdr"><b>Custom Events (Default OFF)</b></div>
      <div class="row">
        <button class="ok" onclick="postJson('/api/event',{action:'enable',id:'',payload:''})">Master ON</button>
        <button class="bad" onclick="postJson('/api/event',{action:'disable',id:'',payload:''})">Master OFF</button>
        <button class="sec" onclick="pushEv()">Push JSON</button>
      </div>
    </div>
    <textarea id="evjson" style="width:100%;height:140px;font-family:monospace;font-size:12px">{"id":"zombie_horde","name":"Zombie Horde Night","trigger":"manual","auto_start":false,"duration_secs":180,"announcement":"Zombie Horde Night started!","waves":[{"entity":"zombie","count":6,"custom_name":"Horde Walker","spawn_radius":12.0}]}</textarea>
    <table style="margin-top:10px"><thead><tr><th>Event</th><th>Trigger</th><th>Status</th><th>Controls</th></tr></thead><tbody id="evbody"></tbody></table>
  </div>
  <div id="t-features" class="hide card">
    <div class="row" style="margin-bottom:10px;justify-content:space-between">
      <b>Agent Studio (Rhai Custom Features)</b>
      <button class="sec" onclick="postJson('/api/feature',{action:'reload',id:'',payload:''})">Reload All</button>
    </div>
    <table><thead><tr><th>Feature</th><th>Commands</th><th>Status</th><th>Controls</th></tr></thead><tbody id="ftbody"></tbody></table>
  </div>
  <div id="t-playit" class="hide card">
    <div class="row" style="margin-bottom:10px">
      <button class="ok" onclick="postJson('/api/playit',{action:'start'})">Start Playit</button>
      <button class="sec" onclick="postJson('/api/playit',{action:'stop'})">Stop</button>
      <button class="bad" onclick="postJson('/api/playit',{action:'reset'})">Reset Claim</button>
    </div>
    <div id="pl-info" style="line-height:1.8;font-size:14px"></div>
  </div>
  <div id="t-backups" class="hide card">
    <div class="row" style="margin-bottom:10px"><button onclick="postJson('/api/backup',{action:'create',name:''})">Create Snapshot Now</button></div>
    <table><thead><tr><th>Backup Archive</th><th>Size</th><th>Actions</th></tr></thead><tbody id="bkbody"></tbody></table>
  </div>
</div>
<script>
const pin=()=>document.getElementById('pin').value.trim();
function showTab(n,b){document.querySelectorAll('[id^="t-"]').forEach(e=>e.classList.add('hide'));document.getElementById('t-'+n).classList.remove('hide');document.querySelectorAll('.tab').forEach(t=>t.classList.remove('active'));b.classList.add('active');}
async function post(u,b=''){if(!pin())return;await fetch(u,{method:'POST',headers:{'X-Pocket-Pin':pin()},body:b});setTimeout(refresh,300);}
async function postJson(u,o){await post(u,JSON.stringify(o));}
async function cmd(c){await post('/api/command',c);}
async function sendCmd(){let e=document.getElementById('cmdin');if(e.value.trim()){await cmd(e.value);e.value='';}}
async function pmod(a){let n=document.getElementById('ptgt').value.trim();if(!n)return;await postJson('/api/player',{action:a,name:n,reason:document.getElementById('preason').value.trim()});}
async function pushEv(){await postJson('/api/event',{action:'push',id:'',payload:document.getElementById('evjson').value});}
async function refresh(){
  if(!pin())return;
  const r=await fetch('/api/status',{headers:{'X-Pocket-Pin':pin()}});
  if(!r.ok){document.getElementById('hdr-sub').textContent='Unauthorized ('+r.status+')';return;}
  const d=await r.json();
  document.getElementById('hdr-sub').textContent='v'+d.version+' • '+d.abi+' • Mode='+(d.perf_mode==='auto'?'Auto':'Fixed')+' • view='+d.view_distance+' sim='+d.simulation_distance+' • Events='+(d.events_enabled?'ON':'OFF')+' • Anti-Xray='+(d.anti_xray?'ON':'OFF');
  document.getElementById('m-state').textContent=d.state;
  document.getElementById('m-players').textContent=d.online_players+'/'+d.max_players;
  document.getElementById('m-tps').textContent=Number(d.tps).toFixed(1)+' / '+Number(d.mspt).toFixed(1)+'ms';
  document.getElementById('m-ram').textContent=d.server_rss_mb+' / '+d.ram_available_mb+' MB';
  document.getElementById('m-temp').textContent=Number(d.temp_c).toFixed(1)+' °C · '+Number(d.cpu_load||0).toFixed(0)+'%';
  document.getElementById('m-pre').textContent=d.pregen.running?(Number(d.pregen.percent).toFixed(0)+'%'):'Idle';
  document.getElementById('ev-hdr').innerHTML='<b>Custom Events:</b> '+(d.events_enabled?'ON':'OFF')+' • Auto-Trigger: '+(d.events_auto_trigger?'ON':'OFF');
  document.getElementById('addr-info').innerHTML='<b>LAN Java:</b> '+d.java_lan+' &nbsp;|&nbsp; <b>LAN Bedrock:</b> '+d.bedrock_lan+'<br><b>Playit Java (Public):</b> '+(d.playit_java||'Pending')+' &nbsp;|&nbsp; <b>Playit Bedrock (NetherNet):</b> '+(d.playit_bedrock||'Pending')+'<br><b>Java Versions:</b> '+d.java_versions+' &nbsp;|&nbsp; <b>Bedrock:</b> '+d.bedrock_version;
  const ow=document.getElementById('owners');
  if(d.pending_owners&&d.pending_owners.length){ow.classList.remove('hide');ow.innerHTML=d.pending_owners.map(function(o){return '<b>Owner approval needed:</b> '+o.username+' ('+o.ip+') <button class="ok" onclick="postJson(\'/api/owner\',{name:\''+o.username+'\',approve:true,ban_ip:false})">Approve</button> <button class="bad" onclick="postJson(\'/api/owner\',{name:\''+o.username+'\',approve:false,ban_ip:true})">Deny + Ban IP</button>';}).join('<br>');}else ow.classList.add('hide');
  const pre=document.getElementById('logs');pre.textContent=(d.logs||[]).join('\n');pre.scrollTop=pre.scrollHeight;
  document.getElementById('ptbody').innerHTML=(d.players||[]).map(function(p){return '<tr><td>'+p.name+'</td><td>'+p.edition+'</td><td>'+p.ip+'</td><td>'+(p.has_pin?(p.frozen?'Locked':'Set'):'None')+'</td><td><button class="sec" onclick="postJson(\'/api/player\',{action:\'kick\',name:\''+p.name+'\',reason:\'Kicked\'})">Kick</button> <button class="sec" onclick="postJson(\'/api/player\',{action:\'pin_reset\',name:\''+p.name+'\',reason:\'\'})">Reset PIN</button></td></tr>';}).join('');
  document.getElementById('evbody').innerHTML=(d.events||[]).map(function(e){var st=!d.events_enabled?'OFF':(e.active?(e.paused?'PAUSED':'ACTIVE'):'Manual Ready');return '<tr><td>'+e.name+'</td><td>'+e.trigger+(e.auto_start?' (auto)':'')+'</td><td>'+st+'</td><td><button class="ok" onclick="postJson(\'/api/event\',{action:\'start\',id:\''+e.id+'\',payload:\'\'})">Start</button> <button class="bad" onclick="postJson(\'/api/event\',{action:\'stop\',id:\''+e.id+'\',payload:\'\'})">Stop</button></td></tr>';}).join('');
  document.getElementById('ftbody').innerHTML=(d.features||[]).map(function(f){return '<tr><td>'+f.name+'</td><td>'+(f.commands||[]).map(function(c){return '/'+c;}).join(', ')+'</td><td>'+(f.enabled?'ON':'OFF')+(f.error_count?' ('+f.error_count+' err)':'')+'</td><td><button class="sec" onclick="postJson(\'/api/feature\',{action:\''+(f.enabled?'disable':'enable')+'\',id:\''+f.id+'\',payload:\'\'})">'+(f.enabled?'Disable':'Enable')+'</button> <button class="sec" onclick="postJson(\'/api/feature\',{action:\'reload\',id:\''+f.id+'\',payload:\'\'})">Reload</button></td></tr>';}).join('');
  document.getElementById('pl-info').innerHTML='<b>Status:</b> '+d.playit_status+'<br><b>Java Tunnel:</b> '+(d.playit_java||'Not linked')+'<br><b>Bedrock NetherNet Tunnel:</b> '+(d.playit_bedrock||'Not linked')+'<br><b>Claim URL:</b> '+(d.playit_claim_url?('<a style="color:var(--acc)" target="_blank" href="'+d.playit_claim_url+'">'+d.playit_claim_url+'</a>'):'—');
  document.getElementById('bkbody').innerHTML=(d.backups||[]).map(function(b){return '<tr><td>'+b.name+'</td><td>'+b.size_kb+' KB</td><td><button class="sec" onclick="postJson(\'/api/backup\',{action:\'restore\',name:\''+b.name+'\'})">Restore</button> <button class="bad" onclick="postJson(\'/api/backup\',{action:\'delete\',name:\''+b.name+'\'})">Delete</button></td></tr>';}).join('');
}
setInterval(refresh,2500);
</script></body></html>
""".trimIndent()
    }
}
