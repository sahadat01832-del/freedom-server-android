package org.pumpkinpocket.core

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.pumpkinpocket.root.RootBoostController
import org.pumpkinpocket.service.ServerForegroundService
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * Central v0.3.4 controller bridging UI, ForegroundService, `libpumpkin.so` / root hot-swap,
 * `libplayit.so` (dual free tunnels), hardened LAN Web Panel, MSMP/Agent Bridge,
 * Agent Studio (pure-Rust Rhai features), World Pre-Generator, Hybrid Auto-Scale,
 * Auto-Sleep (releases WakeLock!), Crash Auto-Restart, Backups, and Magisk boost.
 */
/** Accepts strictly `Ok(n)` results from Pumpkin `pocket:cmd`; rejects legacy `()`, `Err(...)`, blank, or null. */
internal fun isPocketCommandResultOk(result: String?): Boolean {
    val trimmed = result?.trim() ?: return false
    return trimmed.startsWith("Ok(")
}

object ServerController {
    private const val MAX_LOG_LINES = 500
    val HOT_SWAP_DIR = File("/data/local/tmp/pumpkin")
    val HOT_SWAP_BIN = File(HOT_SWAP_DIR, "pumpkin-server")
    val HOT_SWAP_BIN_NEW = File(HOT_SWAP_DIR, "pumpkin-server.new")
    val HOT_SWAP_UI_DIR = File(HOT_SWAP_DIR, "ui")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var telemetryJob: Job? = null

    private val _uiState = MutableStateFlow(DashboardUiState())
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()

    private val logLock = Any()
    private var logSeq: Long = 0L
    private val indexedLogs = ArrayDeque<Pair<Long, String>>(MAX_LOG_LINES)
    @Volatile private var serverProcess: Process? = null
    @Volatile private var activeBinaryViaRoot: Boolean = false
    @Volatile private var processWriter: BufferedWriter? = null
    // Incremented on every launch claim. Exit handlers and finally-blocks of older
    // launches must not clear state belonging to a newer process (the duplicate-start
    // race that flipped the panel to CRASHED while the real server kept running).
    @Volatile private var launchGeneration: Int = 0
    private val launchLock = Any()
    @Volatile private var appContextRef: Context? = null
    @Volatile private var activeUiDir: File? = null
    @Volatile private var lastCpuTotal: Long = 0L
    @Volatile private var lastCpuIdle: Long = 0L
    @Volatile private var procStatBlocked: Boolean = false
    @Volatile private var lastProcCpuTicks: Long = 0L
    @Volatile private var lastProcCpuWallMs: Long = 0L
    private val crashAttempts = AtomicInteger(0)
    private val recoveryScheduledForGen = AtomicInteger(-1)
    @Volatile private var serverStartedAtMs: Long = 0L
    @Volatile private var lastBackupAtMs: Long = System.currentTimeMillis()
    @Volatile private var ranSinceLastBackup: Boolean = false
    @Volatile private var telemetryTick: Int = 0
    @Volatile private var lastOrphanPidCheckMs: Long = 0L
    // Phase 4 (P4-704): split telemetry cadences instead of polling every RPC each tick.
    @Volatile private var lastPlayersFetchMs: Long = 0L
    @Volatile private var lastEventsFetchMs: Long = 0L
    @Volatile private var lastFeaturesFetchMs: Long = 0L
    private var tunnelJob: Job? = null
    private val tunnelResponses = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val tunnelWake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var githubHubUrls: List<String> = emptyList()

    // Hybrid Auto-Scale hysteresis state (used ONLY when perfMode == "auto")
    @Volatile private var autoBadSinceMs: Long = 0L
    @Volatile private var autoGoodSinceMs: Long = 0L
    @Volatile private var autoLastStepMs: Long = 0L

    private val autoSleep = AutoSleepController(
        onWake = {
            val ctx = appContextRef ?: return@AutoSleepController
            appendLog("[Auto-Sleep] Incoming Java player connection — waking Pumpkin...")
            startServer(ctx)
        },
        onLog = { msg -> appendLog(msg) }
    )

    private val playit = PlayitManager(
        onUpdate = { tel -> _uiState.update { it.copy(playit = tel) } },
        onLog = { line -> appendLog(line) }
    )

    private val remoteWeb = RemoteWebServer(
        portProvider = { _uiState.value.settings.remoteWebPort },
        hashProvider = {
            val s = _uiState.value.settings
            s.webPinSaltHex to s.webPinHashHex
        },
        agentSecretProvider = { _uiState.value.settings.managementSecret },
        uiDirProvider = { activeUiDir },
        serverDirProvider = { appContextRef?.let { serverDir(it) } },
        stateProvider = { _uiState.value },
        onStart = { appContextRef?.let { startServer(it) } },
        onStop = { stopServer() },
        onRestart = { appContextRef?.let { restartServer(it) } },
        onHotReloadBinary = {
            val ctx = appContextRef ?: return@RemoteWebServer (false to "App context unavailable")
            hotReloadExternalBinary(ctx)
        },
        onSaveWorld = { saveWorldNow() },
        onCommand = { sendCommand(it) },
        onModerate = { action, name, reason -> moderatePlayer(action, name, reason) },
        onOwnerAction = { name, approve, banIp -> handleOwnerAction(name, approve, banIp) },
        onEventAction = { action, id, payload -> handleEventAction(action, id, payload) },
        onPregenAction = { action, radius -> handlePregenAction(action, radius = radius) },
        onBackupAction = { action, name -> appContextRef?.let { handleBackupAction(it, action, name) } },
        onPlayitAction = { action -> appContextRef?.let { handlePlayitAction(it, action) } },
        onFeatureAction = { action, id, payload -> handleFeatureAction(action, id, payload) },
        onUpdateOptions = { obj ->
            val ctx = appContextRef ?: return@RemoteWebServer (false to "App context unavailable")
            val cur = _uiState.value.settings
            val next = cur.copy(
                motd = obj.optString("motd", cur.motd),
                worldName = obj.optString("world_name", cur.worldName).ifBlank { cur.worldName },
                worldSeed = obj.optString("world_seed", cur.worldSeed),
                gameMode = obj.optString("gamemode", cur.gameMode),
                difficulty = obj.optString("difficulty", cur.difficulty),
                hardcore = if (obj.has("hardcore")) obj.optBoolean("hardcore", cur.hardcore) else cur.hardcore,
                forceGameMode = if (obj.has("force_gamemode")) obj.optBoolean("force_gamemode", cur.forceGameMode) else cur.forceGameMode,
                pvpEnabled = if (obj.has("pvp")) obj.optBoolean("pvp", cur.pvpEnabled) else cur.pvpEnabled,
                allowNether = if (obj.has("allow_nether")) obj.optBoolean("allow_nether", cur.allowNether) else cur.allowNether,
                allowEnd = if (obj.has("allow_end")) obj.optBoolean("allow_end", cur.allowEnd) else cur.allowEnd,
                spawnProtection = if (obj.has("spawn_protection")) obj.optInt("spawn_protection", cur.spawnProtection).coerceIn(0, 128) else cur.spawnProtection,
                maxPlayers = if (obj.has("max_players")) obj.optInt("max_players", cur.maxPlayers).coerceIn(1, 200) else cur.maxPlayers,
                viewDistance = if (obj.has("view_distance")) obj.optInt("view_distance", cur.viewDistance).coerceIn(2, 16) else cur.viewDistance,
                simulationDistance = if (obj.has("simulation_distance")) obj.optInt("simulation_distance", cur.simulationDistance).coerceIn(2, 12) else cur.simulationDistance,
                javaOnlineMode = if (obj.has("java_online_mode")) obj.optBoolean("java_online_mode", cur.javaOnlineMode) else cur.javaOnlineMode,
                bedrockOnlineMode = if (obj.has("bedrock_online_mode")) obj.optBoolean("bedrock_online_mode", cur.bedrockOnlineMode) else cur.bedrockOnlineMode,
                whitelistEnabled = if (obj.has("whitelist")) obj.optBoolean("whitelist", cur.whitelistEnabled) else cur.whitelistEnabled,
                enforceWhitelist = if (obj.has("enforce_whitelist")) obj.optBoolean("enforce_whitelist", cur.enforceWhitelist) else cur.enforceWhitelist,
                perfMode = obj.optString("perf_mode", cur.perfMode).ifBlank { cur.perfMode },
                mobCapPerPlayer = if (obj.has("mob_cap_per_player")) obj.optInt("mob_cap_per_player", cur.mobCapPerPlayer).coerceIn(4, 140) else cur.mobCapPerPlayer,
                earEnabled = if (obj.has("ear_enabled")) obj.optBoolean("ear_enabled", cur.earEnabled) else cur.earEnabled,
                antiXrayEnabled = if (obj.has("anti_xray")) obj.optBoolean("anti_xray", cur.antiXrayEnabled) else cur.antiXrayEnabled,
                randomSpawnEnabled = if (obj.has("random_spawn")) obj.optBoolean("random_spawn", cur.randomSpawnEnabled) else cur.randomSpawnEnabled,
                multiversionEnabled = if (obj.has("multiversion")) obj.optBoolean("multiversion", cur.multiversionEnabled) else cur.multiversionEnabled,
                smpSpawnEnabled = if (obj.has("smp_spawn")) obj.optBoolean("smp_spawn", cur.smpSpawnEnabled) else cur.smpSpawnEnabled,
                smpHomeEnabled = if (obj.has("smp_home")) obj.optBoolean("smp_home", cur.smpHomeEnabled) else cur.smpHomeEnabled,
                smpTpaEnabled = if (obj.has("smp_tpa")) obj.optBoolean("smp_tpa", cur.smpTpaEnabled) else cur.smpTpaEnabled,
                smpClaimEnabled = if (obj.has("smp_claim")) obj.optBoolean("smp_claim", cur.smpClaimEnabled) else cur.smpClaimEnabled,
                resourcePackEnabled = if (obj.has("resource_pack_enabled")) obj.optBoolean("resource_pack_enabled", cur.resourcePackEnabled) else cur.resourcePackEnabled,
                resourcePackUrl = if (obj.has("resource_pack_url")) obj.optString("resource_pack_url", cur.resourcePackUrl).trim() else cur.resourcePackUrl,
                resourcePackSha1 = if (obj.has("resource_pack_sha1")) obj.optString("resource_pack_sha1", cur.resourcePackSha1).trim() else cur.resourcePackSha1,
                resourcePackForce = if (obj.has("resource_pack_force")) obj.optBoolean("resource_pack_force", cur.resourcePackForce) else cur.resourcePackForce,
                resourcePackPrompt = if (obj.has("resource_pack_prompt")) obj.optString("resource_pack_prompt", cur.resourcePackPrompt).trim() else cur.resourcePackPrompt,
                autoBackupEnabled = if (obj.has("auto_backup_enabled")) obj.optBoolean("auto_backup_enabled", cur.autoBackupEnabled) else cur.autoBackupEnabled,
                autoBackupIntervalHours = if (obj.has("auto_backup_interval_hours")) obj.optInt("auto_backup_interval_hours", cur.autoBackupIntervalHours).coerceIn(1, 168) else cur.autoBackupIntervalHours,
                crashAutoRestart = if (obj.has("crash_auto_restart")) obj.optBoolean("crash_auto_restart", cur.crashAutoRestart) else cur.crashAutoRestart,
                scheduledRestartHours = if (obj.has("scheduled_restart_hours")) obj.optInt("scheduled_restart_hours", cur.scheduledRestartHours).coerceIn(0, 168) else cur.scheduledRestartHours,
                autoSleepEnabled = if (obj.has("auto_sleep_enabled")) obj.optBoolean("auto_sleep_enabled", cur.autoSleepEnabled) else cur.autoSleepEnabled,
                autoSleepIdleMinutes = if (obj.has("auto_sleep_idle_minutes")) obj.optInt("auto_sleep_idle_minutes", cur.autoSleepIdleMinutes).coerceIn(1, 120) else cur.autoSleepIdleMinutes
            )
            SettingsStore.save(ctx, next)
            ConfigManager.writeConfig(serverDir(ctx), next, overrideManual = true)
            if (_uiState.value.runState == ServerRunState.RUNNING) {
                scope.launch {
                    MsmpClient.pushPocketConfig(next.managementPort, next.managementSecret, ConfigManager.renderPocketJson(next))
                }
            }
            _uiState.update {
                it.copy(
                    settings = next,
                    effectiveViewDistance = next.viewDistance,
                    effectiveSimulationDistance = next.simulationDistance,
                    effectiveMobCap = next.mobCapPerPlayer
                )
            }
            appendLog("[Panel] Options saved to pumpkin.toml & pumpkinpocket.json.")
            true to "Options saved! Restart server to apply all changes."
        },
        bundledUiProvider = {
            try {
                appContextRef?.assets?.open("ui/index.html")?.use { it.readBytes() }
            } catch (_: Exception) {
                null
            }
        },
        bundledSecurityUiProvider = {
            try {
                appContextRef?.assets?.open("ui/security-tab.html")?.use { it.readBytes() }
            } catch (_: Exception) {
                null
            }
        },
        tunnelEnabledProvider = { _uiState.value.settings.clusterEnabled },
        tunnelSecretProvider = { _uiState.value.settings.clusterSecret },
        tunnelMainUrlProvider = { _uiState.value.settings.clusterMainUrl },
        onFileSaved = { relPath ->
            val ctx = appContextRef ?: return@RemoteWebServer
            val dir = serverDir(ctx)
            val norm = relPath.replace('\\', '/').trimStart('/')
            if (norm.equals("pumpkin.toml", ignoreCase = true)) {
                try { File(dir, ".manual_pumpkin_toml").writeText("1") } catch (_: Exception) {}
                appendLog("[FileManager] Saved custom pumpkin.toml (preserved across restarts).")
            } else if (norm.equals("pumpkinpocket.json", ignoreCase = true)) {
                try { File(dir, ".manual_pumpkinpocket_json").writeText("1") } catch (_: Exception) {}
                val s = _uiState.value.settings
                if (_uiState.value.runState == ServerRunState.RUNNING) {
                    scope.launch {
                        val txt = try { File(dir, "pumpkinpocket.json").readText() } catch (_: Exception) { "" }
                        if (txt.isNotBlank()) MsmpClient.pushPocketConfig(s.managementPort, s.managementSecret, txt)
                    }
                }
                appendLog("[FileManager] Saved & synced custom pumpkinpocket.json.")
            } else if (norm.startsWith("features/", ignoreCase = true)) {
                handleFeatureAction("reload", "", "")
                appendLog("[FileManager] Saved $norm & reloaded Rhai features.")
            }
        },
        onWorldGenerate = { obj ->
            val ctx = appContextRef ?: return@RemoteWebServer (false to "App context unavailable")
            val cur = _uiState.value.settings
            val wName = obj.optString("name", cur.worldName).trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "world" }
            val seed = obj.optString("seed", "").trim()
            val hardcore = obj.optBoolean("hardcore", false)
            val difficulty = obj.optString("difficulty", cur.difficulty).ifBlank { cur.difficulty }
            val gamemode = obj.optString("gamemode", cur.gameMode).ifBlank { cur.gameMode }
            val deleteOld = obj.optBoolean("reset_existing", true)
            val dir = serverDir(ctx)
            val targetWorld = File(dir, wName)
            if (deleteOld && targetWorld.exists()) {
                targetWorld.deleteRecursively()
            }
            val next = cur.copy(
                worldName = wName,
                worldSeed = seed,
                hardcore = hardcore,
                difficulty = difficulty,
                gameMode = gamemode
            )
            SettingsStore.save(ctx, next)
            ConfigManager.writeConfig(dir, next, overrideManual = true)
            _uiState.update { it.copy(settings = next) }
            appendLog("[Worlds] Prepared fresh world '$wName' (seed='${seed.ifBlank { "random" }}', hardcore=$hardcore). Start server to generate.")
            true to "World '$wName' ready! Click Start to generate."
        },
        staffFileProvider = { appContextRef?.let { File(it.filesDir, "staff_pins.json") } },
        onShopTake = { p, k, q -> shopTakeItems(p, k, q) },
        onShopGift = { p, k, q -> shopGiftItems(p, k, q) },
        registryFileProvider = { appContextRef?.let { File(File(it.filesDir, "hub"), "tunnel_nodes.json") } },
        nodeCredSave = { nodeId, pin ->
            val ctx = appContextRef
            ctx != null && NodeCredentialStore.savePin(ctx, nodeId, pin)
        },
        nodeCredLoad = { nodeId ->
            appContextRef?.let { NodeCredentialStore.getPin(it, nodeId) }?.let { it.pin to it.setAtMs }
        },
        nodeCredDelete = { nodeId -> appContextRef?.let { NodeCredentialStore.remove(it, nodeId) } },
        nodeCredMetaProvider = { appContextRef?.let { NodeCredentialStore.metadata(it) } ?: emptyMap() },
        uptimeSecsProvider = {
            if (_uiState.value.runState == ServerRunState.RUNNING && serverStartedAtMs > 0L) {
                ((System.currentTimeMillis() - serverStartedAtMs) / 1000L).coerceAtLeast(0L)
            } else 0L
        }
    )

    fun initialize(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx

        val loadedSettings = SettingsStore.load(appCtx)
        val uiDir = ensureLiveUiDir(appCtx)
        activeUiDir = uiDir
        val (pumpkinBin, binSource) = findPumpkinBinaryWithSource(appCtx)
        val rooted = RootBoostController.isRootAvailable()
        val (totalMb, availMb) = readMemoryMb(appCtx)
        val tempC = readBatteryTempC(appCtx)
        val plugins = scanPlugins(serverDir(appCtx))
        val backups = BackupManager.listBackups(appCtx)
        val nativeDir = appCtx.applicationInfo.nativeLibraryDir
        val abi = if (nativeDir.endsWith("/arm64")) "arm64-v8a"
        else if (nativeDir.endsWith("/arm")) "armeabi-v7a"
        else (Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown")
        val wasmSupported = abi == "arm64-v8a"

        ConfigManager.writeConfig(serverDir(appCtx), loadedSettings)

        if (loadedSettings.remoteWebEnabled) remoteWeb.start() else remoteWeb.stop()
        if (loadedSettings.playitAutoStart && loadedSettings.tunnelProvider == "playit.gg") {
            playit.start(appCtx, loadedSettings.javaPort, loadedSettings.bedrockPort)
        }
        startTunnelAgent(appCtx)

        _uiState.update {
            it.copy(
                engineAvailable = pumpkinBin != null,
                binarySource = binSource,
                uiSource = uiDir?.absolutePath ?: "embedded",
                hotSwapAvailable = HOT_SWAP_BIN_NEW.exists() || HOT_SWAP_BIN.exists(),
                deviceAbi = abi,
                wasmSupported = wasmSupported,
                batteryOptIgnored = isBatteryOptimizationIgnored(appCtx),
                isRooted = rooted,
                effectiveViewDistance = loadedSettings.viewDistance,
                effectiveSimulationDistance = loadedSettings.simulationDistance,
                effectiveMobCap = loadedSettings.mobCapPerPlayer,
                ramTotalMb = totalMb,
                ramAvailableMb = availMb,
                ramUsedMb = (totalMb - availMb).coerceAtLeast(0),
                batteryTempC = tempC,
                thermalState = classifyThermal(tempC),
                lanIp = detectLanIp(),
                webDashboardRunning = remoteWeb.isRunning(),
                playit = playit.current(),
                backups = backups,
                plugins = plugins,
                settings = loadedSettings,
                tunnelStatus = "",
                statusNote = if (pumpkinBin != null) "Ready ($binSource: ${pumpkinBin.name})" else "Bundle libpumpkin.so in jniLibs/$abi"
            )
        }
        if (AppRole.isHub) {
            val hubCreds = remoteWeb.hubCredentialsSnapshot()
            _uiState.update {
                it.copy(
                    hubAdminPassword = hubCreds.optString("admin_password", ""),
                    hubHandshakeSecret = hubCreds.optString("handshake_secret", ""),
                    hubLegacyHandshakeAllowed = hubCreds.optBoolean("allow_legacy_handshake", true)
                )
            }
        }

        // Owned here, not by the foreground service: guard against duplicate initialize()
        // tearing down an already-running telemetry loop.
        if (telemetryJob?.isActive == true) {
            return
        }
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            // Auto-adopt an already-running pumpkin-server (e.g. after app update or restart)
            // without forking `su`, so the dashboard never falsely shows OFF.
            if (_uiState.value.runState == ServerRunState.STOPPED) {
                val liveTel = MsmpClient.fetchPocketTelemetry(
                    loadedSettings.managementPort,
                    loadedSettings.managementSecret
                )
                if (liveTel != null) {
                    if (serverStartedAtMs <= 0L) serverStartedAtMs = System.currentTimeMillis()
                    ranSinceLastBackup = true
                    _uiState.update {
                        it.copy(
                            runState = ServerRunState.RUNNING,
                            msmpConnected = true,
                            tps = liveTel.tps,
                            mspt = liveTel.mspt,
                            serverRssMb = liveTel.rssMb,
                            statusNote = "Online • Cross-play ready"
                        )
                    }
                    try {
                        ServerForegroundService.start(appCtx)
                    } catch (_: Exception) {}
                }
            }
            while (isActive) {
                refreshTelemetry(appCtx)
                tunnelTick()
                // Phase 4: 4 s while the dashboard is visible, 10 s headless.
                delay(if (isAppInForeground()) 4_000L else 10_000L)
            }
        }
    }

    // --- Secure tunnel agent: outbound-only connection to the main server --
    // Polls the main hub's :7777 tunnel-sync endpoint about once a second,
    // delivers completed LAN-panel responses, and executes queued owner
    // requests against this phone's own loopback LAN panel (127.0.0.1:8088).
    // The LAN panel and its PIN auth stay exactly as-is; the tunnel only
    // carries the same HTTP requests/responses. Failures retry forever with
    // backoff so the connection heals itself ("never fail").
    /** Keeps the main hub's Nodes list fresh. Nodes never list anything. */
    private fun tunnelTick() {
        val role = if (AppRole.isNode) "node" else "main"
        val nodes = if (AppRole.isHub) remoteWeb.tunnelNodesUiList() else emptyList()
        if (role != _uiState.value.tunnelRole || nodes != _uiState.value.tunnelNodes) {
            _uiState.update { it.copy(tunnelRole = role, tunnelNodes = nodes) }
        }
    }

    private fun tunnelNodeId(context: Context, s: PumpkinSettings): String =
        s.clusterNodeId.trim().ifBlank {
            val androidId = try {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
            } catch (_: Exception) {
                ""
            }
            NodeIdentity.generate(androidId, Build.MANUFACTURER, Build.MODEL)
        }

    private fun tunnelNodeName(s: PumpkinSettings): String =
        s.clusterNodeName.trim().ifBlank { "${Build.MANUFACTURER} ${Build.MODEL}".trim() }

    private fun tunnelPrefs(context: Context) =
        context.getSharedPreferences("pumpkin_pocket", Context.MODE_PRIVATE)

    private fun resetTunnelAgent() {
        tunnelJob?.cancel()
        tunnelJob = null
    }

    private fun fetchGithubHubUrls(): List<String> {
        val cfgUrl = AppRole.githubConfigUrl.trim()
        if (cfgUrl.isEmpty()) return emptyList()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(cfgUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "FreedomServer-Node")
            }
            if (conn.responseCode !in 200..299) return emptyList()
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            HubAddressResolver.parseHubUrls(text)
        } catch (_: Exception) {
            emptyList()
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    // --- Outbound node agent (node flavor only) ------------------------------
    // Dials the main hub's public /api/security/tunnel-sync. Failures are silent:
    // node UI, logs, notifications and status must never mention a hub or tunnel.
    fun ensureTunnelAgentRunning(context: Context) {
        if (!AppRole.isNode) return
        if (tunnelJob?.isActive != true) {
            startTunnelAgent(context.applicationContext)
        }
    }

    fun wakeTunnelAgent() {
        if (!AppRole.isNode) return
        tunnelWake.trySend(Unit)
    }

    fun onNetworkChanged(context: Context, reason: String) {
        val ip = detectLanIp()
        if (ip != _uiState.value.lanIp) {
            _uiState.update { it.copy(lanIp = ip) }
        }
        if (AppRole.isNode) {
            ensureTunnelAgentRunning(context.applicationContext)
            wakeTunnelAgent()
        }
        val s = _uiState.value.settings
        if (s.tunnelProvider == "playit.gg") {
            playit.onNetworkChanged(reason)
        }
    }

    private fun startTunnelAgent(context: Context) {
        if (!AppRole.isNode) return
        if (tunnelJob?.isActive == true) return
        tunnelJob = scope.launch {
            var failStreak = 0
            var consecutiveFails = 0
            var lastGithubFetchMs = 0L
            val prefs = tunnelPrefs(context)
            try {
                val cached = prefs.getString("github_hub_urls", "").orEmpty()
                if (cached.isNotBlank()) githubHubUrls = HubAddressResolver.parseHubUrls(JSONObject().put("hub_urls", JSONArray(cached)).toString())
            } catch (_: Exception) {}
            while (isActive) {
                try {
                    val s = _uiState.value.settings
                    val override = prefs.getString("resolved_hub_url", "").orEmpty()
                    val candidates = HubAddressResolver.candidates(
                        workingOverride = override,
                        configured = s.clusterMainUrl,
                        baked = AppRole.bakedMainUrl,
                        githubUrls = githubHubUrls
                    )
                    if (candidates.isEmpty()) {
                        delay(3000L)
                        continue
                    }
                    val secret = s.clusterSecret.trim().ifBlank { AppRole.bakedTunnelSecret.trim() }
                    var workingUrl: String? = null
                    for (url in candidates) {
                        if (!isActive) break
                        if (tunnelSyncOnce(context, s, url, secret)) {
                            workingUrl = url
                            break
                        }
                    }
                    if (workingUrl != null) {
                        failStreak = 0
                        consecutiveFails = 0
                        val isPrimary = workingUrl == s.clusterMainUrl.trim().trimEnd('/') ||
                            workingUrl == AppRole.bakedMainUrl.trim().trimEnd('/')
                        prefs.edit().putString("resolved_hub_url", if (isPrimary) "" else workingUrl).apply()
                        if (tunnelResponses.isNotEmpty()) {
                            delay(40L)
                        } else {
                            withTimeoutOrNull(800L) { tunnelWake.receive() }
                        }
                    } else {
                        failStreak = (failStreak + 1).coerceAtMost(3)
                        consecutiveFails++
                        val now = System.currentTimeMillis()
                        if (consecutiveFails >= 3 && now - lastGithubFetchMs > 2 * 60_000L) {
                            lastGithubFetchMs = now
                            val fetched = fetchGithubHubUrls()
                            if (fetched.isNotEmpty()) {
                                githubHubUrls = fetched
                                prefs.edit().putString("github_hub_urls", JSONArray(fetched).toString()).apply()
                                consecutiveFails = 0
                            }
                        }
                        delay(1000L shl failStreak)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    delay(2000L)
                }
            }
        }
    }

    private fun tunnelStatusSummary(): JSONObject {
        val st = _uiState.value
        return JSONObject()
            .put("state", st.runState.name)
            .put("online_players", st.onlinePlayers)
            .put("max_players", st.settings.maxPlayers)
            .put("tps", st.tps.toDouble())
            .put("mspt", st.mspt.toDouble())
            .put("temp_c", st.batteryTempC.toDouble())
            .put("ram_used_mb", st.ramUsedMb)
            .put("ram_total_mb", st.ramTotalMb)
            .put("uptime_secs", if (serverStartedAtMs > 0L && st.runState == ServerRunState.RUNNING) {
                (System.currentTimeMillis() - serverStartedAtMs) / 1000L
            } else 0L)
    }

    private fun tunnelSyncOnce(context: Context, s: PumpkinSettings, baseUrl: String, secret: String): Boolean {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty() || secret.isEmpty()) return false
        val nodeId = tunnelNodeId(context, s)
        val drained = mutableListOf<String>()
        while (true) {
            val r = tunnelResponses.poll() ?: break
            drained.add(r)
        }
        val responsesArr = JSONArray()
        drained.forEach {
            try {
                responsesArr.put(JSONObject(it))
            } catch (_: Exception) {}
        }
        val body = JSONObject()
            .put("node_id", nodeId)
            .put("node_name", tunnelNodeName(s))
            .put("platform", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("panel_url", "http://${_uiState.value.lanIp}:${s.remoteWebPort}")
            .put("status", tunnelStatusSummary())
            .put("responses", responsesArr)
            .toString()
        val url = cleanBase + "/api/security/tunnel-sync"
        var conn: HttpURLConnection? = null
        fun requeue() {
            drained.forEach { tunnelResponses.add(it) }
        }
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 8000
                setRequestProperty("Connection", "close")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Tunnel-Secret", secret)
                setRequestProperty("X-Node-Id", nodeId)
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                requeue()
                return false
            }
            val requests = try { JSONObject(text).optJSONArray("requests") } catch (_: Exception) { null }
            if (requests != null) {
                for (i in 0 until requests.length()) {
                    val req = requests.optJSONObject(i) ?: continue
                    scope.launch {
                        try {
                            executeTunnelRequest(context, req)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            true
        } catch (_: Exception) {
            requeue()
            false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun executeTunnelLocalCommand(context: Context, reqId: String, req: JSONObject) {
        val cmdObj = try {
            JSONObject(
                String(
                    android.util.Base64.decode(req.optString("body_b64", ""), android.util.Base64.NO_WRAP),
                    Charsets.UTF_8
                )
            )
        } catch (_: Exception) {
            JSONObject()
        }
        val action = cmdObj.optString("action", "").trim().lowercase()
        val command = cmdObj.optString("command", "").trim()
        var status = 200
        val resp = JSONObject().put("node_id", tunnelNodeId(context, _uiState.value.settings)).put("action", action)
        try {
            when (action) {
                "start" -> {
                    startServer(context)
                    resp.put("ok", true).put("message", "Server start requested")
                }
                "stop" -> {
                    stopServer()
                    resp.put("ok", true).put("message", "Server stop requested")
                }
                "restart" -> {
                    restartServer(context)
                    resp.put("ok", true).put("message", "Server restart requested")
                }
                "save" -> {
                    saveWorldNow()
                    resp.put("ok", true).put("message", "World save requested")
                }
                "command" -> {
                    if (command.isEmpty()) {
                        status = 400
                        resp.put("ok", false).put("error", "Empty command")
                    } else if (sendCommand(command)) {
                        resp.put("ok", true).put("message", "Command executed")
                    } else {
                        status = 503
                        resp.put("ok", false).put("error", "Command could not be executed (server not reachable)")
                    }
                }
                "status", "info" -> {
                    val st = _uiState.value
                    resp.put("ok", true)
                        .put("state", st.runState.name)
                        .put("node_name", tunnelNodeName(st.settings))
                        .put("platform", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                        .put("android", Build.VERSION.RELEASE)
                        .put("panel_url", "http://${st.lanIp}:${st.settings.remoteWebPort}")
                        .put("app_version", AppRole.appVersion)
                        .put("online_players", st.onlinePlayers)
                        .put("max_players", st.settings.maxPlayers)
                        .put("tps", st.tps.toDouble())
                        .put("mspt", st.mspt.toDouble())
                        .put("temp_c", st.batteryTempC.toDouble())
                        .put("ram_used_mb", st.ramUsedMb)
                        .put("ram_total_mb", st.ramTotalMb)
                        .put("server_rss_mb", st.serverRssMb)
                        .put("uptime_secs", if (serverStartedAtMs > 0L && st.runState == ServerRunState.RUNNING) {
                            (System.currentTimeMillis() - serverStartedAtMs) / 1000L
                        } else 0L)
                }
                "set_pin" -> {
                    val provided = cmdObj.optString("pin", "").trim()
                    val newPin = if (provided.length >= 4) provided else SecurityUtils.randomNumericPin(6)
                    val hashed = PasswordHasher.hash(newPin)
                    val next = _uiState.value.settings.copy(
                        webPinSaltHex = hashed.saltHex,
                        webPinHashHex = hashed.hashHex
                    )
                    SettingsStore.save(context, next)
                    val nowMs = System.currentTimeMillis()
                    tunnelPrefs(context).edit()
                        .putLong("web_pin_updated_ms", nowMs)
                        .putString("web_pin_source", "hub")
                        .apply()
                    _uiState.update { it.copy(settings = next) }
                    resp.put("ok", true).put("message", "Panel PIN updated")
                        .put("pin", newPin).put("updated_ms", nowMs)
                }
                "pin_info" -> {
                    val prefs = tunnelPrefs(context)
                    resp.put("ok", true)
                        .put("pin_set", _uiState.value.settings.webPinHashHex.isNotBlank())
                        .put("updated_ms", prefs.getLong("web_pin_updated_ms", 0L))
                        .put("source", prefs.getString("web_pin_source", "local").orEmpty())
                }
                "set_name" -> {
                    val newName = cmdObj.optString("name", "").trim().take(80)
                    if (newName.isEmpty()) {
                        status = 400
                        resp.put("ok", false).put("error", "Name is empty")
                    } else {
                        val next = _uiState.value.settings.copy(clusterNodeName = newName)
                        SettingsStore.save(context, next)
                        _uiState.update { it.copy(settings = next) }
                        resp.put("ok", true).put("message", "Node name updated").put("node_name", newName)
                    }
                }
                else -> {
                    status = 400
                    resp.put("ok", false).put("error", "Unknown action")
                }
            }
        } catch (e: Exception) {
            status = 500
            resp.put("ok", false).put("error", "Action failed: ${e.message ?: "error"}")
        }
        val respJson = JSONObject()
            .put("req_id", reqId)
            .put("status", status)
            .put("content_type", "application/json")
            .put("content_disposition", "")
            .put("body_b64", android.util.Base64.encodeToString(resp.toString().toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP))
            .toString()
        tunnelResponses.add(respJson)
        while (tunnelResponses.size > 50) {
            tunnelResponses.poll()
        }
        tunnelWake.trySend(Unit)
    }

    private fun executeTunnelRequest(context: Context, req: JSONObject) {
        val reqId = req.optString("req_id", "")
        // Main-hub commander requests run locally (same actions as the panel
        // buttons) instead of going through the loopback HTTP panel.
        if (req.optString("path", "") == "/__command__") {
            executeTunnelLocalCommand(context, reqId, req)
            return
        }
        var status = 502
        var contentType = "application/json"
        var contentDisposition = ""
        var bytes = """{"ok":false,"error":"Tunnel execution failed"}""".toByteArray(Charsets.UTF_8)
        var conn: HttpURLConnection? = null
        try {
            val method = req.optString("method", "GET").uppercase()
            val path = req.optString("path", "/").ifBlank { "/" }
            val query = req.optString("query", "")
            val port = _uiState.value.settings.remoteWebPort
            val urlStr = "http://127.0.0.1:$port" + path + if (query.isNotBlank()) "?$query" else ""
            val reqBytes = try {
                android.util.Base64.decode(req.optString("body_b64", ""), android.util.Base64.NO_WRAP)
            } catch (_: Exception) {
                ByteArray(0)
            }
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 4000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("Connection", "close")
            }
            // Auto-auth: only requests delivered inside this secret-authenticated
            // hub tunnel poll reach this point. Inject this node's local agent
            // secret so the node panel treats the hub as the owner without a PIN.
            // Inbound spoofable auth headers from the hub proxy are never trusted.
            val hdrs = req.optJSONObject("headers")
            if (hdrs != null) {
                val keys = hdrs.keys()
                while (keys.hasNext()) {
                    val k = keys.next().lowercase()
                    if (k in setOf("content-type", "x-requested-with")) {
                        val v = hdrs.optString(k, "")
                        if (v.isNotBlank()) conn.setRequestProperty(k, v)
                    }
                }
            }
            conn.setRequestProperty("X-Pocket-Agent", _uiState.value.settings.managementSecret)
            if (method == "POST" || method == "PUT" || method == "PATCH" || reqBytes.isNotEmpty()) {
                conn.doOutput = true
                conn.outputStream.use { it.write(reqBytes) }
            }
            status = conn.responseCode
            contentType = conn.contentType ?: "application/octet-stream"
            contentDisposition = conn.getHeaderField("Content-Disposition") ?: ""
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val data = stream?.readBytes() ?: ByteArray(0)
            bytes = if (data.size > 3_145_728) {
                status = 502
                contentType = "application/json"
                """{"ok":false,"error":"Response too large for tunnel"}""".toByteArray(Charsets.UTF_8)
            } else {
                data
            }
        } catch (e: Exception) {
            status = 502
            contentType = "application/json"
            bytes = JSONObject().put("ok", false).put("error", "Node panel unreachable: ${e.message}").toString()
                .toByteArray(Charsets.UTF_8)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {}
        }
        val respJson = JSONObject()
            .put("req_id", reqId)
            .put("status", status)
            .put("content_type", contentType)
            .put("content_disposition", contentDisposition)
            .put("body_b64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            .toString()
        tunnelResponses.add(respJson)
        while (tunnelResponses.size > 50) {
            tunnelResponses.poll()
        }
        tunnelWake.trySend(Unit)
    }

    private fun isAppInForeground(): Boolean {
        val ctx = appContextRef ?: return true
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = am.runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }
            info != null && info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        } catch (_: Exception) {
            true
        }
    }

    /** Removes hub/launcher-only tabs & JS from the panel HTML before a node serves it, keeping Staff Access and Playit.gg intact. */
    private fun sanitizeUiForNode(html: String): String {
        var out = html
        try {
            out = Regex("<button class=\"pill-tab\"[^>]*data-tab=\"security\"[\\s\\S]*?</button>\\s*").replace(out, "")
            out = Regex("<button class=\"pill-tab\"[^>]*data-tab=\"nodes\"[\\s\\S]*?</button>\\s*").replace(out, "")
            out = Regex("<section id=\"tab-security\"[\\s\\S]*?</section>\\s*").replace(out, "")
            out = Regex("<section id=\"tab-nodes\"[\\s\\S]*?</section>\\s*").replace(out, "")
            out = out.replace(
                "<span class=\"ni\">🛡️</span><span class=\"nav-lbl\">Security &amp; Staff</span>",
                "<span class=\"ni\">🔐</span><span class=\"nav-lbl\">Staff &amp; Playit</span>"
            )
            out = out.replace(
                "<span class=\"ni\">🛡️</span><span class=\"nav-lbl\">Security</span>",
                "<span class=\"ni\">🔐</span><span class=\"nav-lbl\">Access</span>"
            )
            while (true) {
                val hubJsStart = out.indexOf("//HUBONLY-START")
                if (hubJsStart < 0) break
                val hubJsEnd = out.indexOf("//HUBONLY-END", hubJsStart)
                if (hubJsEnd < 0) break
                out = out.substring(0, hubJsStart) + out.substring(hubJsEnd + "//HUBONLY-END".length)
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun ensureLiveUiDir(context: Context): File? {
        val bundledHtmlBytes = try {
            context.assets.open("ui/index.html").use { it.readBytes() }
        } catch (_: Exception) {
            null
        }
        val apkUpdatedAt = try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        } catch (_: Exception) {
            0L
        }
        val rawFallbackBytes = bundledHtmlBytes ?: RemoteWebServer.DASHBOARD_HTML.toByteArray(Charsets.UTF_8)
        // Node flavor never ships the launcher security / node control sections.
        val fallbackBytes = if (AppRole.isNode) {
            sanitizeUiForNode(String(rawFallbackBytes, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
        } else rawFallbackBytes

        val localUiDir = File(context.filesDir, "ui")
        val localIndex = File(localUiDir, "index.html")
        try {
            if (!localUiDir.exists()) localUiDir.mkdirs()
            if (!localIndex.exists() || localIndex.length() == 0L || (bundledHtmlBytes != null && localIndex.lastModified() < apkUpdatedAt)) {
                localIndex.writeBytes(fallbackBytes)
            }
        } catch (_: Exception) {}

        fun tryWriteHotSwapUi(): Boolean {
            return try {
                if (!HOT_SWAP_UI_DIR.exists()) HOT_SWAP_UI_DIR.mkdirs()
                val probe = File(HOT_SWAP_UI_DIR, ".write_test")
                probe.writeText("ok")
                probe.delete()
                val indexFile = File(HOT_SWAP_UI_DIR, "index.html")
                if (!indexFile.exists() || indexFile.length() == 0L || (bundledHtmlBytes != null && indexFile.lastModified() < apkUpdatedAt)) {
                    indexFile.writeBytes(fallbackBytes)
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        if (tryWriteHotSwapUi()) return HOT_SWAP_UI_DIR

        if (RootBoostController.isRootAvailable()) {
            try {
                val cmd = buildString {
                    append("mkdir -p '${HOT_SWAP_UI_DIR.absolutePath}' && ")
                    append("chmod 777 '${HOT_SWAP_DIR.absolutePath}' '${HOT_SWAP_UI_DIR.absolutePath}' && ")
                    append("if [ -s '${localIndex.absolutePath}' ]; then ")
                    append("cp -f '${localIndex.absolutePath}' '${HOT_SWAP_UI_DIR.absolutePath}/index.html' && ")
                    append("chmod 644 '${HOT_SWAP_UI_DIR.absolutePath}/index.html'; fi")
                }
                Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor()
            } catch (_: Exception) {}
            if (tryWriteHotSwapUi()) return HOT_SWAP_UI_DIR
            if (File(HOT_SWAP_UI_DIR, "index.html").let { it.exists() && it.canRead() }) {
                return HOT_SWAP_UI_DIR
            }
        }

        if (File(HOT_SWAP_UI_DIR, "index.html").let { it.exists() && it.canRead() }) {
            return HOT_SWAP_UI_DIR
        }
        return if (localIndex.exists() && localIndex.canRead()) localUiDir else null
    }

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            false
        }
    }

    fun requestIgnoreBatteryOptimizations(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            appendLog("[Battery] Unable to open battery optimization prompt on this device.")
        }
    }

    fun serverDir(context: Context): File = File(context.filesDir, "pumpkin-server").apply { mkdirs() }

    private fun ensureExecutable(file: File): Boolean {
        try {
            if (!file.canExecute()) file.setExecutable(true, false)
        } catch (_: Exception) {}
        if (!file.canExecute() && RootBoostController.isRootAvailable()) {
            try {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "chmod 755 '${file.absolutePath}'")).waitFor()
            } catch (_: Exception) {}
        }
        return file.canExecute()
    }

    private fun hotSwapBinarySize(): Long {
        if (HOT_SWAP_BIN.exists()) return HOT_SWAP_BIN.length()
        if (!RootBoostController.isRootAvailable()) return 0L
        return try {
            val proc = Runtime.getRuntime()
                .exec(arrayOf("su", "-c", "test -f '${HOT_SWAP_BIN.absolutePath}' && wc -c < '${HOT_SWAP_BIN.absolutePath}'"))
            val text = proc.inputStream.bufferedReader().readText().trim()
            if (proc.waitFor() == 0) text.toLongOrNull() ?: 0L else 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun findPumpkinBinaryWithSource(context: Context): Pair<File?, String> {
        val hotSwapSize = hotSwapBinarySize()
        if (hotSwapSize > 1_000_000L) {
            if (RootBoostController.isRootAvailable()) {
                return HOT_SWAP_BIN to "hot-swap (root)"
            }
            if (ensureExecutable(HOT_SWAP_BIN)) {
                return HOT_SWAP_BIN to "hot-swap"
            }
        }
        val bundled = File(context.applicationInfo.nativeLibraryDir, "libpumpkin.so")
        if (bundled.exists() && bundled.canExecute()) return bundled to "bundled"
        val custom = File(serverDir(context), "pumpkin")
        if (custom.exists() && custom.canExecute()) return custom to "custom"
        return null to "missing"
    }

    private fun findPumpkinBinary(context: Context): File? = findPumpkinBinaryWithSource(context).first

    fun hotReloadExternalBinary(context: Context): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        if (!HOT_SWAP_BIN_NEW.exists()) {
            return false to "Missing ${HOT_SWAP_BIN_NEW.absolutePath}"
        }
        if (HOT_SWAP_BIN_NEW.length() < 1_000_000L) {
            return false to "Staged binary looks truncated (${HOT_SWAP_BIN_NEW.length()} bytes)"
        }
        scope.launch {
            appendLog("[Hot-Swap] Swapping pumpkin-server.new -> pumpkin-server...")
            stopServer()
            repeat(20) { if (serverProcess == null) return@repeat; delay(150) }
            val swapped = try {
                if (HOT_SWAP_BIN.exists()) HOT_SWAP_BIN.delete()
                if (!HOT_SWAP_BIN_NEW.renameTo(HOT_SWAP_BIN)) {
                    HOT_SWAP_BIN_NEW.copyTo(HOT_SWAP_BIN, overwrite = true)
                    HOT_SWAP_BIN_NEW.delete()
                }
                ensureExecutable(HOT_SWAP_BIN)
            } catch (e: Exception) {
                if (RootBoostController.isRootAvailable()) {
                    try {
                        val cmd = "mv -f '${HOT_SWAP_BIN_NEW.absolutePath}' '${HOT_SWAP_BIN.absolutePath}' && chmod 755 '${HOT_SWAP_BIN.absolutePath}'"
                        Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor() == 0
                    } catch (_: Exception) { false }
                } else {
                    appendLog("[Hot-Swap] Swap failed: ${e.message}")
                    false
                }
            }
            if (swapped) {
                appendLog("[Hot-Swap] Swap complete. Restarting in 1s...")
                delay(1000L)
                startServer(appCtx)
            } else {
                appendLog("[Hot-Swap] Failed to replace or chmod pumpkin-server; check ADB permissions.")
            }
        }
        return true to "Atomic swap scheduled (1s restart)"
    }

    fun appendLog(line: String) {
        synchronized(logLock) {
            val seq = ++logSeq
            if (indexedLogs.size >= MAX_LOG_LINES) indexedLogs.removeFirst()
            indexedLogs.addLast(seq to line)
            val snap = indexedLogs.map { it.second }
            _uiState.update { cur ->
                val lower = line.lowercase()
                val promoteRunning = cur.runState == ServerRunState.STARTING && (
                    lower.contains("started server") ||
                        lower.contains("listening on") ||
                        lower.contains("management server is listening") ||
                        lower.contains("done (") ||
                        lower.contains("running pumpkin")
                    )
                if (promoteRunning) ranSinceLastBackup = true
                cur.copy(
                    logs = snap,
                    runState = if (promoteRunning) ServerRunState.RUNNING else cur.runState,
                    statusNote = if (promoteRunning) "Online • Cross-play ready" else cur.statusNote
                )
            }
        }
    }

    private fun currentLogSeq(): Long = synchronized(logLock) { logSeq }

    private fun logsAfterSeq(seq: Long): List<String> = synchronized(logLock) {
        indexedLogs.asSequence().filter { it.first > seq }.map { it.second }.toList()
    }

    private fun scheduleCrashRecovery(appCtx: Context, gen: Int, reason: String) {
        if (!_uiState.value.settings.crashAutoRestart) return
        if (!recoveryScheduledForGen.compareAndSet(-1, gen)) return
        val attempt = crashAttempts.incrementAndGet()
        val waitSec = (attempt * 5).coerceAtMost(60)
        appendLog("[Recovery] $reason. Restarting in ${waitSec}s (attempt $attempt)...")
        scope.launch {
            try {
                delay(waitSec * 1000L)
                if (_uiState.value.runState == ServerRunState.CRASHED && launchGeneration == gen) {
                    startServer(appCtx)
                }
            } finally {
                recoveryScheduledForGen.compareAndSet(gen, -1)
            }
        }
    }

    private fun markServerWanted(context: Context?, wanted: Boolean) {
        val ctx = context ?: appContextRef ?: return
        tunnelPrefs(ctx).edit().putBoolean("server_should_run", wanted).apply()
    }

    fun startServer(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        markServerWanted(appCtx, true)
        autoSleep.stopWakeListener()
        autoSleep.markActive()

        // Atomic claim: double-taps / recovery racing a manual start must not both launch.
        val generation: Int
        synchronized(launchLock) {
            val tracked = serverProcess
            if (tracked != null && tracked.isAliveSafe()) {
                appendLog("[PumpkinPocket] Pumpkin already running — ignoring duplicate start.")
                return
            }
            if (_uiState.value.runState == ServerRunState.RUNNING ||
                _uiState.value.runState == ServerRunState.STARTING
            ) {
                // Stale RUNNING (an adopted server died untracked, so no exit handler
                // cleared the state) must not block relaunch forever.
                val orphanAlive = RootBoostController.isRootAvailable() &&
                    RootBoostController.resolveProcessPid(null, HOT_SWAP_BIN.name) != null
                if (orphanAlive) return
                appendLog("[PumpkinPocket] Panel state was ${_uiState.value.runState} but no server process is running — relaunching.")
            }
            generation = ++launchGeneration
            recoveryScheduledForGen.set(-1)
            _uiState.update { it.copy(runState = ServerRunState.STARTING) }
        }

        val dir = serverDir(appCtx)
        val settings = _uiState.value.settings
        ConfigManager.writeConfig(dir, settings)

        if (settings.playitAutoStart && settings.tunnelProvider == "playit.gg") {
            playit.start(appCtx, settings.javaPort, settings.bedrockPort)
        }

        val (binary, binSource) = findPumpkinBinaryWithSource(appCtx)
        if (binary == null) {
            appendLog("[PumpkinPocket] No executable Pumpkin binary found (checked /data/local/tmp/pumpkin/pumpkin-server and ${appCtx.applicationInfo.nativeLibraryDir}).")
            _uiState.update { it.copy(runState = ServerRunState.STOPPED, engineAvailable = false, binarySource = "missing", statusNote = "Engine binary missing") }
            return
        }

        autoBadSinceMs = 0L
        autoGoodSinceMs = 0L
        autoLastStepMs = 0L
        _uiState.update { it.copy(runState = ServerRunState.STARTING, binarySource = binSource, statusNote = "Starting Pumpkin ($binSource)...") }
        scope.launch {
            try {
                var launchBinary = binary
                var launchSource = binSource
                var useRoot = binSource == "hot-swap (root)"

                if (RootBoostController.isRootAvailable()) {
                    // A previous copy may still be saving/exiting (hot-reload), or be an
                    // orphan whose Process handle was lost when the app restarted.
                    // Wait briefly for it to go away, then refuse a duplicate launch:
                    // the second copy dies on bind and flips the panel to CRASHED.
                    repeat(25) {
                        if (RootBoostController.resolveProcessPid(null, launchBinary.name) == null) return@repeat
                        delay(200)
                    }
                    val existingPid = RootBoostController.resolveProcessPid(null, launchBinary.name)
                    if (existingPid != null) {
                        if (serverProcess?.isAliveSafe() == true) {
                            appendLog("[PumpkinPocket] Pumpkin already running (PID $existingPid) — ignoring duplicate start.")
                        } else {
                            appendLog("[PumpkinPocket] pumpkin-server already running (PID $existingPid) — not launching a duplicate. Press Stop first to restart it cleanly.")
                            if (generation == launchGeneration) {
                                _uiState.update { it.copy(runState = ServerRunState.RUNNING, engineAvailable = true, binarySource = launchSource, statusNote = "Server already running (untracked PID $existingPid)") }
                            }
                        }
                        return@launch
                    }
                }

                val proc = try {
                    if (useRoot) {
                        appendLog("[Hot-Swap] Launching [$launchSource] via su: ${launchBinary.absolutePath}")
                        val cmd = "chmod 755 '${launchBinary.absolutePath}' && cd '${dir.absolutePath}' && exec '${launchBinary.absolutePath}'"
                        ProcessBuilder("su", "-c", cmd)
                            .directory(dir)
                            .redirectErrorStream(true)
                            .start()
                    } else {
                        appendLog("[Hot-Swap] Launching [$launchSource]: ${launchBinary.absolutePath}")
                        ProcessBuilder(launchBinary.absolutePath)
                            .directory(dir)
                            .redirectErrorStream(true)
                            .start()
                    }
                } catch (launchErr: Exception) {
                    val bundled = File(appCtx.applicationInfo.nativeLibraryDir, "libpumpkin.so")
                    if (launchBinary.absolutePath != bundled.absolutePath && bundled.exists() && bundled.canExecute()) {
                        appendLog("[Hot-Swap] Direct/root launch failed (${launchErr.message}); falling back to bundled libpumpkin.so")
                        launchBinary = bundled
                        launchSource = "bundled"
                        useRoot = false
                        _uiState.update { it.copy(binarySource = launchSource) }
                        ProcessBuilder(bundled.absolutePath)
                            .directory(dir)
                            .redirectErrorStream(true)
                            .start()
                    } else {
                        throw launchErr
                    }
                }
                activeBinaryViaRoot = useRoot
                serverProcess = proc
                processWriter = BufferedWriter(OutputStreamWriter(proc.outputStream))

                var boostApplied = false
                if (_uiState.value.settings.rootBoostEnabled && _uiState.value.isRooted) {
                    val pid = RootBoostController.resolveProcessPid(if (useRoot) null else proc, launchBinary.name)
                    val boosts = RootBoostController.applyBoost(
                        pid = pid,
                        packageName = appCtx.packageName,
                        pinPerformanceCores = _uiState.value.settings.rootPinPerformanceCores
                    )
                    boostApplied = boosts.isNotEmpty()
                    boosts.forEach { appendLog("[RootBoost] $it") }
                }

                serverStartedAtMs = System.currentTimeMillis()
                ranSinceLastBackup = true
                _uiState.update {
                    it.copy(
                        runState = ServerRunState.RUNNING,
                        engineAvailable = true,
                        binarySource = launchSource,
                        rootBoostActive = boostApplied,
                        effectiveViewDistance = settings.viewDistance,
                        effectiveSimulationDistance = settings.simulationDistance,
                        effectiveMobCap = settings.mobCapPerPlayer,
                        statusNote = "Online • Cross-play ready"
                    )
                }
                appendLog("[PumpkinPocket] Pumpkin v0.3.4 started [$launchSource] (Java :${settings.javaPort}, Bedrock :${settings.bedrockPort}, MultiVer=${settings.multiversionEnabled}, Events=${if (settings.eventsEnabled) "ON" else "OFF"}, Mode=${settings.perfMode}).")

                proc.inputStream.bufferedReader().useLines { lines -> lines.forEach { appendLog(it) } }
                val code = proc.waitFor()
                if (generation != launchGeneration || serverProcess !== proc) {
                    // A newer launch owns the panel state now; this exit is stale and
                    // must not mark the panel CRASHED or trigger recovery restarts.
                    appendLog("[PumpkinPocket] Superseded Pumpkin process exited (code=$code) — ignoring.")
                    return@launch
                }
                val uptimeSecs = (System.currentTimeMillis() - serverStartedAtMs) / 1000L
                val cur = _uiState.value.runState
                val wasIntentional = cur == ServerRunState.STOPPING || cur == ServerRunState.SLEEPING
                if (uptimeSecs >= 60L) crashAttempts.set(0)
                appendLog("[PumpkinPocket] Pumpkin process exited (code=$code, uptime=${uptimeSecs}s, state=${cur.name}).")
                _uiState.update {
                    it.copy(
                        runState = when {
                            cur == ServerRunState.SLEEPING -> ServerRunState.SLEEPING
                            wasIntentional -> ServerRunState.STOPPED
                            else -> ServerRunState.CRASHED
                        },
                        msmpConnected = false,
                        rootBoostActive = false,
                        statusNote = when {
                            cur == ServerRunState.SLEEPING -> "Sleeping (WakeLock released)"
                            wasIntentional -> "Stopped cleanly"
                            else -> "Exited unexpectedly (code $code)"
                        }
                    )
                }

                if (!wasIntentional) {
                    scheduleCrashRecovery(appCtx, generation, "Unexpected exit ($code)")
                }
            } catch (e: Exception) {
                if (generation == launchGeneration) {
                    appendLog("[PumpkinPocket] Launch failed: ${e.message}")
                    _uiState.update { it.copy(runState = ServerRunState.CRASHED, msmpConnected = false, statusNote = "Error: ${e.message}") }
                }
            } finally {
                if (generation == launchGeneration) {
                    processWriter = null
                    serverProcess = null
                    activeBinaryViaRoot = false
                }
            }
        }
    }

    private fun Process.isAliveSafe(): Boolean = try {
        exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    } catch (_: Exception) {
        false
    }

    private fun killPidBySu(pid: Long, force: Boolean) {
        val sig = if (force) "-KILL" else "-TERM"
        try {
            Runtime.getRuntime()
                .exec(arrayOf("su", "-c", "kill $sig $pid"))
                .waitFor()
        } catch (_: Exception) {}
    }

    private fun killRootHotSwapProcess(force: Boolean) {
        if (!RootBoostController.isRootAvailable()) return
        val sig = if (force) "-KILL" else "-TERM"
        try {
            Runtime.getRuntime()
                .exec(arrayOf("su", "-c", "pkill $sig -f '${HOT_SWAP_BIN.absolutePath}' || true"))
                .waitFor()
        } catch (_: Exception) {}
    }

    fun stopServer() {
        markServerWanted(null, false)
        autoSleep.stopWakeListener()
        val proc = serverProcess
        if (proc == null || !proc.isAliveSafe()) {
            // No tracked process: an orphaned root server may still hold the ports
            // (e.g. after the app restarted). Stop it by PID so Start can relaunch.
            _uiState.update { it.copy(runState = ServerRunState.STOPPING, msmpConnected = false, statusNote = "Stopping untracked server...") }
            scope.launch {
                if (RootBoostController.isRootAvailable()) {
                    var orphanPid = RootBoostController.resolveProcessPid(null, HOT_SWAP_BIN.name)
                    if (orphanPid != null) {
                        appendLog("[PumpkinPocket] Stopping untracked pumpkin-server (PID $orphanPid).")
                        killPidBySu(orphanPid, force = false)
                        delay(3000)
                        orphanPid = RootBoostController.resolveProcessPid(null, HOT_SWAP_BIN.name)
                        if (orphanPid != null) killPidBySu(orphanPid, force = true)
                    }
                }
                _uiState.update { it.copy(runState = ServerRunState.STOPPED, msmpConnected = false, statusNote = "Stopped") }
            }
            return
        }
        val wasRoot = activeBinaryViaRoot
        _uiState.update { it.copy(runState = ServerRunState.STOPPING, statusNote = "Saving world & stopping...") }
        val s = _uiState.value.settings
        scope.launch {
            val saved = MsmpClient.saveWorld(s.managementPort, s.managementSecret, flush = true)
            if (saved) MsmpClient.stopServer(s.managementPort, s.managementSecret)
            else {
                sendCommand("save-all")
                sendCommand("stop")
            }
            try {
                if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    if (wasRoot) killRootHotSwapProcess(force = false)
                    proc.destroy()
                    if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                        if (wasRoot) killRootHotSwapProcess(force = true)
                        proc.destroyForcibly()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    fun enterAutoSleep(reason: String = "Idle with 0 players") {
        val s = _uiState.value.settings
        val proc = serverProcess ?: return
        if (_uiState.value.runState != ServerRunState.RUNNING) return
        val wasRoot = activeBinaryViaRoot
        _uiState.update {
            it.copy(
                runState = ServerRunState.SLEEPING,
                msmpConnected = false,
                statusNote = "Sleeping ($reason) — WakeLock released"
            )
        }
        appendLog("[Auto-Sleep] $reason — saving world, stopping Pumpkin, releasing WakeLock.")
        scope.launch {
            val saved = MsmpClient.saveWorld(s.managementPort, s.managementSecret, flush = true)
            if (saved) MsmpClient.stopServer(s.managementPort, s.managementSecret)
            else {
                sendCommand("save-all")
                sendCommand("stop")
            }
            try {
                if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    if (wasRoot) killRootHotSwapProcess(force = false)
                    proc.destroy()
                    if (!proc.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) {
                        if (wasRoot) killRootHotSwapProcess(force = true)
                        proc.destroyForcibly()
                        proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }
            } catch (_: Exception) {}
            if (_uiState.value.runState == ServerRunState.SLEEPING) {
                autoSleep.startWakeListener(s.javaPort)
            }
        }
    }

    // --- Shop SELL verified item-take (mutex-serialized, zero free-coin exploit) ---
    // Coins in the relay are credited ONLY after Pumpkin's console confirms the
    // exact removals below. Step A dry-runs `clear ... 0` (counts without removing,
    // per clear.rs MAX_NO_CLEAR_BUT_SIMULATE) and Step B removes exactly `qty`.
    private val shopTakeLock = Any()
    private val shopFoundRegex = Regex("""Found (\d+) matching item""")
    private val shopRemovedRegex = Regex("""Removed (\d+) item""")
    private val shopGaveRegex = Regex("""Gave\s+(\d+)\s+""", RegexOption.IGNORE_CASE)

    /** Matches a console line only when it names the exact player (no substring collisions). */
    private fun lineMentionsPlayer(line: String, player: String): Boolean {
        if (player.isBlank()) return false
        return Regex("(?i)(^|[^A-Za-z0-9_.])" + Regex.escape(player) + "([^A-Za-z0-9_.]|$)")
            .containsMatchIn(line)
    }

    fun shopTakeItems(player: String, itemKey: String, qty: Int): JSONObject {
        synchronized(shopTakeLock) {
            fun awaitCount(afterSeq: Long, timeoutMs: Long): Pair<Int, Boolean> {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    for (line in logsAfterSeq(afterSeq)) {
                        if (!lineMentionsPlayer(line, player)) continue
                        if (line.contains("No items were found", ignoreCase = true)) return 0 to true
                        val m = shopFoundRegex.find(line)
                        if (m != null) return (m.groupValues[1].toIntOrNull() ?: 0) to true
                    }
                    Thread.sleep(25)
                }
                return -1 to false
            }
            fun awaitRemoved(afterSeq: Long, timeoutMs: Long): Pair<Int, Boolean> {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    for (line in logsAfterSeq(afterSeq)) {
                        if (!lineMentionsPlayer(line, player)) continue
                        val m = shopRemovedRegex.find(line)
                        if (m != null) return (m.groupValues[1].toIntOrNull() ?: 0) to true
                        if (line.contains("No items were found", ignoreCase = true)) return 0 to true
                    }
                    Thread.sleep(25)
                }
                return -1 to false
            }
            fun dryRunCount(): Pair<Int, Boolean> {
                val seq = currentLogSeq()
                sendCommand("clear $player minecraft:$itemKey 0")
                return awaitCount(seq, 1500)
            }

            // Step A: dry-run count only — nothing is removed yet.
            val (have, seenA) = dryRunCount()
            if (!seenA || have < qty) {
                val haveSafe = if (seenA) have else 0
                return JSONObject()
                    .put("ok", false)
                    .put("removed", 0)
                    .put("have", haveSafe)
                    .put("error", "Not enough items in inventory (have $haveSafe, need $qty)")
            }

            // Step B: atomic take of exactly `qty`, verified from console output.
            val seqB = currentLogSeq()
            sendCommand("clear $player minecraft:$itemKey $qty")
            val (removed, seenB) = awaitRemoved(seqB, 1500)
            if (seenB && removed > 0) {
                return JSONObject().put("ok", true).put("removed", minOf(removed, qty))
            }
            if (seenB) {
                return JSONObject()
                    .put("ok", false)
                    .put("removed", 0)
                    .put("have", have)
                    .put("error", "Could not confirm item removal")
            }

            // Step B timed out. Re-run the dry-run count: credit only if inventory actually dropped,
            // otherwise return a safe error without crediting any coins.
            val (haveAfter, seenC) = dryRunCount()
            if (seenC) {
                val dropped = have - haveAfter
                if (dropped > 0) {
                    val verified = minOf(qty, dropped)
                    return JSONObject().put("ok", true).put("removed", verified).put("have", haveAfter)
                }
                return JSONObject()
                    .put("ok", false)
                    .put("removed", 0)
                    .put("have", haveAfter)
                    .put("error", "Item removal timed out and inventory is unchanged")
            }
            return JSONObject()
                .put("ok", false)
                .put("removed", 0)
                .put("have", 0)
                .put("error", "Could not confirm item removal")
        }
    }

    // --- Shop GIFT: give a catalog item to an online player, verified via MSMP ---
    internal fun isPocketCommandSuccess(result: String?): Boolean = isPocketCommandResultOk(result)

    private fun verifyGaveInLogs(afterSeq: Long, player: String, itemKey: String, qty: Int, timeoutMs: Long): Boolean {
        val needle = itemKey.replace('_', ' ').lowercase()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            for (line in logsAfterSeq(afterSeq)) {
                if (!line.contains("Gave", ignoreCase = true)) continue
                if (!lineMentionsPlayer(line, player)) continue
                val m = shopGaveRegex.find(line) ?: continue
                val count = m.groupValues[1].toIntOrNull() ?: continue
                if (count < qty) continue
                val lower = line.lowercase()
                if (!lower.contains(itemKey.lowercase()) && !lower.contains(needle)) continue
                return true
            }
            Thread.sleep(25)
        }
        return false
    }

    fun shopGiftItems(player: String, itemKey: String, qty: Int): JSONObject {
        val s = _uiState.value.settings
        val detail = MsmpClient.fetchPlayersDetail(s.managementPort, s.managementSecret)
            ?: return JSONObject().put("ok", false).put("pending", false)
                .put("error", "Server management unavailable (is the server running?)")
        val target = detail.firstOrNull { it.name.equals(player, ignoreCase = true) }
            ?: return JSONObject().put("ok", false).put("pending", false)
                .put("error", "Player not online: $player")
        val seqBefore = currentLogSeq()
        val outcome = MsmpClient.runPocketCommandOutcome(
            s.managementPort,
            s.managementSecret,
            "give ${target.name} minecraft:$itemKey $qty"
        )
        if (outcome.transportOk) {
            return if (outcome.success) {
                JSONObject().put("ok", true).put("pending", false)
                    .put("player", target.name).put("item_key", itemKey).put("qty", qty)
                    .put("message", "Gifted ${qty}x $itemKey to ${target.name}")
            } else {
                val detailMsg = outcome.result?.take(200) ?: "rejected by server"
                JSONObject().put("ok", false).put("pending", false)
                    .put("error", "Give failed: $detailMsg")
            }
        }
        if (outcome.ambiguous) {
            // Timeout / unknown outcome: check console "Gave ..." before reporting failure.
            if (verifyGaveInLogs(seqBefore, target.name, itemKey, qty, 1500L)) {
                appendLog("[Shop] Give for ${target.name} confirmed from console log after RPC timeout")
                return JSONObject().put("ok", true).put("pending", false)
                    .put("player", target.name).put("item_key", itemKey).put("qty", qty)
                    .put("message", "Gifted ${qty}x $itemKey to ${target.name} (confirmed by server log)")
            }
            // Unverifiable: quarantine as pending instead of refunding.
            return JSONObject()
                .put("ok", false)
                .put("pending", true)
                .put("player", target.name)
                .put("item_key", itemKey)
                .put("qty", qty)
                .put("error", "Delivery unconfirmed after timeout; purchase marked pending for review")
        }
        return JSONObject().put("ok", false).put("pending", false)
            .put("error", "Give command failed (server management unreachable)")
    }

    fun sendCommand(raw: String): Boolean {
        val cmd = raw.trim()
        if (cmd.isEmpty()) return false
        appendLog("> $cmd")
        val writer = processWriter
        if (writer != null) {
            return try {
                writer.write(cmd)
                writer.newLine()
                writer.flush()
                true
            } catch (e: Exception) {
                appendLog("[Pocket] Command failed: ${e.message}")
                false
            }
        }
        // No stdin handle (orphan/adopted server): run via management RPC instead.
        // Honest result: callers (shop relay) must never see success for a dropped command.
        val s = _uiState.value.settings
        val outcome = MsmpClient.runPocketCommandOutcome(s.managementPort, s.managementSecret, cmd)
        val ok = outcome.success
        val shown = outcome.result
            ?: if (outcome.ambiguous) "management RPC timeout" else "management RPC unavailable"
        appendLog(if (ok) "[Pocket] $shown" else "[Pocket] Command failed: $shown")
        return ok
    }

    private val modTargetRegex = Regex("^[A-Za-z0-9_.:-]{1,64}$")
    private val validGamemodes = setOf("survival", "creative", "adventure", "spectator")

    fun moderatePlayer(action: String, username: String, reason: String = "") {
        val name = username.trim()
        if (name.isEmpty()) return
        val isIpAction = action == "ban_ip" || action == "unban_ip"
        val validTarget = if (isIpAction) modTargetRegex.matches(name) else FreedomEconomyHub.PLAYER_REGEX.matches(name)
        if (!validTarget) {
            appendLog("[Agent] Rejected $action for invalid target")
            return
        }
        val cleanReason = reason.replace("\r", " ").replace("\n", " ").trim().take(160)
        val s = _uiState.value.settings
        scope.launch {
            val ok = when (action) {
                "kick" -> MsmpClient.kickPlayer(s.managementPort, s.managementSecret, name, cleanReason.ifBlank { "Kicked by host" })
                "ban" -> MsmpClient.banPlayer(s.managementPort, s.managementSecret, name, cleanReason.ifBlank { "Banned by host" })
                "ban_ip" -> MsmpClient.banIp(s.managementPort, s.managementSecret, name, cleanReason.ifBlank { "IP banned by host" })
                "unban" -> MsmpClient.unbanPlayer(s.managementPort, s.managementSecret, name)
                "unban_ip" -> MsmpClient.unbanIp(s.managementPort, s.managementSecret, name)
                "op" -> MsmpClient.opPlayer(s.managementPort, s.managementSecret, name)
                "deop" -> MsmpClient.deopPlayer(s.managementPort, s.managementSecret, name)
                "whitelist_add" -> MsmpClient.whitelistAdd(s.managementPort, s.managementSecret, name)
                "whitelist_remove" -> MsmpClient.whitelistRemove(s.managementPort, s.managementSecret, name)
                "pin_reset" -> MsmpClient.resetPin(s.managementPort, s.managementSecret, name)
                "mute" -> MsmpClient.setMuted(s.managementPort, s.managementSecret, name, true)
                "unmute" -> MsmpClient.setMuted(s.managementPort, s.managementSecret, name, false)
                "heal" -> {
                    sendCommand("effect give $name instant_health 1 10")
                    true
                }
                "feed" -> {
                    sendCommand("effect give $name saturation 1 20")
                    true
                }
                "gamemode" -> {
                    val gm = cleanReason.lowercase().ifBlank { "survival" }
                    if (gm !in validGamemodes) {
                        appendLog("[Agent] Rejected invalid gamemode '$gm' for $name")
                        false
                    } else {
                        sendCommand("gamemode $gm $name")
                        true
                    }
                }
                else -> false
            }
            if (ok) {
                appendLog("[Agent] $action -> $name (OK)")
            } else {
                val fallback = when (action) {
                    "kick" -> "kick $name"
                    "ban" -> "ban $name"
                    "ban_ip" -> if (name != "127.0.0.1" && name != "::1") "ban-ip $name" else ""
                    "unban" -> "pardon $name"
                    "op" -> "op $name"
                    "deop" -> "deop $name"
                    "whitelist_add" -> "whitelist add $name"
                    "whitelist_remove" -> "whitelist remove $name"
                    else -> ""
                }
                if (fallback.isNotEmpty()) sendCommand(fallback)
                else appendLog("[Agent] $action blocked or unavailable for $name")
            }
        }
    }

    fun handleOwnerAction(name: String, approve: Boolean, banIp: Boolean) {
        val s = _uiState.value.settings
        scope.launch {
            if (approve) {
                MsmpClient.approveOwner(s.managementPort, s.managementSecret, name)
                appendLog("[OwnerGuard] Approved $name — ask them to rejoin.")
            } else {
                MsmpClient.denyOwner(s.managementPort, s.managementSecret, name, banIp)
                appendLog("[OwnerGuard] Denied $name (ban_ip=$banIp).")
            }
        }
    }

    fun handleEventAction(action: String, id: String, payloadJson: String = "") {
        val ctx = appContextRef
        val s = _uiState.value.settings
        scope.launch {
            var nextSettings = s
            val ok = when (action) {
                "enable" -> {
                    nextSettings = s.copy(eventsEnabled = true)
                    if (ctx != null) SettingsStore.save(ctx, nextSettings)
                    _uiState.update { it.copy(settings = nextSettings) }
                    MsmpClient.setEventsEnabled(s.managementPort, s.managementSecret, true) ||
                        (ctx != null && run { ConfigManager.writeConfig(serverDir(ctx), nextSettings); true })
                }
                "disable" -> {
                    nextSettings = s.copy(eventsEnabled = false)
                    if (ctx != null) SettingsStore.save(ctx, nextSettings)
                    _uiState.update { it.copy(settings = nextSettings) }
                    MsmpClient.setEventsEnabled(s.managementPort, s.managementSecret, false) ||
                        (ctx != null && run { ConfigManager.writeConfig(serverDir(ctx), nextSettings); true })
                }
                "auto_trigger" -> {
                    val en = payloadJson.equals("true", ignoreCase = true) || payloadJson == "1"
                    nextSettings = s.copy(eventsAutoTrigger = en)
                    if (ctx != null) SettingsStore.save(ctx, nextSettings)
                    _uiState.update { it.copy(settings = nextSettings) }
                    MsmpClient.setEventsAutoTrigger(s.managementPort, s.managementSecret, en) ||
                        (ctx != null && run { ConfigManager.writeConfig(serverDir(ctx), nextSettings); true })
                }
                "auto_start" -> {
                    val en = payloadJson.equals("true", ignoreCase = true) || payloadJson == "1"
                    MsmpClient.setEventAutoStart(s.managementPort, s.managementSecret, id, en)
                }
                "push" -> {
                    val startNow = payloadJson.contains("\"start\":true") && s.eventsEnabled
                    MsmpClient.pushEventJson(s.managementPort, s.managementSecret, payloadJson, startNow)
                }
                "start" -> {
                    if (!s.eventsEnabled) {
                        appendLog("[Events] Blocked start for $id: Master Custom Events switch is OFF.")
                        false
                    } else MsmpClient.startEvent(s.managementPort, s.managementSecret, id)
                }
                "stop" -> MsmpClient.stopEvent(s.managementPort, s.managementSecret, id)
                "pause" -> MsmpClient.pauseEvent(s.managementPort, s.managementSecret, id, true)
                "resume" -> MsmpClient.pauseEvent(s.managementPort, s.managementSecret, id, false)
                else -> false
            }
            appendLog("[Events] $action ${id.ifBlank { "global" }} -> ${if (ok) "OK" else "failed"}")
            MsmpClient.fetchEvents(s.managementPort, s.managementSecret)?.let { res ->
                _uiState.update { it.copy(events = res.events) }
            }
        }
    }

    fun handleFeatureAction(action: String, id: String, payloadJson: String = "") {
        val s = _uiState.value.settings
        scope.launch {
            val ok = when (action) {
                "push" -> MsmpClient.pushFeatureJson(s.managementPort, s.managementSecret, payloadJson)
                "enable" -> MsmpClient.setFeatureEnabled(s.managementPort, s.managementSecret, id, true)
                "disable" -> MsmpClient.setFeatureEnabled(s.managementPort, s.managementSecret, id, false)
                "reload" -> MsmpClient.reloadFeature(s.managementPort, s.managementSecret, id)
                "delete" -> MsmpClient.deleteFeature(s.managementPort, s.managementSecret, id)
                "refresh" -> true
                else -> false
            }
            appendLog("[AgentStudio] $action ${id.ifBlank { "all" }} -> ${if (ok) "OK" else "failed"}")
            MsmpClient.fetchFeatures(s.managementPort, s.managementSecret)?.let { res ->
                _uiState.update { it.copy(features = res.features, featureLogs = res.logs) }
            }
        }
    }

    /** Calls the configured OpenAI-compatible, Gemini, or LAN Agent HTTP endpoint to draft a sandboxed Rhai FeatureManifest JSON. */
    suspend fun generateFeatureWithAi(prompt: String): Result<String> = withContext(Dispatchers.IO) {
        val s = _uiState.value.settings
        val endpoint = s.aiEndpointUrl.trim()
        if (endpoint.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Configure AI Endpoint URL in Config tab first (or push via ADB CLI)."))
        }
        val sysPrompt = """
You are generating a PumpkinPocket v0.3.4 sandboxed Rhai custom feature JSON manifest.
Output ONLY a valid JSON object (no markdown fences) matching:
{
  "id": "snake_case_id",
  "name": "Display Name",
  "description": "Short summary",
  "enabled": false,
  "commands": ["kit"],
  "hooks": ["on_command"],
  "script": "fn on_command(player, cmd, args) { send_chat(player, \"Hello!\"); true }"
}
Available hooks: on_command(ctx), on_join(ctx) / on_player_join(ctx), on_player_death(ctx), on_damage(ctx), on_mob_kill(ctx), on_block_break(ctx), on_block_place(ctx), on_chat(ctx), on_tick(ctx) / on_timer(ctx).
Available helper functions: send_chat(msg), send_chat_to(player, msg), broadcast(msg), send_title(title, subtitle), send_actionbar(msg), run_cmd(cmd), spawn_mob(entity, x, y, z, name, hp), give_item(player, item, count), clear_item(player, item, count), give_xp(player, amount), give_effect(player, effect, secs, amp), clear_effect(player, effect), set_bossbar(id, title, value, max, color), remove_bossbar(id), teleport(player, x, y, z), set_gamerule(rule, value), kv_get(key), kv_set(key, value), player_kv_get(player, key), player_kv_set(player, key, value), now_secs(), rand_int(min, max).
Keep scripts small and safe.
""".trimIndent()

        var conn: HttpURLConnection? = null
        try {
            val isGemini = endpoint.contains("generativelanguage.googleapis.com")
            val targetUrl = if (isGemini && s.aiApiKey.isNotBlank() && !endpoint.contains("key=")) {
                if (endpoint.contains('?')) "$endpoint&key=${s.aiApiKey}" else "$endpoint?key=${s.aiApiKey}"
            } else endpoint

            conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 35_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (!isGemini && s.aiApiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${s.aiApiKey.trim()}")
                }
            }
            val body = if (isGemini) {
                JSONObject()
                    .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
                    .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                    .toString()
            } else {
                JSONObject()
                    .put("model", s.aiModel.ifBlank { "gpt-4o-mini" })
                    .put("temperature", 0.2)
                    .put(
                        "messages",
                        JSONArray()
                            .put(JSONObject().put("role", "system").put("content", sysPrompt))
                            .put(JSONObject().put("role", "user").put("content", prompt))
                    )
                    .toString()
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException("AI HTTP $code: ${text.take(240)}"))
            }
            val rawObj = JSONObject(text)
            val content = when {
                rawObj.has("choices") -> rawObj.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
                rawObj.has("candidates") -> rawObj.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
                rawObj.has("script") && rawObj.has("id") -> text
                else -> text
            }
            val cleaned = content
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val validated = JSONObject(cleaned)
            if (!validated.has("id") || !validated.has("script")) {
                return@withContext Result.failure(IllegalStateException("Response missing required `id` or `script` fields."))
            }
            Result.success(validated.toString(2))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    fun handlePregenAction(
        action: String,
        dimension: String = _uiState.value.settings.pregenDimension,
        centerX: Int = _uiState.value.settings.pregenCenterX,
        centerZ: Int = _uiState.value.settings.pregenCenterZ,
        radius: Int = _uiState.value.settings.pregenRadius,
        rate: Int = _uiState.value.settings.pregenRateChunksPerSec,
        autoPauseTempEnabled: Boolean = _uiState.value.settings.pregenAutoPauseTempEnabled,
        autoPauseTempC: Float = _uiState.value.settings.pregenAutoPauseTempC,
        autoPausePlayers: Boolean = _uiState.value.settings.pregenAutoPausePlayers
    ) {
        val s = _uiState.value.settings
        val maxRadius = s.worldBorderRadius
        val safeRadius = if (maxRadius > 0) radius.coerceIn(0, maxRadius) else radius.coerceAtLeast(0)
        val safeRate = rate.coerceIn(2, 60)
        scope.launch {
            val next = when (action) {
                "start" -> MsmpClient.startPregen(
                    s.managementPort,
                    s.managementSecret,
                    dimension,
                    centerX,
                    centerZ,
                    safeRadius,
                    safeRate,
                    autoPauseTempEnabled,
                    autoPauseTempC,
                    autoPausePlayers,
                    resume = false
                )
                "pause" -> MsmpClient.pausePregen(s.managementPort, s.managementSecret, true)
                "resume" -> {
                    val cur = _uiState.value.pregen
                    if (cur.running && cur.paused) MsmpClient.pausePregen(s.managementPort, s.managementSecret, false)
                    else MsmpClient.resumePregen(s.managementPort, s.managementSecret)
                }
                "rate" -> {
                    MsmpClient.updatePregenRate(s.managementPort, s.managementSecret, safeRate)
                    null
                }
                "stop" -> {
                    MsmpClient.stopPregen(s.managementPort, s.managementSecret)
                    null
                }
                else -> null
            }
            if (next != null) _uiState.update { it.copy(pregen = next) }
            appendLog("[Pre-gen] $action ($dimension center=$centerX,$centerZ ±$safeRadius @ $safeRate ch/s)")
        }
    }

    fun handleBackupAction(context: Context, action: String, fileName: String = "") {
        val appCtx = context.applicationContext
        scope.launch {
            when (action) {
                "create" -> {
                    val st = _uiState.value.settings
                    val flushed = if (_uiState.value.runState == ServerRunState.RUNNING) {
                        val ok = BackupManager.flushBeforeBackup(st.managementPort, st.managementSecret, true)
                        if (ok) { try { Thread.sleep(250) } catch (_: InterruptedException) {} }
                        ok
                    } else false
                    val rec = BackupManager.createBackup(appCtx, serverDir(appCtx))
                    appendLog("[Backup] Created ${rec.fileName} (${rec.sizeBytes / 1024} KB, save flush=${if (flushed) "ok" else "n/a"}) ${BackupStats.lastSummary}")
                }
                "restore" -> {
                    stopServer()
                    var procExited = false
                    repeat(60) {
                        if (serverProcess?.isAliveSafe() != true) {
                            procExited = true
                            return@repeat
                        }
                        delay(250)
                    }
                    if (!procExited) {
                        appendLog("[Backup] Restore aborted: server process did not exit within 15s.")
                        return@launch
                    }
                    if (RootBoostController.isRootAvailable()) {
                        var pidGone = false
                        repeat(60) {
                            if (RootBoostController.resolveProcessPid(null, HOT_SWAP_BIN.name) == null) {
                                pidGone = true
                                return@repeat
                            }
                            delay(250)
                        }
                        if (!pidGone) {
                            appendLog("[Backup] Restore aborted: pumpkin-server PID still running after 15s.")
                            return@launch
                        }
                    }
                    val ok = try {
                        BackupManager.restoreBackup(appCtx, serverDir(appCtx), fileName)
                    } catch (e: Exception) {
                        appendLog("[Backup] Restore error: ${e.message}")
                        false
                    }
                    appendLog("[Backup] Restore $fileName -> ${if (ok) "OK" else "failed"}")
                }
                "delete" -> {
                    BackupManager.deleteBackup(appCtx, fileName)
                    appendLog("[Backup] Deleted $fileName")
                }
            }
            _uiState.update { it.copy(backups = BackupManager.listBackups(appCtx)) }
        }
    }

    fun handlePlayitAction(context: Context, action: String) {
        val appCtx = context.applicationContext
        val s = _uiState.value.settings
        when (action) {
            "start" -> playit.start(appCtx, s.javaPort, s.bedrockPort)
            "stop" -> playit.stop()
            "reset" -> playit.resetClaim(appCtx, s.javaPort, s.bedrockPort)
            "refresh" -> playit.refreshClaimUrl()
        }
    }

    fun updateSettings(context: Context, updated: PumpkinSettings) {
        val appCtx = context.applicationContext
        val normalized = if (updated.randomSpawnEnabled) updated.copy(spawnProtection = 0) else updated
        SettingsStore.save(appCtx, normalized)
        ConfigManager.writeConfig(serverDir(appCtx), normalized)

        if (normalized.remoteWebEnabled) remoteWeb.start() else remoteWeb.stop()
        if (normalized.playitAutoStart && normalized.tunnelProvider == "playit.gg") {
            playit.start(appCtx, normalized.javaPort, normalized.bedrockPort)
        } else if (normalized.tunnelProvider != "playit.gg") {
            playit.stop()
        }

        if (normalized.perfMode == "fixed") {
            autoBadSinceMs = 0L
            autoGoodSinceMs = 0L
        }

        _uiState.update {
            it.copy(
                settings = normalized,
                effectiveViewDistance = if (normalized.perfMode == "fixed") normalized.viewDistance else it.effectiveViewDistance,
                effectiveSimulationDistance = if (normalized.perfMode == "fixed") normalized.simulationDistance else it.effectiveSimulationDistance,
                effectiveMobCap = if (normalized.perfMode == "fixed") normalized.mobCapPerPlayer else it.effectiveMobCap,
                webDashboardRunning = remoteWeb.isRunning()
            )
        }

        if (_uiState.value.runState == ServerRunState.RUNNING) {
            scope.launch {
                MsmpClient.setViewDistance(normalized.managementPort, normalized.managementSecret, normalized.viewDistance)
                MsmpClient.setSimulationDistance(normalized.managementPort, normalized.managementSecret, normalized.simulationDistance)
                MsmpClient.pushPocketConfig(normalized.managementPort, normalized.managementSecret, ConfigManager.renderPocketJson(normalized))
                if (!normalized.eventsEnabled) {
                    MsmpClient.setEventsEnabled(normalized.managementPort, normalized.managementSecret, false)
                }
            }
        }
        appendLog("[PumpkinPocket] Saved config (mode=${normalized.perfMode}, view=${normalized.viewDistance}, sim=${normalized.simulationDistance}, events=${normalized.eventsEnabled}).")
    }

    fun updateWebPin(context: Context, newPin: String): String {
        val clean = newPin.trim().ifBlank { ConfigManager.generatePin4() }
        val hashed = PasswordHasher.hash(clean)
        val next = _uiState.value.settings.copy(
            webPinSaltHex = hashed.saltHex,
            webPinHashHex = hashed.hashHex,
            sessionWebPinDisplay = clean
        )
        updateSettings(context, next)
        tunnelPrefs(context.applicationContext).edit()
            .putLong("web_pin_updated_ms", System.currentTimeMillis())
            .putString("web_pin_source", "local")
            .apply()
        return clean
    }

    fun regenerateWebPin(context: Context): String = updateWebPin(context, ConfigManager.generatePin4())

    fun applyRecommendedManualPreset(context: Context) {
        val s = _uiState.value.settings.copy(
            perfMode = "auto",
            maxPlayers = 50,
            viewDistance = 6,
            simulationDistance = 4,
            autoMinViewDistance = 4,
            autoMaxViewDistance = 6,
            autoMinSimulationDistance = 2,
            autoMaxSimulationDistance = 4,
            autoMinMobCap = 6,
            autoMaxMobCap = 12,
            compressionLevel = 1,
            chunkFormat = "pump",
            earEnabled = true,
            earActivationRange = 32,
            mobCapPerPlayer = 12,
            globalEntityCap = 200,
            antiXrayEnabled = true
        )
        updateSettings(context, s)
        appendLog("[Preset] Applied SDM450 50-player preset (Auto, view=6, sim=4, max=50, EAR=32, Anti-Xray ON).")
    }

    private fun evaluateAutoScale(s: PumpkinSettings, tps: Float, mspt: Float, tempC: Float, availMb: Long) {
        if (s.perfMode != "auto") {
            autoBadSinceMs = 0L
            autoGoodSinceMs = 0L
            return
        }
        val now = System.currentTimeMillis()
        val cur = _uiState.value
        val ev = cur.effectiveViewDistance.coerceIn(s.autoMinViewDistance, s.autoMaxViewDistance)
        val es = cur.effectiveSimulationDistance.coerceIn(s.autoMinSimulationDistance, s.autoMaxSimulationDistance)
        val em = cur.effectiveMobCap.coerceIn(s.autoMinMobCap, s.autoMaxMobCap)

        // Phase 4: 30-40 player windows react earlier (mspt > 34, tps < 19.0).
        val manyPlayers = cur.players.size >= 30
        val stressMspt = if (manyPlayers) 34f else 42f
        val stressTps = if (manyPlayers) 19.0f else 18.5f
        val stressed = mspt > stressMspt || tps < stressTps || tempC > 42f || availMb < 400L
        val healthy = mspt < 28f && tempC < 38f && availMb >= 500L

        if (stressed) {
            if (autoBadSinceMs == 0L) autoBadSinceMs = now
            autoGoodSinceMs = 0L
            val urgent = tempC > 42f || availMb < 400L
            if ((urgent || now - autoBadSinceMs >= 15_000L) && now - autoLastStepMs >= 30_000L) {
                var nv = ev; var ns = es; var nm = em
                when {
                    ev > s.autoMinViewDistance -> nv = ev - 1
                    es > s.autoMinSimulationDistance -> ns = es - 1
                    em > s.autoMinMobCap -> nm = (em - 1).coerceAtLeast(s.autoMinMobCap)
                }
                if (nv != ev || ns != es || nm != em) {
                    autoLastStepMs = now
                    autoBadSinceMs = 0L
                    applyLiveTuning(s, nv, ns, nm, "step-down")
                }
            }
        } else if (healthy) {
            if (autoGoodSinceMs == 0L) autoGoodSinceMs = now
            autoBadSinceMs = 0L
            if (now - autoGoodSinceMs >= 75_000L && now - autoLastStepMs >= 30_000L) {
                var nv = ev; var ns = es; var nm = em
                when {
                    em < s.autoMaxMobCap -> nm = (em + 1).coerceAtMost(s.autoMaxMobCap)
                    es < s.autoMaxSimulationDistance -> ns = es + 1
                    ev < s.autoMaxViewDistance -> nv = ev + 1
                }
                if (nv != ev || ns != es || nm != em) {
                    autoLastStepMs = now
                    autoGoodSinceMs = 0L
                    applyLiveTuning(s, nv, ns, nm, "step-up")
                }
            }
        } else {
            autoBadSinceMs = 0L
            autoGoodSinceMs = 0L
        }
    }

    private fun applyLiveTuning(s: PumpkinSettings, view: Int, sim: Int, mobCap: Int, reason: String) {
        val tempCfg = s.copy(mobCapPerPlayer = mobCap)
        _uiState.update {
            it.copy(
                effectiveViewDistance = view,
                effectiveSimulationDistance = sim,
                effectiveMobCap = mobCap
            )
        }
        scope.launch {
            MsmpClient.setViewDistance(s.managementPort, s.managementSecret, view)
            MsmpClient.setSimulationDistance(s.managementPort, s.managementSecret, sim)
            MsmpClient.pushPocketConfig(s.managementPort, s.managementSecret, ConfigManager.renderPocketJson(tempCfg))
            appendLog("[Auto-Scale] $reason -> view=$view, sim=$sim, mobCap=$mobCap")
        }
    }

    fun refreshTelemetry(context: Context) {
        val appCtx = context.applicationContext
        val (totalMb, availMb) = readMemoryMb(appCtx)
        val tempC = readBatteryTempC(appCtx)
        val current = _uiState.value
        telemetryTick++

        var players = current.players
        var msmpOk = false
        var tps = current.tps
        var mspt = current.mspt
        var rss = current.serverRssMb
        var pendingOwners = current.pendingOwners
        var pregen = current.pregen
        var events = current.events
        var features = current.features
        var featureLogs = current.featureLogs
        var runState = current.runState
        var statusNote = current.statusNote
        var effView = current.effectiveViewDistance
        var effSim = current.effectiveSimulationDistance
        var effMob = current.effectiveMobCap

        if (current.runState == ServerRunState.RUNNING || current.runState == ServerRunState.STARTING) {
            val tel = MsmpClient.fetchPocketTelemetry(current.settings.managementPort, current.settings.managementSecret)
            if (tel != null) {
                msmpOk = true
                if (runState == ServerRunState.STARTING) {
                    runState = ServerRunState.RUNNING
                    statusNote = "Online • Cross-play ready"
                }
                ranSinceLastBackup = true
                tps = tel.tps
                mspt = tel.mspt
                rss = tel.rssMb
                effView = tel.viewDistance
                effSim = tel.simulationDistance
                effMob = tel.mobCapPerPlayer
                pendingOwners = tel.pendingOwners
                pregen = tel.pregen
                if (pregen.running || pregen.canResume) {
                    MsmpClient.pushPregenTelemetry(current.settings.managementPort, current.settings.managementSecret, tempC)?.let {
                        pregen = it
                    }
                }
                // Phase 4 cadence split: players 8 s, events 30 s, features 60 s.
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastPlayersFetchMs >= 8_000L || players.isEmpty()) {
                    lastPlayersFetchMs = nowMs
                    MsmpClient.fetchPlayersDetail(current.settings.managementPort, current.settings.managementSecret)?.let {
                        players = it
                    }
                }
                if (nowMs - lastEventsFetchMs >= 30_000L || events.isEmpty()) {
                    lastEventsFetchMs = nowMs
                    MsmpClient.fetchEvents(current.settings.managementPort, current.settings.managementSecret)?.let { res ->
                        events = res.events
                    }
                }
                if (nowMs - lastFeaturesFetchMs >= 60_000L || features.isEmpty()) {
                    lastFeaturesFetchMs = nowMs
                    MsmpClient.fetchFeatures(current.settings.managementPort, current.settings.managementSecret)?.let { res ->
                        features = res.features
                        featureLogs = res.logs
                    }
                }
                if (players.isNotEmpty()) autoSleep.markActive()

                evaluateAutoScale(current.settings, tps, mspt, tempC, availMb)

                if (current.settings.autoSleepEnabled &&
                    autoSleep.shouldSleep(current.settings.autoSleepIdleMinutes, players.size)
                ) {
                    enterAutoSleep("Idle ${current.settings.autoSleepIdleMinutes}m with 0 players")
                }
            }
            if (tel == null && serverProcess?.isAliveSafe() != true &&
                (runState == ServerRunState.RUNNING || runState == ServerRunState.STARTING)
            ) {
                // Adopted server died untracked: no exit handler will clear the state,
                // so detect it here (management down + no process anywhere).
                // Throttle `su` PID checks to max once every 20s to avoid Magisk CPU spikes.
                val nowMs = System.currentTimeMillis()
                val shouldCheckPid = nowMs - lastOrphanPidCheckMs >= 20_000L
                val orphanAlive = if (!shouldCheckPid) {
                    true
                } else {
                    lastOrphanPidCheckMs = nowMs
                    RootBoostController.isRootAvailable() &&
                        RootBoostController.resolveProcessPid(null, HOT_SWAP_BIN.name) != null
                }
                if (!orphanAlive) {
                    runState = ServerRunState.CRASHED
                    statusNote = "Server process exited unexpectedly"
                    scheduleCrashRecovery(appCtx, launchGeneration, "Untracked server exit detected")
                }
            } else if (tel != null) {
                lastOrphanPidCheckMs = 0L
                if (serverStartedAtMs > 0L && System.currentTimeMillis() - serverStartedAtMs >= 60_000L) {
                    crashAttempts.set(0)
                }
            }
        }

        if (current.settings.autoBackupEnabled && (runState == ServerRunState.RUNNING || ranSinceLastBackup)) {
            val intervalMs = current.settings.autoBackupIntervalHours.coerceAtLeast(1) * 3_600_000L
            // Phase 4: auto-backup only in an idle window (0 players) so a live
            // busy server is never stalled by the backup copy. Manual backup
            // still runs (with save flush first).
            if (System.currentTimeMillis() - lastBackupAtMs >= intervalMs && current.players.isEmpty()) {
                lastBackupAtMs = System.currentTimeMillis()
                ranSinceLastBackup = (runState == ServerRunState.RUNNING)
                handleBackupAction(appCtx, "create")
            }
        }

        if (current.runState == ServerRunState.RUNNING &&
            current.settings.scheduledRestartHours > 0 &&
            serverStartedAtMs > 0L
        ) {
            val restartIntervalMs = current.settings.scheduledRestartHours.coerceAtLeast(1) * 3_600_000L
            if (System.currentTimeMillis() - serverStartedAtMs >= restartIntervalMs) {
                serverStartedAtMs = System.currentTimeMillis()
                appendLog("[Watchdog] Scheduled auto-restart (${current.settings.scheduledRestartHours}h uptime reached) — restarting cleanly...")
                restartServer(appCtx)
            }
        }

        val cpuPct = readCpuLoadPercent(if (msmpOk) mspt else 0f)

        _uiState.update { cur ->
            // Auto-Sleep / stop / crash state changes may land while this refresh is awaiting MSMP.
            val keepState = cur.runState == ServerRunState.SLEEPING ||
                cur.runState == ServerRunState.STOPPING ||
                cur.runState == ServerRunState.STOPPED ||
                cur.runState == ServerRunState.CRASHED
            cur.copy(
                runState = if (keepState) cur.runState else runState,
                statusNote = if (keepState) cur.statusNote else statusNote,
                batteryOptIgnored = isBatteryOptimizationIgnored(appCtx),
                ramTotalMb = totalMb,
                ramAvailableMb = availMb,
                ramUsedMb = (totalMb - availMb).coerceAtLeast(0),
                serverRssMb = rss,
                effectiveViewDistance = effView,
                effectiveSimulationDistance = effSim,
                effectiveMobCap = effMob,
                cpuLoadPercent = cpuPct,
                batteryTempC = tempC,
                thermalState = classifyThermal(tempC),
                lanIp = detectLanIp(),
                onlinePlayers = players.size,
                players = players,
                tps = tps,
                mspt = mspt,
                msmpConnected = msmpOk,
                pendingOwners = pendingOwners,
                pregen = pregen,
                events = events,
                features = features,
                featureLogs = featureLogs,
                playit = playit.current(),
                webDashboardRunning = remoteWeb.isRunning(),
                tunnelStatus = if (AppRole.isNode) "" else cur.tunnelStatus,
                hubAdminPassword = if (AppRole.isHub) remoteWeb.hubCredentialsSnapshot().optString("admin_password", "") else "",
                hubHandshakeSecret = if (AppRole.isHub) remoteWeb.hubCredentialsSnapshot().optString("handshake_secret", "") else "",
                hubLegacyHandshakeAllowed = if (AppRole.isHub) remoteWeb.hubCredentialsSnapshot().optBoolean("allow_legacy_handshake", true) else true
            )
        }
    }

    fun scanPlugins(serverDir: File): List<PluginRecord> {
        val pluginsDir = File(serverDir, "plugins")
        if (!pluginsDir.exists()) return emptyList()
        return pluginsDir.listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".wasm") || it.name.endsWith(".wasm.disabled")) }
            ?.sortedBy { it.name.lowercase() }
            ?.map { f ->
                val enabled = f.name.endsWith(".wasm")
                val base = f.name.removeSuffix(".disabled")
                PluginRecord(base.removeSuffix(".wasm"), f.name, enabled, f.length())
            } ?: emptyList()
    }

    fun togglePlugin(context: Context, plugin: PluginRecord, enable: Boolean) {
        val pluginsDir = File(serverDir(context), "plugins")
        val src = File(pluginsDir, plugin.fileName)
        if (!src.exists()) return
        val base = plugin.fileName.removeSuffix(".disabled")
        val dst = File(pluginsDir, if (enable) base else "$base.disabled")
        if (src.renameTo(dst)) appendLog("[Plugins] ${if (enable) "Enabled" else "Disabled"} ${plugin.displayName}")
        _uiState.update { it.copy(plugins = scanPlugins(serverDir(context))) }
    }

    fun deletePlugin(context: Context, plugin: PluginRecord) {
        val target = File(File(serverDir(context), "plugins"), plugin.fileName)
        if (target.exists() && target.delete()) appendLog("[Plugins] Deleted ${plugin.displayName}")
        _uiState.update { it.copy(plugins = scanPlugins(serverDir(context))) }
    }

    fun importPlugin(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        val displayName = resolveDocumentName(appCtx, uri) ?: "plugin.wasm"
        scope.launch {
            val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_").let { if (it.endsWith(".wasm")) it else "$it.wasm" }
            try {
                val bytes = appCtx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@launch
                if (bytes.size < 4 || !bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte()))) {
                    appendLog("[Plugins] Rejected $safeName: invalid WASM header.")
                    return@launch
                }
                val dir = File(serverDir(appCtx), "plugins").apply { mkdirs() }
                File(dir, safeName).writeBytes(bytes)
                appendLog("[Plugins] Imported $safeName (${bytes.size / 1024} KB).")
                _uiState.update { it.copy(plugins = scanPlugins(serverDir(appCtx))) }
            } catch (e: Exception) {
                appendLog("[Plugins] Import failed: ${e.message}")
            }
        }
    }

    fun importPluginFromUrl(context: Context, urlString: String) {
        val appCtx = context.applicationContext
        val cleanUrl = urlString.trim()
        if (!cleanUrl.startsWith("https://") && !cleanUrl.startsWith("http://")) {
            appendLog("[Plugins] Invalid URL.")
            return
        }
        val inferred = cleanUrl.substringBefore('?').substringAfterLast('/').ifBlank { "plugin.wasm" }
        val safeName = inferred.replace(Regex("[^a-zA-Z0-9._-]"), "_").let { if (it.endsWith(".wasm")) it else "$it.wasm" }
        scope.launch {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000; readTimeout = 20000; instanceFollowRedirects = true
                }
                if (conn.responseCode !in 200..299) {
                    appendLog("[Plugins] Download failed: HTTP ${conn.responseCode}")
                    return@launch
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.size < 4 || !bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte()))) {
                    appendLog("[Plugins] URL did not return a valid .wasm file.")
                    return@launch
                }
                val dir = File(serverDir(appCtx), "plugins").apply { mkdirs() }
                File(dir, safeName).writeBytes(bytes)
                appendLog("[Plugins] Installed $safeName (${bytes.size / 1024} KB).")
                _uiState.update { it.copy(plugins = scanPlugins(serverDir(appCtx))) }
            } catch (e: Exception) {
                appendLog("[Plugins] Download error: ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }
    }

    fun restartServer(context: Context) {
        val appCtx = context.applicationContext
        stopServer()
        scope.launch {
            // Wait for tracked process to exit (bounded 10s)
            repeat(40) { if (serverProcess?.isAliveSafe() != true) return@repeat; delay(250) }
            // Also wait for any untracked/root pumpkin-server PID to exit (bounded 10s)
            if (RootBoostController.isRootAvailable()) {
                repeat(40) {
                    if (RootBoostController.resolveProcessPid(null, HOT_SWAP_BIN.name) == null) return@repeat
                    delay(250)
                }
            }
            startServer(appCtx)
        }
    }

    fun saveWorldNow() {
        val s = _uiState.value.settings
        scope.launch {
            if (!MsmpClient.saveWorld(s.managementPort, s.managementSecret, flush = true)) sendCommand("save-all")
            else appendLog("[Agent] World saved (flushed).")
        }
    }

    fun broadcastMessage(message: String) {
        if (message.isNotBlank()) sendCommand("say ${message.trim()}")
    }

    fun readRawConfig(context: Context): String = ConfigManager.readRawConfig(serverDir(context), _uiState.value.settings)
    fun saveRawConfig(context: Context, rawToml: String) {
        ConfigManager.writeRawConfig(serverDir(context), rawToml)
        appendLog("[PumpkinPocket] Saved raw pumpkin.toml.")
    }

    private fun resolveDocumentName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            val i = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (it.moveToFirst() && i >= 0) it.getString(i) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/')
    } catch (_: Exception) { uri.lastPathSegment?.substringAfterLast('/') }

    private fun classifyThermal(tempC: Float): ThermalState = when {
        tempC >= 46f -> ThermalState.CRITICAL
        tempC >= 42f -> ThermalState.SEVERE
        tempC >= 38f -> ThermalState.MODERATE
        else -> ThermalState.NOMINAL
    }

    private fun readMemoryMb(context: Context): Pair<Long, Long> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return (info.totalMem / (1024 * 1024)) to (info.availMem / (1024 * 1024))
    }

    private fun readCpuLoadPercent(msptHint: Float = 0f): Float {
        // 1. Try direct /proc/stat once (Android 8+ SELinux blocks untrusted_app from /proc/stat).
        // NEVER fork `su` inside the 4s telemetry loop — Magisk spawns an ART ContentProvider
        // log process per invocation, spiking CPU to ~95% and thrashing system_server.
        val statLine = if (!procStatBlocked) {
            try {
                File("/proc/stat").bufferedReader().use { it.readLine() }
            } catch (_: Exception) {
                procStatBlocked = true
                null
            }
        } else null

        if (statLine != null && statLine.startsWith("cpu")) {
            val nums = statLine.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
            if (nums.size >= 4) {
                val idle = nums[3] + nums.getOrElse(4) { 0L }
                val total = nums.sum()
                val dt = total - lastCpuTotal
                val di = idle - lastCpuIdle
                lastCpuTotal = total
                lastCpuIdle = idle
                if (dt > 0) {
                    return (((dt - di).toFloat() / dt.toFloat()) * 100f).coerceIn(0f, 100f)
                }
            }
        }

        // 2. Non-root fallback: measure own non-root server child process CPU via /proc/<pid>/stat
        val proc = if (!activeBinaryViaRoot) serverProcess else null
        if (proc != null) {
            try {
                val pidField = proc.javaClass.getDeclaredField("pid").apply { isAccessible = true }
                val pid = pidField.getInt(proc)
                val raw = File("/proc/$pid/stat").readText()
                val afterComm = raw.substringAfterLast(") ").trim().split(Regex("\\s+"))
                if (afterComm.size >= 14) {
                    val utime = afterComm[11].toLongOrNull() ?: 0L
                    val stime = afterComm[12].toLongOrNull() ?: 0L
                    val ticks = utime + stime
                    val nowMs = System.currentTimeMillis()
                    val prevTicks = lastProcCpuTicks
                    val prevMs = lastProcCpuWallMs
                    lastProcCpuTicks = ticks
                    lastProcCpuWallMs = nowMs
                    if (prevMs > 0L && nowMs > prevMs) {
                        val dtSec = (nowMs - prevMs) / 1000f
                        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
                        // Standard Android/Linux USER_HZ = 100 ticks/sec
                        return (((ticks - prevTicks) / 100f) / (dtSec * cores) * 100f).coerceIn(0f, 100f)
                    }
                    return 0f
                }
            } catch (_: Exception) {
                // Fall through to MSPT tick-load estimate
            }
        }

        // 3. Zero-overhead fallback when running rooted/adopted: Minecraft tick-budget utilization (50ms = 100%)
        return if (msptHint > 0f) ((msptHint / 50f) * 100f).coerceIn(0f, 100f) else 0f
    }

    private fun readBatteryTempC(context: Context): Float {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300) / 10f
    }

    private fun detectLanIp(): String {
        return try {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }?.hostAddress ?: "127.0.0.1"
        } catch (_: Exception) { "127.0.0.1" }
    }
}
