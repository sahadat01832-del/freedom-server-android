package org.pumpkinpocket.core

import android.content.Context
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class PlayitTelemetry(
    val running: Boolean = false,
    val status: String = "Stopped",
    val claimUrl: String = "",
    val javaPublicAddress: String = "",
    val bedrockPublicAddress: String = "",
    val publicIp: String = "",
    val agentId: String = "",
    val logs: List<String> = emptyList()
)

/**
 * Manages the embedded native Playit.gg v2.1.1 daemon (`libplayit.so --ipc stdio`).
 *
 * Playit v2.1.1's `playitd` waits for frontend secret provisioning over IPC v3.
 * When no secret exists (or `waiting_for_secret` is emitted), this class implements the
 * exact `playit-cli` claim protocol against `https://api.playit.gg`:
 *   1. Generate 5-byte random hex `claimCode` -> `https://playit.gg/claim/<claimCode>`.
 *   2. Poll `POST /claim/setup` (`agent_type: "assignable"`) until `data == "UserAccepted"`.
 *   3. Call `POST /claim/exchange` -> receive `data.secret_key`.
 *   4. Provision daemon via IPC v3 `{"type":"set_secret","secret":"..."}` (saves `playit.toml`).
 */
class PlayitManager(
    private val onUpdate: (PlayitTelemetry) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val active = AtomicBoolean(false)
    private val claimActive = AtomicBoolean(false)
    private val claimGeneration = AtomicLong(0)
    private val supervisorGeneration = AtomicLong(0)
    private val nextReqId = AtomicLong(1)
    private val isAutoHealRestart = AtomicBoolean(false)
    private val pendingPublicIpRefresh = AtomicBoolean(false)
    private val startLock = Any()
    private val healthTracker = PlayitHealthTracker()
    @Volatile private var lastLogFileActivityMs: Long = 0L
    @Volatile private var supervisorThread: Thread? = null
    @Volatile private var process: Process? = null
    @Volatile private var stdinWriter: BufferedWriter? = null
    @Volatile private var state = PlayitTelemetry()
    @Volatile private var currentClaimCode: String = ""
    private val logBuffer = ArrayDeque<String>(120)

    fun current(): PlayitTelemetry = state

    fun start(context: Context, javaPort: Int, bedrockPort: Int) {
        val gen: Long
        synchronized(startLock) {
            if (active.getAndSet(true)) return
            gen = supervisorGeneration.incrementAndGet()
            isAutoHealRestart.set(false)
            pendingPublicIpRefresh.set(false)
            lastLogFileActivityMs = 0L
            healthTracker.resetAll()
            try { process?.destroyForcibly() } catch (_: Exception) {}
            process = null
            stdinWriter = null
        }
        val appCtx = context.applicationContext
        val binary = File(appCtx.applicationInfo.nativeLibraryDir, "libplayit.so")
        if (!binary.exists() || !binary.canExecute()) {
            updateState(state.copy(running = false, status = "Playit binary missing in APK"))
            active.set(false)
            return
        }

        Thread {
            val ip = fetchPublicIp()
            if (ip.isNotBlank()) updateState(state.copy(publicIp = ip))
        }.apply { isDaemon = true }.start()

        val secretFile = File(appCtx.filesDir, "playit.toml")
        val logFile = File(appCtx.filesDir, "playit.log")

        val thread = Thread({
            var backoffMs = 2000L
            while (active.get() && supervisorGeneration.get() == gen) {
                var proc: Process? = null
                try {
                    if (pendingPublicIpRefresh.getAndSet(false)) {
                        Thread {
                            val ip = fetchPublicIp()
                            if (ip.isNotBlank()) updateState(state.copy(publicIp = ip))
                        }.apply { isDaemon = true }.start()
                    }
                    val initialLogOffset = if (logFile.exists()) logFile.length() else 0L
                    updateState(state.copy(running = true, status = "Starting Playit agent..."))
                    proc = ProcessBuilder(
                        binary.absolutePath,
                        "--ipc", "stdio",
                        "--secret-path", secretFile.absolutePath,
                        "--log-path", logFile.absolutePath
                    )
                        .directory(appCtx.filesDir)
                        .redirectErrorStream(false)
                        .start()
                    synchronized(startLock) {
                        if (!active.get() || supervisorGeneration.get() != gen) {
                            try { proc.destroyForcibly() } catch (_: Exception) {}
                            return@Thread
                        }
                        process = proc
                        stdinWriter = BufferedWriter(OutputStreamWriter(proc.outputStream))
                    }

                    val activeProc = proc
                    startLogWatchThread(activeProc, logFile, initialLogOffset, gen)
                    Thread({
                        try {
                            activeProc.errorStream.bufferedReader().useLines { lines ->
                                lines.forEach {
                                    if (supervisorGeneration.get() != gen) return@forEach
                                    appendLog(it)
                                    handleWatchdogLine(it, fromLogFile = false, expectedProc = activeProc)
                                    if (it.contains("Waiting for frontend secret provisioning", ignoreCase = true)) {
                                        startClaimFlow()
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                    }, "Playit-Stderr").apply { isDaemon = true }.start()

                    // Subscribe to lifecycle updates and query state.
                    sendIpc("""{"type":"subscribe"}""")
                    sendIpc("""{"type":"get_state"}""")
                    if (!secretFile.exists() || secretFile.length() == 0L) {
                        startClaimFlow()
                    }

                    backoffMs = 2000L
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            if (supervisorGeneration.get() != gen) return@forEach
                            handleIpcLine(line, javaPort, bedrockPort, activeProc)
                        }
                    }
                    try { proc.waitFor() } catch (_: InterruptedException) {}
                } catch (e: Exception) {
                    if (supervisorGeneration.get() == gen && !isAutoHealRestart.get()) {
                        appendLog("Playit error: ${e.message}")
                        updateState(state.copy(status = "Error: ${e.message}"))
                    }
                } finally {
                    try { proc?.destroyForcibly() } catch (_: Exception) {}
                    synchronized(startLock) {
                        if (process === proc) {
                            stdinWriter = null
                            process = null
                        }
                    }
                }

                if (active.get() && supervisorGeneration.get() == gen) {
                    val autoHeal = isAutoHealRestart.getAndSet(false)
                    val waitMs = if (autoHeal) {
                        backoffMs = 2000L
                        AUTO_HEAL_RESTART_DELAY_MS
                    } else {
                        backoffMs
                    }
                    val statusMsg = if (autoHeal) {
                        "Restarting Playit with fresh DNS..."
                    } else {
                        "Reconnecting in ${waitMs / 1000}s..."
                    }
                    updateState(state.copy(running = false, status = statusMsg))
                    try { Thread.sleep(waitMs) } catch (_: InterruptedException) {}
                    if (!autoHeal) {
                        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                    }
                }
            }
            if (supervisorGeneration.get() == gen) {
                updateState(state.copy(running = false, status = "Stopped"))
            }
        }, "Playit-Supervisor").apply { isDaemon = true }
        synchronized(startLock) {
            if (supervisorGeneration.get() == gen && active.get()) {
                supervisorThread = thread
                thread.start()
            }
        }
    }

    /**
     * Called when the device's active network or IP changes (e.g. Wi-Fi DHCP .90 -> .91).
     * Restarts `libplayit.so` with a fresh process and DNS resolver if active, respecting debounce.
     */
    fun onNetworkChanged(reason: String) {
        if (!active.get()) return
        val nowMs = System.currentTimeMillis()
        if (!healthTracker.shouldHealOnNetworkChange(nowMs)) return
        restartCurrentProcess(reason = reason, isNetworkChange = true)
    }

    private fun startLogWatchThread(
        activeProc: Process,
        logFile: File,
        initialOffset: Long,
        gen: Long
    ) {
        Thread({
            var offset = initialOffset.coerceAtLeast(0L)
            while (active.get() && supervisorGeneration.get() == gen && process === activeProc) {
                try {
                    Thread.sleep(LOG_POLL_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!active.get() || supervisorGeneration.get() != gen || process !== activeProc) {
                    return@Thread
                }
                try {
                    if (!logFile.exists()) continue
                    val len = logFile.length()
                    if (len < offset) {
                        // Log file truncated or rotated.
                        offset = 0L
                    }
                    if (len <= offset) continue

                    var readStart = offset
                    var skipPartialFirstLine = false
                    if (len - readStart > MAX_LOG_CHUNK_BYTES) {
                        readStart = len - MAX_LOG_CHUNK_BYTES
                        skipPartialFirstLine = true
                    }
                    val toRead = (len - readStart).toInt()
                    if (toRead <= 0) continue

                    val buf = ByteArray(toRead)
                    RandomAccessFile(logFile, "r").use { raf ->
                        raf.seek(readStart)
                        raf.readFully(buf)
                    }
                    val lastNewline = buf.lastIndexOf('\n'.code.toByte())
                    if (lastNewline < 0) {
                        // If a single line exceeds MAX_LOG_CHUNK_BYTES, advance past it so we never spin.
                        if (toRead >= MAX_LOG_CHUNK_BYTES) offset = len
                        continue
                    }
                    val text = String(buf, 0, lastNewline + 1, Charsets.UTF_8)
                    offset = readStart + lastNewline + 1

                    val lines = text.lineSequence().let { seq ->
                        if (skipPartialFirstLine) seq.drop(1) else seq
                    }
                    for (line in lines) {
                        if (!active.get() || supervisorGeneration.get() != gen || process !== activeProc) {
                            return@Thread
                        }
                        if (line.isBlank()) continue
                        handleWatchdogLine(line, fromLogFile = true, expectedProc = activeProc)
                    }
                } catch (_: Exception) {}
            }
        }, "Playit-LogWatch").apply { isDaemon = true }.start()
    }

    private fun handleWatchdogLine(line: String, fromLogFile: Boolean, expectedProc: Process?) {
        val nowMs = System.currentTimeMillis()
        if (fromLogFile) {
            lastLogFileActivityMs = nowMs
        } else if (nowMs - lastLogFileActivityMs <= LOG_FILE_ACTIVE_GRACE_MS) {
            // Avoid double-counting errors already emitted to playit.log.
            return
        }
        val triggered = healthTracker.onLogLine(line, nowMs)
        if (triggered && (expectedProc == null || process === expectedProc)) {
            val matched = PlayitHealthTracker.matchFailureReason(line) ?: "repeated DNS/control failure"
            restartCurrentProcess(reason = matched, isNetworkChange = false)
        }
    }

    private fun restartCurrentProcess(reason: String, isNetworkChange: Boolean) {
        val targetProc: Process?
        val writerToClose: BufferedWriter?
        val wakeSupervisor: Thread?
        synchronized(startLock) {
            if (!active.get()) return
            isAutoHealRestart.set(true)
            if (isNetworkChange) {
                pendingPublicIpRefresh.set(true)
            }
            targetProc = process
            writerToClose = stdinWriter
            wakeSupervisor = supervisorThread
            if (targetProc != null) {
                process = null
                stdinWriter = null
            }
        }
        val shortReason = reason.take(80)
        appendLog("Auto-heal restarting libplayit.so ($shortReason)...")
        updateState(state.copy(status = "Auto-healing Playit ($shortReason)..."))
        try { writerToClose?.close() } catch (_: Exception) {}
        try { targetProc?.destroy() } catch (_: Exception) {}
        try { targetProc?.destroyForcibly() } catch (_: Exception) {}
        if (targetProc == null) {
            try { wakeSupervisor?.interrupt() } catch (_: Exception) {}
        }
    }

    fun stop() {
        val supThread: Thread?
        synchronized(startLock) {
            active.set(false)
            isAutoHealRestart.set(false)
            pendingPublicIpRefresh.set(false)
            supervisorGeneration.incrementAndGet()
            claimGeneration.incrementAndGet()
            claimActive.set(false)
            supThread = supervisorThread
            supervisorThread = null
            try {
                sendIpc("""{"type":"stop"}""")
                stdinWriter?.close()
            } catch (_: Exception) {}
            try { process?.destroy() } catch (_: Exception) {}
            try { process?.destroyForcibly() } catch (_: Exception) {}
            process = null
            stdinWriter = null
        }
        try { supThread?.interrupt() } catch (_: Exception) {}
        updateState(state.copy(running = false, status = "Stopped"))
    }

    fun resetClaim(context: Context, javaPort: Int, bedrockPort: Int) {
        val secretFile = File(context.applicationContext.filesDir, "playit.toml")
        claimGeneration.incrementAndGet()
        claimActive.set(false)
        currentClaimCode = ""
        try { sendIpc("""{"type":"reset_secret"}""") } catch (_: Exception) {}
        stop()
        if (secretFile.exists()) secretFile.delete()
        updateState(
            state.copy(
                claimUrl = "",
                javaPublicAddress = "",
                bedrockPublicAddress = "",
                agentId = "",
                status = "Reset — generating new claim link..."
            )
        )
        start(context, javaPort, bedrockPort)
    }

    fun refreshClaimUrl() {
        if (state.agentId.isNotBlank()) {
            sendIpc("""{"type":"get_account_login_url"}""")
        } else {
            startClaimFlow(forceNew = currentClaimCode.isBlank())
        }
    }

    private fun startClaimFlow(forceNew: Boolean = false) {
        if (!forceNew && claimActive.get() && state.claimUrl.startsWith("https://playit.gg/claim/")) {
            return
        }
        val gen = claimGeneration.incrementAndGet()
        claimActive.set(true)
        val code = if (!forceNew && currentClaimCode.length == 10) {
            currentClaimCode
        } else {
            val buf = ByteArray(5).also { SecureRandom().nextBytes(it) }
            buf.joinToString("") { "%02x".format(it) }.also { currentClaimCode = it }
        }
        val url = "https://playit.gg/claim/$code"
        updateState(state.copy(running = true, claimUrl = url, status = "Tap 'Claim Playit Agent' to link tunnels"))
        appendLog("Claim URL ready: $url")

        Thread({
            try {
                // Step 1: Poll /claim/setup until UserAccepted
                while (active.get() && claimGeneration.get() == gen) {
                    val reqBody = JSONObject()
                        .put("code", code)
                        .put("agent_type", "assignable")
                        .put("version", "playit 2.1.1")
                        .toString()
                    val resp = postJson("https://api.playit.gg/claim/setup", reqBody)
                    if (resp != null) {
                        val status = resp.optString("status")
                        val data = resp.optString("data")
                        if (status == "success") {
                            when (data) {
                                "WaitingForUserVisit" -> updateState(
                                    state.copy(claimUrl = url, status = "Tap Claim URL to link Playit.gg")
                                )
                                "WaitingForUser" -> updateState(
                                    state.copy(claimUrl = url, status = "Approve agent in your browser...")
                                )
                                "UserAccepted" -> {
                                    updateState(state.copy(status = "Claim approved — provisioning secret..."))
                                    appendLog("Playit claim approved! Exchanging for secret key...")
                                    break
                                }
                                "UserRejected" -> {
                                    updateState(state.copy(status = "Claim rejected — tap Reset Claim"))
                                    appendLog("Playit claim rejected by user.")
                                    claimActive.set(false)
                                    return@Thread
                                }
                            }
                        } else if (data == "CodeExpired" || data == "InvalidCode") {
                            appendLog("Playit claim code expired ($data), generating fresh code...")
                            claimActive.set(false)
                            currentClaimCode = ""
                            startClaimFlow(forceNew = true)
                            return@Thread
                        }
                    }
                    try { Thread.sleep(2000L) } catch (_: InterruptedException) { return@Thread }
                }

                // Step 2: Exchange claim code for agent secret key
                while (active.get() && claimGeneration.get() == gen) {
                    val reqBody = JSONObject().put("code", code).toString()
                    val resp = postJson("https://api.playit.gg/claim/exchange", reqBody)
                    if (resp != null && resp.optString("status") == "success") {
                        val secret = resp.optJSONObject("data")?.optString("secret_key", "").orEmpty()
                        if (secret.isNotBlank()) {
                            appendLog("Secret received! Provisioning playitd over IPC v3...")
                            val escaped = JSONObject.quote(secret)
                            sendIpc("""{"type":"set_secret","secret":$escaped}""")
                            updateState(state.copy(status = "Secret provisioned — connecting tunnels..."))
                            currentClaimCode = ""
                            claimActive.set(false)
                            return@Thread
                        }
                    }
                    try { Thread.sleep(1500L) } catch (_: InterruptedException) { return@Thread }
                }
            } catch (e: Exception) {
                appendLog("Playit claim error: ${e.message}")
                updateState(state.copy(status = "Claim error: ${e.message}"))
            } finally {
                if (claimGeneration.get() == gen) {
                    claimActive.set(false)
                }
            }
        }, "Playit-Claim").apply { isDaemon = true }.start()
    }

    private fun postJson(endpoint: String, jsonBody: String): JSONObject? {
        return try {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "PumpkinPocket/0.3.2 playit/2.1.1")
            }
            try {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (text.trimStart().startsWith("{")) JSONObject(text) else null
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            appendLog("HTTP error ($endpoint): ${e.message}")
            null
        }
    }

    private fun sendIpc(requestJson: String) {
        val writer = stdinWriter ?: return
        val id = nextReqId.getAndIncrement()
        val envelope = """{"ipc_version":3,"request_id":$id,"request":$requestJson}"""
        try {
            synchronized(writer) {
                writer.write(envelope)
                writer.newLine()
                writer.flush()
            }
        } catch (_: Exception) {}
    }

    private fun handleIpcLine(line: String, javaPort: Int, bedrockPort: Int, activeProc: Process? = null) {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return
        try {
            val root = JSONObject(trimmed)
            // playitd v2.1.1 wraps messages as {"message_kind":"event|response|hello","data":{...}}.
            when (root.optString("message_kind")) {
                "hello" -> return
                "event" -> {
                    val ev = root.optJSONObject("data")?.optJSONObject("event") ?: return
                    when (ev.optString("type")) {
                        "lifecycle" -> parseLifecycle(ev.optJSONObject("data"), javaPort, bedrockPort)
                        "log" -> {
                            val msg = ev.optJSONObject("data")?.optString("message", "").orEmpty()
                            if (msg.isNotBlank()) {
                                appendLog(msg)
                                handleWatchdogLine(msg, fromLogFile = false, expectedProc = activeProc)
                                if (msg.contains("Waiting for frontend secret provisioning", ignoreCase = true)) {
                                    startClaimFlow()
                                }
                            }
                        }
                    }
                    return
                }
                "response" -> {
                    val envelope = root.optJSONObject("data")
                    val response = envelope?.optJSONObject("response") ?: return
                    val data = response.optJSONObject("data")
                    when (response.optString("type")) {
                        "account_login_url" -> {
                            val url = data?.optString("login_url", "").orEmpty()
                            if (url.startsWith("http")) {
                                updateState(state.copy(claimUrl = url))
                                appendLog("Playit dashboard URL: $url")
                            }
                        }
                        "subscribe" -> {
                            val snapshot = data?.optJSONObject("snapshot")
                            parseLifecycle(snapshot?.optJSONObject("lifecycle"), javaPort, bedrockPort)
                        }
                        "state" -> parseLifecycle(data, javaPort, bedrockPort)
                        "set_secret" -> {
                            val accepted = data?.optBoolean("accepted", false) ?: false
                            appendLog("playitd set_secret accepted=$accepted")
                        }
                        "error" -> {
                            val msg = data?.optString("message", "IPC error").orEmpty()
                            if (msg.isNotBlank()) appendLog("Playit IPC error: $msg")
                        }
                    }
                    return
                }
            }
            val event = root.optJSONObject("event")
            if (event != null) {
                when (event.optString("type")) {
                    "lifecycle" -> parseLifecycle(event.optJSONObject("data"), javaPort, bedrockPort)
                    "log" -> {
                        val log = event.optJSONObject("data")
                        val msg = log?.optString("message", "").orEmpty()
                        if (msg.isNotBlank()) {
                            appendLog(msg)
                            handleWatchdogLine(msg, fromLogFile = false, expectedProc = activeProc)
                            if (msg.contains("Waiting for frontend secret provisioning", ignoreCase = true)) {
                                startClaimFlow()
                            }
                        }
                    }
                }
                return
            }
            val response = root.optJSONObject("response")
            if (response != null) {
                val data = response.optJSONObject("data")
                when (response.optString("type")) {
                    "account_login_url" -> {
                        val url = data?.optString("login_url", "").orEmpty()
                        if (url.startsWith("http")) {
                            updateState(state.copy(claimUrl = url))
                            appendLog("Playit dashboard URL: $url")
                        }
                    }
                    "subscribe" -> {
                        val snapshot = data?.optJSONObject("snapshot")
                        parseLifecycle(snapshot?.optJSONObject("lifecycle"), javaPort, bedrockPort)
                    }
                    "state" -> parseLifecycle(data, javaPort, bedrockPort)
                    "set_secret" -> {
                        val accepted = data?.optBoolean("accepted", false) ?: false
                        appendLog("playitd set_secret accepted=$accepted")
                    }
                    "error" -> {
                        val msg = data?.optString("message", "IPC error").orEmpty()
                        if (msg.isNotBlank()) appendLog("Playit IPC error: $msg")
                    }
                }
                return
            }
            root.optJSONObject("lifecycle")?.let { parseLifecycle(it, javaPort, bedrockPort) }
        } catch (_: Exception) {}
    }

    private fun parseLifecycle(lifecycle: JSONObject?, javaPort: Int, bedrockPort: Int) {
        if (lifecycle == null) return
        when (lifecycle.optString("state")) {
            "waiting_for_secret" -> {
                startClaimFlow()
            }
            "has_invalid_secret" -> {
                val msg = lifecycle.optJSONObject("data")?.optString("message", "Invalid secret") ?: "Invalid secret"
                appendLog("Playit secret invalid ($msg) — starting fresh claim flow...")
                updateState(state.copy(status = "Invalid secret — tap Claim URL to re-link"))
                startClaimFlow(forceNew = true)
            }
            "starting" -> updateState(state.copy(running = true, status = "Connecting to Playit.gg..."))
            "running" -> {
                claimActive.set(false)
                claimGeneration.incrementAndGet()
                val data = lifecycle.optJSONObject("data") ?: return
                val agentId = data.optString("agent_id", state.agentId)
                val rawLink = data.optString("login_link", "").ifBlank { state.claimUrl }
                val loginLink = if (rawLink == "null") state.claimUrl else rawLink
                var javaAddr = ""
                var bedrockAddr = ""
                val tunnels = data.optJSONArray("tunnels")
                if (tunnels != null) {
                    for (i in 0 until tunnels.length()) {
                        val t = tunnels.optJSONObject(i) ?: continue
                        val display = t.optString("display_address", "")
                        val dest = t.optString("destination", "")
                        if (dest.contains(":$javaPort") || dest.contains("25565")) {
                            javaAddr = display
                        } else if (dest.contains(":$bedrockPort") || dest.contains("19132")) {
                            bedrockAddr = display
                        } else if (javaAddr.isBlank()) {
                            javaAddr = display
                        } else if (bedrockAddr.isBlank()) {
                            bedrockAddr = display
                        }
                    }
                }
                val count = tunnels?.length() ?: 0
                if (count > 0) {
                    healthTracker.recordHealthy(System.currentTimeMillis())
                }
                val statusMsg = when {
                    count >= 2 -> "Dual tunnels live (Java + Bedrock)"
                    count == 1 -> "1 tunnel live — add 2nd tunnel in playit.gg"
                    else -> "Agent linked — add Java TCP & Bedrock NetherNet tunnels"
                }
                updateState(
                    state.copy(
                        running = true,
                        status = statusMsg,
                        agentId = agentId,
                        claimUrl = loginLink,
                        javaPublicAddress = javaAddr.ifBlank { state.javaPublicAddress },
                        bedrockPublicAddress = bedrockAddr.ifBlank { state.bedrockPublicAddress }
                    )
                )
            }
            "error", "disabled_over_limit" -> {
                val msg = lifecycle.optJSONObject("data")?.optString("message", "Error") ?: "Error"
                updateState(state.copy(status = "Playit error: $msg"))
                appendLog("Playit error: $msg")
            }
        }
    }

    private fun fetchPublicIp(): String {
        return try {
            val conn = (URL("https://api.ipify.org").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
            }
            conn.inputStream.bufferedReader().use { it.readText().trim() }
        } catch (_: Exception) {
            ""
        }
    }

    private fun appendLog(line: String) {
        synchronized(logBuffer) {
            if (logBuffer.size >= 120) logBuffer.removeFirst()
            logBuffer.addLast(line)
            updateState(state.copy(logs = logBuffer.toList()))
        }
        onLog("[Playit] $line")
    }

    private fun updateState(next: PlayitTelemetry) {
        state = next
        onUpdate(next)
    }

    companion object {
        private const val LOG_POLL_INTERVAL_MS = 3_000L
        private const val LOG_FILE_ACTIVE_GRACE_MS = 15_000L
        private const val MAX_LOG_CHUNK_BYTES = 64 * 1024
        private const val AUTO_HEAL_RESTART_DELAY_MS = 1_000L
    }
}
