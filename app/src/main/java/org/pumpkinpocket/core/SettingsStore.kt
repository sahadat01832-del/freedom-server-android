package org.pumpkinpocket.core

import android.content.Context
import android.os.Build
import android.provider.Settings

/** Persists all PumpkinPocket settings using salted PBKDF2 hash for the Web Panel PIN. */
object SettingsStore {
    private const val PREFS = "pumpkin_pocket"
    private const val SEED_FLAG = "baked_config_seed_v2"

    fun load(context: Context): PumpkinSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existingSecret = p.getString("management_secret", "").orEmpty()
        val secret = if (existingSecret.isNotBlank()) {
            existingSecret
        } else {
            ConfigManager.generateSecretHex().also {
                p.edit().putString("management_secret", it).apply()
            }
        }

        // Baked build configuration: seed the shared tunnel secret + role once per install.
        // Hub: main role (blank main URL). Node: baked main URL, dials automatically.
        val bakedSecret = AppRole.bakedTunnelSecret.trim()
        if (!p.getBoolean(SEED_FLAG, false)) {
            val seededSecret = bakedSecret.ifBlank {
                p.getString("cluster_secret", "").orEmpty().ifBlank { ConfigManager.generateSecretHex() }
            }
            val seededMainUrl = if (AppRole.isNode) AppRole.bakedMainUrl.trim() else ""
            val editor = p.edit()
                .putBoolean("cluster_enabled", true)
                .putString("cluster_secret", seededSecret)
                .putString("cluster_main_url", seededMainUrl)
                .putBoolean(SEED_FLAG, true)
            if (AppRole.isNode) {
                editor.putBoolean("auto_start_on_boot", true)
            }
            editor.apply()
        }

        val existingClusterSecret = p.getString("cluster_secret", "").orEmpty()
        val clusterSecret = when {
            existingClusterSecret.isNotBlank() -> existingClusterSecret
            bakedSecret.isNotBlank() -> bakedSecret
            else -> ConfigManager.generateSecretHex().also {
                p.edit().putString("cluster_secret", it).apply()
            }
        }

        // Stable auto-generated node id (model + short code). Editable in Settings on hub;
        // node shows it as a neutral device label.
        var clusterNodeId = p.getString("cluster_node_id", "").orEmpty()
        if (clusterNodeId.isBlank()) {
            val androidId = try {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
            } catch (_: Exception) {
                ""
            }
            clusterNodeId = NodeIdentity.generate(androidId, Build.MANUFACTURER, Build.MODEL)
            p.edit().putString("cluster_node_id", clusterNodeId).apply()
        }

        // Migrate any legacy plaintext `remote_web_pin` into salted PBKDF2 hash and delete plaintext.
        var saltHex = p.getString("web_pin_salt", "").orEmpty()
        var hashHex = p.getString("web_pin_hash", "").orEmpty()
        var sessionDisplay = ""
        val legacyPlain = p.getString("remote_web_pin", "").orEmpty()
        if (saltHex.isBlank() || hashHex.isBlank()) {
            val initialPin = legacyPlain.ifBlank { ConfigManager.generatePin4() }
            val hashed = PasswordHasher.hash(initialPin)
            saltHex = hashed.saltHex
            hashHex = hashed.hashHex
            sessionDisplay = initialPin
            p.edit()
                .putString("web_pin_salt", saltHex)
                .putString("web_pin_hash", hashHex)
                .remove("remote_web_pin")
                .apply()
        } else if (legacyPlain.isNotBlank()) {
            p.edit().remove("remote_web_pin").apply()
        }

        var savedView = p.getInt("view_distance", 6)
        var savedSim = p.getInt("simulation_distance", 4)
        var savedSpawnProt = p.getInt("spawn_protection", 0)
        var savedEventsEnabled = p.getBoolean("events_enabled", false)
        var savedEventsAutoTrigger = p.getBoolean("events_auto_trigger", false)
        val randomSpawn = p.getBoolean("random_spawn_enabled", true)

        // v0.3.4 capacity migration (20-50 concurrent players): one-time only, user can
        // change every value back in Settings afterwards. Raises the player ceiling to
        // 50 and switches the default 6/4 fixed profile to auto-scale, whose bounds
        // step view/sim/mob-cap down under TPS/RAM/thermal stress and back up when healthy.
        if (!p.getBoolean("prefs_v034_capacity50", false)) {
            val e = p.edit()
            e.putInt("max_players", p.getInt("max_players", 50).coerceAtLeast(50))
            e.putBoolean("ear_enabled", true)
            e.putInt("global_entity_cap", p.getInt("global_entity_cap", 200).coerceAtMost(350))
            if ((p.getString("perf_mode", "fixed") ?: "fixed") == "fixed" && savedView == 6 && savedSim == 4) {
                e.putString("perf_mode", "auto")
                e.putInt("auto_min_view_distance", 4)
                e.putInt("auto_max_view_distance", 6)
                e.putInt("auto_min_simulation_distance", 2)
                e.putInt("auto_max_simulation_distance", 4)
                e.putInt("auto_min_mob_cap", 6)
                e.putInt("auto_max_mob_cap", 12)
            }
            e.putBoolean("prefs_v034_capacity50", true)
            e.apply()
        }

        if (!p.getBoolean("prefs_v032_migration", false)) {
            if ((savedView == 16 && savedSim == 10) || (savedView == 10 && savedSim == 6)) {
                savedView = 6
                savedSim = 4
            }
            if (randomSpawn && savedSpawnProt == 16) {
                savedSpawnProt = 0
            }
            savedEventsEnabled = false
            savedEventsAutoTrigger = false
            p.edit()
                .putBoolean("prefs_v032_migration", true)
                .putBoolean("prefs_v031_defaults_migrated", true)
                .putInt("view_distance", savedView)
                .putInt("simulation_distance", savedSim)
                .putInt("spawn_protection", savedSpawnProt)
                .putBoolean("events_enabled", false)
                .putBoolean("events_auto_trigger", false)
                .apply()
        }

        // v1.8.0 autosave migration: convert legacy 9000-tick (7.5m) setting to 1200-tick (60s) once.
        if (!p.getBoolean("prefs_autosave_1200_v180", false)) {
            val e = p.edit()
            if (p.getInt("autosave_ticks", 1200) == 9000) {
                e.putInt("autosave_ticks", 1200)
            }
            e.putBoolean("prefs_autosave_1200_v180", true)
            e.apply()
        }

        return PumpkinSettings(
            setupComplete = p.getBoolean("setup_complete", false),
            motd = p.getString("motd", "PumpkinPocket Cross-Play Server") ?: "PumpkinPocket Cross-Play Server",
            worldName = p.getString("world_name", "world") ?: "world",
            worldSeed = p.getString("world_seed", "") ?: "",
            gameMode = p.getString("game_mode", "Survival") ?: "Survival",
            difficulty = p.getString("difficulty", "Normal") ?: "Normal",
            hardcore = p.getBoolean("hardcore", false),
            forceGameMode = p.getBoolean("force_game_mode", false),
            pvpEnabled = p.getBoolean("pvp_enabled", true),
            allowNether = p.getBoolean("allow_nether", true),
            allowEnd = p.getBoolean("allow_end", true),
            spawnProtection = savedSpawnProt,
            opPermissionLevel = p.getInt("op_permission_level", 4),
            targetTps = p.getFloat("target_tps", 20.0f),

            javaOnlineMode = p.getBoolean("java_online_mode", false),
            bedrockEnabled = p.getBoolean("bedrock_enabled", true),
            bedrockOnlineMode = p.getBoolean("bedrock_online_mode", false),
            bedrockUsernamePrefix = p.getString("bedrock_prefix", ".") ?: ".",
            whitelistEnabled = p.getBoolean("whitelist_enabled", false),
            enforceWhitelist = p.getBoolean("enforce_whitelist", false),
            ownerUsernames = p.getString("owner_usernames", "DON_GAMER") ?: "DON_GAMER",
            ownerLanOnly = p.getBoolean("owner_lan_only", false),
            ownerRequireApproval = p.getBoolean("owner_require_approval", true),
            ownerBlockCreative = p.getBoolean("owner_block_creative", true),
            pinMaxFailures = p.getInt("pin_max_failures", 3),
            pinTempBanSecs = p.getInt("pin_temp_ban_secs", 600),

            perfMode = p.getString("perf_mode", "auto") ?: "auto",
            maxPlayers = p.getInt("max_players", 50),
            viewDistance = savedView,
            simulationDistance = savedSim,
            // Phase 4 server profile: 30-40 player safe defaults (view <= 5,
            // sim <= 3, mobs 4-8 per player, 120 global, EAR 18m) and 60 s
            // autosave shaping to avoid large eMMC bursts.
            autoMinViewDistance = p.getInt("auto_min_view_distance", 4),
            autoMaxViewDistance = p.getInt("auto_max_view_distance", 5),
            autoMinSimulationDistance = p.getInt("auto_min_simulation_distance", 2),
            autoMaxSimulationDistance = p.getInt("auto_max_simulation_distance", 3),
            autoMinMobCap = p.getInt("auto_min_mob_cap", 4),
            autoMaxMobCap = p.getInt("auto_max_mob_cap", 8),
            compressionLevel = p.getInt("compression_level", 1),
            chunkFormat = p.getString("chunk_format", "pump") ?: "pump",
            autosaveTicks = p.getInt("autosave_ticks", 1200),
            earEnabled = p.getBoolean("ear_enabled", true),
            earActivationRange = p.getInt("ear_activation_range", 18),
            mobCapPerPlayer = p.getInt("mob_cap_per_player", 8),
            globalEntityCap = p.getInt("global_entity_cap", 120),
            worldBorderRadius = p.getInt("world_border_radius", 2000),

            pregenDimension = p.getString("pregen_dimension", "overworld") ?: "overworld",
            pregenCenterX = p.getInt("pregen_center_x", 0),
            pregenCenterZ = p.getInt("pregen_center_z", 0),
            pregenRadius = p.getInt("pregen_radius", 1000),
            pregenRateChunksPerSec = p.getInt("pregen_rate_cps", 25).coerceIn(2, 60),
            pregenAutoPauseTempEnabled = p.getBoolean("pregen_auto_pause_temp_enabled", true),
            pregenAutoPauseTempC = p.getFloat("pregen_auto_pause_temp_c", 40.0f),
            pregenAutoPausePlayers = p.getBoolean("pregen_auto_pause_players", true),

            eventsEnabled = savedEventsEnabled,
            eventsAutoTrigger = savedEventsAutoTrigger,

            multiversionEnabled = p.getBoolean("multiversion_enabled", true),
            antiXrayEnabled = p.getBoolean("anti_xray_enabled", true),
            antiXrayCullY = p.getInt("anti_xray_cull_y", 16),
            antiXraySurfaceY = p.getInt("anti_xray_surface_y", 48),

            randomSpawnEnabled = randomSpawn,
            randomSpawnRadius = p.getInt("random_spawn_radius", 1000),
            smpSpawnEnabled = p.getBoolean("smp_spawn_enabled", true),
            smpHomeEnabled = p.getBoolean("smp_home_enabled", true),
            smpTpaEnabled = p.getBoolean("smp_tpa_enabled", true),
            smpClaimEnabled = p.getBoolean("smp_claim_enabled", true),
            smpClaimRadius = p.getInt("smp_claim_radius", 16),
            smpChatCooldownMs = p.getInt("smp_chat_cooldown_ms", 800),

            javaPort = p.getInt("java_port", 25565),
            bedrockPort = p.getInt("bedrock_port", 19132),
            lanBroadcast = p.getBoolean("lan_broadcast", true),
            proxyProtocolV2Enabled = p.getBoolean("proxy_v2_enabled", true),
            bedrockExternalIp = p.getString("bedrock_external_ip", "") ?: "",
            bedrockStunServers = p.getString("bedrock_stun_servers", "stun:stun.l.google.com:19302") ?: "stun:stun.l.google.com:19302",
            playitAutoStart = p.getBoolean("playit_auto_start", true),
            tunnelProvider = p.getString("tunnel_provider", "playit.gg") ?: "playit.gg",

            managementPort = p.getInt("management_port", 25585),
            managementSecret = secret,

            aiEndpointUrl = p.getString("ai_endpoint_url", "") ?: "",
            aiModel = p.getString("ai_model", "gpt-4o-mini") ?: "gpt-4o-mini",
            aiApiKey = p.getString("ai_api_key", "") ?: "",

            pluginsEnabled = p.getBoolean("plugins_enabled", true),
            pluginsHotReload = p.getBoolean("plugins_hot_reload", false),
            pluginsAllowUnsigned = p.getBoolean("plugins_allow_unsigned", true),

            autoSleepEnabled = p.getBoolean("auto_sleep_enabled", true),
            autoSleepIdleMinutes = p.getInt("auto_sleep_idle_minutes", 5),
            autoStartOnBoot = p.getBoolean("auto_start_on_boot", AppRole.isNode),
            crashAutoRestart = p.getBoolean("crash_auto_restart", true),
            scheduledRestartHours = p.getInt("scheduled_restart_hours", 0),
            autoBackupEnabled = p.getBoolean("auto_backup_enabled", false),
            autoBackupIntervalHours = p.getInt("auto_backup_interval_hours", 6),
            rootBoostEnabled = p.getBoolean("root_boost_enabled", false),
            rootPinPerformanceCores = p.getBoolean("root_pin_perf_cores", false),

            resourcePackEnabled = p.getBoolean("resource_pack_enabled", false),
            resourcePackUrl = p.getString("resource_pack_url", "") ?: "",
            resourcePackSha1 = p.getString("resource_pack_sha1", "") ?: "",
            resourcePackForce = p.getBoolean("resource_pack_force", false),
            resourcePackPrompt = p.getString("resource_pack_prompt", "") ?: "",

            remoteWebEnabled = p.getBoolean("remote_web_enabled", true),
            remoteWebPort = p.getInt("remote_web_port", 8088),
            clusterEnabled = p.getBoolean("cluster_enabled", AppRole.isNode || AppRole.isHub),
            clusterNodeId = clusterNodeId,
            clusterNodeName = p.getString("cluster_node_name", "") ?: "",
            clusterMainUrl = p.getString("cluster_main_url", "") ?: "",
            clusterSecret = clusterSecret,
            webPinSaltHex = saltHex,
            webPinHashHex = hashHex,
            sessionWebPinDisplay = sessionDisplay
        )
    }

    fun save(context: Context, s: PumpkinSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("setup_complete", s.setupComplete)
            .putString("motd", s.motd)
            .putString("world_name", s.worldName)
            .putString("world_seed", s.worldSeed)
            .putString("game_mode", s.gameMode)
            .putString("difficulty", s.difficulty)
            .putBoolean("hardcore", s.hardcore)
            .putBoolean("force_game_mode", s.forceGameMode)
            .putBoolean("pvp_enabled", s.pvpEnabled)
            .putBoolean("allow_nether", s.allowNether)
            .putBoolean("allow_end", s.allowEnd)
            .putInt("spawn_protection", s.spawnProtection)
            .putInt("op_permission_level", s.opPermissionLevel)
            .putFloat("target_tps", s.targetTps)
            .putBoolean("java_online_mode", s.javaOnlineMode)
            .putBoolean("bedrock_enabled", s.bedrockEnabled)
            .putBoolean("bedrock_online_mode", s.bedrockOnlineMode)
            .putString("bedrock_prefix", s.bedrockUsernamePrefix)
            .putBoolean("whitelist_enabled", s.whitelistEnabled)
            .putBoolean("enforce_whitelist", s.enforceWhitelist)
            .putString("owner_usernames", s.ownerUsernames)
            .putBoolean("owner_lan_only", s.ownerLanOnly)
            .putBoolean("owner_require_approval", s.ownerRequireApproval)
            .putBoolean("owner_block_creative", s.ownerBlockCreative)
            .putInt("pin_max_failures", s.pinMaxFailures)
            .putInt("pin_temp_ban_secs", s.pinTempBanSecs)
            .putString("perf_mode", s.perfMode)
            .putInt("max_players", s.maxPlayers)
            .putInt("view_distance", s.viewDistance)
            .putInt("simulation_distance", s.simulationDistance)
            .putInt("auto_min_view_distance", s.autoMinViewDistance)
            .putInt("auto_max_view_distance", s.autoMaxViewDistance)
            .putInt("auto_min_simulation_distance", s.autoMinSimulationDistance)
            .putInt("auto_max_simulation_distance", s.autoMaxSimulationDistance)
            .putInt("auto_min_mob_cap", s.autoMinMobCap)
            .putInt("auto_max_mob_cap", s.autoMaxMobCap)
            .putInt("compression_level", s.compressionLevel)
            .putString("chunk_format", s.chunkFormat)
            .putInt("autosave_ticks", s.autosaveTicks)
            .putBoolean("ear_enabled", s.earEnabled)
            .putInt("ear_activation_range", s.earActivationRange)
            .putInt("mob_cap_per_player", s.mobCapPerPlayer)
            .putInt("global_entity_cap", s.globalEntityCap)
            .putInt("world_border_radius", s.worldBorderRadius)
            .putString("pregen_dimension", s.pregenDimension)
            .putInt("pregen_center_x", s.pregenCenterX)
            .putInt("pregen_center_z", s.pregenCenterZ)
            .putInt("pregen_radius", s.pregenRadius)
            .putInt("pregen_rate_cps", s.pregenRateChunksPerSec)
            .putBoolean("pregen_auto_pause_temp_enabled", s.pregenAutoPauseTempEnabled)
            .putFloat("pregen_auto_pause_temp_c", s.pregenAutoPauseTempC)
            .putBoolean("pregen_auto_pause_players", s.pregenAutoPausePlayers)
            .putBoolean("events_enabled", s.eventsEnabled)
            .putBoolean("events_auto_trigger", s.eventsAutoTrigger)
            .putBoolean("multiversion_enabled", s.multiversionEnabled)
            .putBoolean("anti_xray_enabled", s.antiXrayEnabled)
            .putInt("anti_xray_cull_y", s.antiXrayCullY)
            .putInt("anti_xray_surface_y", s.antiXraySurfaceY)
            .putBoolean("random_spawn_enabled", s.randomSpawnEnabled)
            .putInt("random_spawn_radius", s.randomSpawnRadius)
            .putBoolean("smp_spawn_enabled", s.smpSpawnEnabled)
            .putBoolean("smp_home_enabled", s.smpHomeEnabled)
            .putBoolean("smp_tpa_enabled", s.smpTpaEnabled)
            .putBoolean("smp_claim_enabled", s.smpClaimEnabled)
            .putInt("smp_claim_radius", s.smpClaimRadius)
            .putInt("smp_chat_cooldown_ms", s.smpChatCooldownMs)
            .putInt("java_port", s.javaPort)
            .putInt("bedrock_port", s.bedrockPort)
            .putBoolean("lan_broadcast", s.lanBroadcast)
            .putBoolean("proxy_v2_enabled", s.proxyProtocolV2Enabled)
            .putString("bedrock_external_ip", s.bedrockExternalIp)
            .putString("bedrock_stun_servers", s.bedrockStunServers)
            .putBoolean("playit_auto_start", s.playitAutoStart)
            .putString("tunnel_provider", s.tunnelProvider)
            .putInt("management_port", s.managementPort)
            .putString("management_secret", s.managementSecret)
            .putString("ai_endpoint_url", s.aiEndpointUrl)
            .putString("ai_model", s.aiModel)
            .putString("ai_api_key", s.aiApiKey)
            .putBoolean("plugins_enabled", s.pluginsEnabled)
            .putBoolean("plugins_hot_reload", s.pluginsHotReload)
            .putBoolean("plugins_allow_unsigned", s.pluginsAllowUnsigned)
            .putBoolean("auto_sleep_enabled", s.autoSleepEnabled)
            .putInt("auto_sleep_idle_minutes", s.autoSleepIdleMinutes)
            .putBoolean("auto_start_on_boot", s.autoStartOnBoot)
            .putBoolean("crash_auto_restart", s.crashAutoRestart)
            .putInt("scheduled_restart_hours", s.scheduledRestartHours)
            .putBoolean("auto_backup_enabled", s.autoBackupEnabled)
            .putInt("auto_backup_interval_hours", s.autoBackupIntervalHours)
            .putBoolean("root_boost_enabled", s.rootBoostEnabled)
            .putBoolean("root_pin_perf_cores", s.rootPinPerformanceCores)
            .putBoolean("resource_pack_enabled", s.resourcePackEnabled)
            .putString("resource_pack_url", s.resourcePackUrl)
            .putString("resource_pack_sha1", s.resourcePackSha1)
            .putBoolean("resource_pack_force", s.resourcePackForce)
            .putString("resource_pack_prompt", s.resourcePackPrompt)
            .putBoolean("remote_web_enabled", s.remoteWebEnabled)
            .putInt("remote_web_port", s.remoteWebPort)
            .putBoolean("cluster_enabled", s.clusterEnabled)
            .putString("cluster_node_id", s.clusterNodeId)
            .putString("cluster_node_name", s.clusterNodeName)
            .putString("cluster_main_url", s.clusterMainUrl)
            .putString("cluster_secret", s.clusterSecret)
            .putString("web_pin_salt", s.webPinSaltHex)
            .putString("web_pin_hash", s.webPinHashHex)
            .remove("remote_web_pin")
            .apply()
    }
}
