package org.pumpkinpocket.core

enum class ServerRunState {
    STOPPED,
    STARTING,
    RUNNING,
    SLEEPING,
    STOPPING,
    CRASHED
}

enum class ThermalState(val label: String) {
    NOMINAL("Cool"),
    MODERATE("Warm"),
    SEVERE("Hot"),
    CRITICAL("Overheating")
}

data class PendingOwnerRecord(
    val username: String,
    val ip: String,
    val requestedAtSecs: Long
)

data class PregenUiState(
    val running: Boolean = false,
    val paused: Boolean = false,
    val dimension: String = "overworld",
    val centerX: Int = 0,
    val centerZ: Int = 0,
    val radiusBlocks: Int = 1000,
    val rateChunksPerSec: Int = 25,
    val doneChunks: Long = 0,
    val totalChunks: Long = 0,
    val percent: Float = 0f,
    val chunksPerSec: Float = 0f,
    val etaSecs: Long = 0L,
    val worldSizeMb: Float = 0f,
    val canResume: Boolean = false,
    val pauseReason: String = ""
)

data class EventUiRecord(
    val id: String,
    val name: String,
    val trigger: String = "manual",
    val autoStart: Boolean = false,
    val active: Boolean = false,
    val paused: Boolean = false
)

data class FeatureUiRecord(
    val id: String,
    val name: String,
    val description: String = "",
    val enabled: Boolean = false,
    val commands: List<String> = emptyList(),
    val hooks: List<String> = emptyList(),
    val script: String = "",
    val errorCount: Int = 0,
    val lastError: String = ""
)

data class PumpkinSettings(
    // Setup Wizard
    val setupComplete: Boolean = false,

    // Server Identity & World
    val motd: String = "PumpkinPocket Cross-Play Server",
    val worldName: String = "world",
    val worldSeed: String = "",
    val gameMode: String = "Survival",
    val difficulty: String = "Normal",
    val hardcore: Boolean = false,
    val forceGameMode: Boolean = false,
    val pvpEnabled: Boolean = true,
    val allowNether: Boolean = true,
    val allowEnd: Boolean = true,
    val spawnProtection: Int = 0,
    val opPermissionLevel: Int = 4,
    val targetTps: Float = 20.0f,

    // Cracked & Zero-Friction Security
    val javaOnlineMode: Boolean = false,
    val bedrockEnabled: Boolean = true,
    val bedrockOnlineMode: Boolean = false,
    val bedrockUsernamePrefix: String = ".",
    val whitelistEnabled: Boolean = false,
    val enforceWhitelist: Boolean = false,
    val ownerUsernames: String = "DON_GAMER",
    val ownerLanOnly: Boolean = false,
    val ownerRequireApproval: Boolean = true,
    val ownerBlockCreative: Boolean = true,
    val pinMaxFailures: Int = 3,
    val pinTempBanSecs: Int = 600,

    // Performance Mode (Manual Fixed vs Auto-Scale)
    val perfMode: String = "fixed", // "fixed" | "auto"
    val maxPlayers: Int = 30,
    val viewDistance: Int = 6,
    val simulationDistance: Int = 4,
    val autoMinViewDistance: Int = 4,
    val autoMaxViewDistance: Int = 8,
    val autoMinSimulationDistance: Int = 2,
    val autoMaxSimulationDistance: Int = 6,
    val autoMinMobCap: Int = 6,
    val autoMaxMobCap: Int = 16,
    val compressionLevel: Int = 1,
    val chunkFormat: String = "pump",
    val autosaveTicks: Int = 1200,
    val earEnabled: Boolean = false,
    val earActivationRange: Int = 32,
    val mobCapPerPlayer: Int = 70,
    val globalEntityCap: Int = 800,
    val worldBorderRadius: Int = 2000,

    // World Pre-Generator defaults
    val pregenDimension: String = "overworld",
    val pregenCenterX: Int = 0,
    val pregenCenterZ: Int = 0,
    val pregenRadius: Int = 1000,
    val pregenRateChunksPerSec: Int = 25,
    val pregenAutoPauseTempEnabled: Boolean = true,
    val pregenAutoPauseTempC: Float = 40.0f,
    val pregenAutoPausePlayers: Boolean = true,

    // Custom Events (strict manual default OFF)
    val eventsEnabled: Boolean = false,
    val eventsAutoTrigger: Boolean = false,

    // Native Java Multi-Version (ViaBackwards / ViaRewind)
    val multiversionEnabled: Boolean = true,

    // Anti-Xray (Rust Chunk Layer)
    val antiXrayEnabled: Boolean = true,
    val antiXrayCullY: Int = 16,
    val antiXraySurfaceY: Int = 48,

    // Spawn & Lightweight Native SMP
    val randomSpawnEnabled: Boolean = true,
    val randomSpawnRadius: Int = 1000,
    val smpSpawnEnabled: Boolean = true,
    val smpHomeEnabled: Boolean = true,
    val smpTpaEnabled: Boolean = true,
    val smpClaimEnabled: Boolean = true,
    val smpClaimRadius: Int = 16,
    val smpChatCooldownMs: Int = 800,

    // Networking, Proxy Protocol v2 & Playit.gg Dual Tunnels
    val javaPort: Int = 25565,
    val bedrockPort: Int = 19132,
    val lanBroadcast: Boolean = true,
    val proxyProtocolV2Enabled: Boolean = true,
    val bedrockExternalIp: String = "",
    val bedrockStunServers: String = "stun:stun.l.google.com:19302",
    val playitAutoStart: Boolean = true,
    val tunnelProvider: String = "playit.gg",

    // MSMP / Real-Time ADB Agent Bridge (127.0.0.1:25585)
    val managementPort: Int = 25585,
    val managementSecret: String = "",

    // Agent Studio Direct AI Endpoint (OpenAI-compatible / Gemini / Local PC LAN Agent)
    val aiEndpointUrl: String = "",
    val aiModel: String = "gpt-4o-mini",
    val aiApiKey: String = "",

    // WASM Plugins (64-bit arm64 only)
    val pluginsEnabled: Boolean = true,
    val pluginsHotReload: Boolean = false,
    val pluginsAllowUnsigned: Boolean = true,

    // Power, Auto-Sleep, Auto-Restart, Backups & Magisk Root Boost
    val autoSleepEnabled: Boolean = true,
    val autoSleepIdleMinutes: Int = 5,
    val autoStartOnBoot: Boolean = false,
    val crashAutoRestart: Boolean = true,
    val scheduledRestartHours: Int = 0,
    val autoBackupEnabled: Boolean = false,
    val autoBackupIntervalHours: Int = 6,
    val rootBoostEnabled: Boolean = false,
    val rootPinPerformanceCores: Boolean = false,

    // Resource Pack (Java Edition)
    val resourcePackEnabled: Boolean = false,
    val resourcePackUrl: String = "",
    val resourcePackSha1: String = "",
    val resourcePackForce: Boolean = false,
    val resourcePackPrompt: String = "",

    // Secure LAN Remote Web Dashboard (salted PBKDF2 hash stored, never plaintext)
    val remoteWebEnabled: Boolean = true,
    val remoteWebPort: Int = 8088,
    val webPinSaltHex: String = "",
    val webPinHashHex: String = "",

    // Secure tunnel to the main server: this phone keeps an outbound-only
    // connection to the main hub's security tunnel (:7777) so the owner can
    // reach this phone's unchanged LAN panel through the main server.
    // The same clusterSecret must be set on the main hub and on every node.
    val clusterEnabled: Boolean = false,
    val clusterNodeId: String = "",
    val clusterNodeName: String = "",
    val clusterMainUrl: String = "",
    val clusterSecret: String = "",
    // Only kept in memory during the current session when generated or explicitly changed by user
    val sessionWebPinDisplay: String = ""
)

data class PlayerRecord(
    val name: String,
    val edition: String = "Java",
    val ip: String = "",
    val hasPin: Boolean = false,
    val frozen: Boolean = false,
    val muted: Boolean = false,
    val isOp: Boolean = false,
    val isWhitelisted: Boolean = false
)

data class PluginRecord(
    val displayName: String,
    val fileName: String,
    val enabled: Boolean,
    val sizeBytes: Long
)

/** One node phone connected to this main hub through the secure tunnel. */
data class TunnelNodeUi(
    val nodeId: String = "",
    val nodeName: String = "",
    val online: Boolean = false,
    val ageSecs: Long = 0L
)

data class DashboardUiState(
    val runState: ServerRunState = ServerRunState.STOPPED,
    val engineAvailable: Boolean = false,
    val binarySource: String = "bundled",
    val uiSource: String = "embedded",
    val hotSwapAvailable: Boolean = false,
    val deviceAbi: String = "armeabi-v7a",
    val wasmSupported: Boolean = false,
    val batteryOptIgnored: Boolean = false,
    val statusNote: String = "Ready",
    val onlinePlayers: Int = 0,
    val tps: Float = 20.0f,
    val mspt: Float = 0.0f,
    val effectiveViewDistance: Int = 6,
    val effectiveSimulationDistance: Int = 4,
    val effectiveMobCap: Int = 12,
    val serverRssMb: Long = 0L,
    val ramUsedMb: Long = 0L,
    val ramTotalMb: Long = 3584L,
    val ramAvailableMb: Long = 1700L,
    val cpuLoadPercent: Float = 0.0f,
    val batteryTempC: Float = 32.0f,
    val thermalState: ThermalState = ThermalState.NOMINAL,
    val lanIp: String = "127.0.0.1",
    val isRooted: Boolean = false,
    val rootBoostActive: Boolean = false,
    val msmpConnected: Boolean = false,
    val serverVersion: String = "",
    val webDashboardRunning: Boolean = false,
    val playit: PlayitTelemetry = PlayitTelemetry(),
    val pregen: PregenUiState = PregenUiState(),
    val pendingOwners: List<PendingOwnerRecord> = emptyList(),
    val events: List<EventUiRecord> = emptyList(),
    val features: List<FeatureUiRecord> = emptyList(),
    val featureLogs: List<String> = emptyList(),
    val backups: List<BackupRecord> = emptyList(),
    val logs: List<String> = emptyList(),
    val players: List<PlayerRecord> = emptyList(),
    val plugins: List<PluginRecord> = emptyList(),
    val tunnelStatus: String = "",
    /** Fixed by APK flavor: "main" on the hub, "node" on node builds. Never "off". */
    val tunnelRole: String = "main",
    val tunnelNodes: List<TunnelNodeUi> = emptyList(),
    /** Hub-only owner credentials (blank on node builds). */
    val hubAdminPassword: String = "",
    val hubHandshakeSecret: String = "",
    val hubLegacyHandshakeAllowed: Boolean = true,
    val settings: PumpkinSettings = PumpkinSettings()
)
