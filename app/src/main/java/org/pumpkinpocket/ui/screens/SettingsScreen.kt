package org.pumpkinpocket.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.pumpkinpocket.core.DashboardUiState
import org.pumpkinpocket.core.PumpkinSettings
import org.pumpkinpocket.ui.theme.CardDark
import org.pumpkinpocket.ui.theme.PumpkinAmber
import org.pumpkinpocket.ui.theme.StatusGreen
import org.pumpkinpocket.ui.theme.TextSecondary

@Composable
fun SettingsScreen(
    state: DashboardUiState,
    onSave: (PumpkinSettings) -> Unit,
    onUpdateWebPin: (String) -> String,
    onRegeneratePin: () -> String,
    onApplyPreset: () -> Unit,
    onCopyText: (String, String) -> Unit,
    onLoadRawToml: () -> String,
    onSaveRawToml: (String) -> Unit
) {
    var draft by remember { mutableStateOf(state.settings) }
    var newPinInput by remember { mutableStateOf("") }
    var pinFeedback by remember { mutableStateOf("") }
    var showRawEditor by remember { mutableStateOf(false) }
    var rawToml by remember { mutableStateOf("") }
    var savedBanner by remember { mutableStateOf(false) }

    LaunchedEffect(state.settings) {
        draft = state.settings
    }

    if (showRawEditor) {
        AlertDialog(
            onDismissRequest = { showRawEditor = false },
            title = { Text("Raw pumpkin.toml") },
            text = {
                OutlinedTextField(
                    value = rawToml,
                    onValueChange = { rawToml = it },
                    modifier = Modifier.fillMaxWidth().height(320.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                )
            },
            confirmButton = {
                Button(onClick = {
                    onSaveRawToml(rawToml)
                    showRawEditor = false
                }) { Text("Save TOML") }
            },
            dismissButton = {
                TextButton(onClick = { showRawEditor = false }) { Text("Cancel") }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // --- Server Identity & World ---
        SectionCard("Identity & World (v0.3.4)") {
            OutlinedTextField(
                value = draft.motd,
                onValueChange = { draft = draft.copy(motd = it) },
                label = { Text("MOTD") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = draft.worldName,
                    onValueChange = { draft = draft.copy(worldName = it) },
                    label = { Text("World Folder") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = draft.worldSeed,
                    onValueChange = { draft = draft.copy(worldSeed = it) },
                    label = { Text("Seed (opt)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }
            Text("Default Gamemode", fontSize = 12.sp, color = TextSecondary)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Survival", "Creative", "Adventure").forEach { gm ->
                    FilterChip(
                        selected = draft.gameMode.equals(gm, ignoreCase = true),
                        onClick = { draft = draft.copy(gameMode = gm) },
                        label = { Text(gm, fontSize = 12.sp) }
                    )
                }
            }
            Text("Difficulty", fontSize = 12.sp, color = TextSecondary)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Peaceful", "Easy", "Normal", "Hard").forEach { diff ->
                    FilterChip(
                        selected = draft.difficulty.equals(diff, ignoreCase = true),
                        onClick = { draft = draft.copy(difficulty = diff) },
                        label = { Text(diff, fontSize = 11.sp) }
                    )
                }
            }
            SettingSwitch("PvP Enabled", draft.pvpEnabled) { draft = draft.copy(pvpEnabled = it) }
            SettingSwitch("Allow Nether", draft.allowNether) { draft = draft.copy(allowNether = it) }
            SettingSwitch("Allow End", draft.allowEnd) { draft = draft.copy(allowEnd = it) }
            SettingSwitch("Hardcore Mode", draft.hardcore) { draft = draft.copy(hardcore = it) }
            SettingSwitch("Force Gamemode on Join", draft.forceGameMode) { draft = draft.copy(forceGameMode = it) }
        }

        // --- Cracked & Account Security ---
        SectionCard("Cracked Access & Owner Security") {
            SettingSwitch("Java Online Mode (off = cracked)", draft.javaOnlineMode) { draft = draft.copy(javaOnlineMode = it) }
            SettingSwitch("Bedrock Cross-Play Enabled", draft.bedrockEnabled) { draft = draft.copy(bedrockEnabled = it) }
            SettingSwitch("Bedrock Online Mode (off = cracked)", draft.bedrockOnlineMode) { draft = draft.copy(bedrockOnlineMode = it) }
            SettingSwitch("Whitelist Enabled", draft.whitelistEnabled) { draft = draft.copy(whitelistEnabled = it) }
            OutlinedTextField(
                value = draft.ownerUsernames,
                onValueChange = { draft = draft.copy(ownerUsernames = it) },
                label = { Text("Protected Owner Username(s)") },
                supportingText = { Text("Comma-separated, e.g. DON_GAMER") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            SettingSwitch("Owner LAN-Only Login", draft.ownerLanOnly) { draft = draft.copy(ownerLanOnly = it) }
            SettingSwitch("Owner 1-Tap App Approval", draft.ownerRequireApproval) { draft = draft.copy(ownerRequireApproval = it) }
            SettingSwitch("Block Creative for Owner", draft.ownerBlockCreative) { draft = draft.copy(ownerBlockCreative = it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("PIN Max Fails", draft.pinMaxFailures, Modifier.weight(1f)) {
                    draft = draft.copy(pinMaxFailures = it.coerceIn(1, 20))
                }
                NumberField("PIN Ban (sec)", draft.pinTempBanSecs, Modifier.weight(1f)) {
                    draft = draft.copy(pinTempBanSecs = it.coerceIn(30, 86400))
                }
            }
        }

        // --- Performance Mode: Manual Fixed Lock vs Auto-Scale ---
        SectionCard("Performance Mode (Zero-Restart Tuning)") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = draft.perfMode != "auto",
                    onClick = { draft = draft.copy(perfMode = "fixed") },
                    label = { Text("Manual Fixed") }
                )
                FilterChip(
                    selected = draft.perfMode == "auto",
                    onClick = { draft = draft.copy(perfMode = "auto") },
                    label = { Text("Auto-Scale") }
                )
            }
            Text(
                if (draft.perfMode == "auto") {
                    "Auto-Scale steps down -1 if MSPT>42 / TPS<18.5 for 15s, temp>42°C, or MemAvail<400MB (30s cooldown); steps up +1 after 75s at MSPT<28 & temp<38°C."
                } else {
                    "Manual Fixed strictly locks view distance, simulation distance, mob cap, and EAR with zero automatic changes."
                },
                color = TextSecondary,
                fontSize = 11.sp
            )
            OutlinedButton(onClick = onApplyPreset) { Text("Apply Recommended SDM450 Preset (6 / 4)") }
            Text("View Distance: ${draft.viewDistance} chunks (default 6)")
            Slider(
                value = draft.viewDistance.toFloat(),
                onValueChange = { draft = draft.copy(viewDistance = it.toInt()) },
                valueRange = 4f..16f,
                steps = 11
            )
            Text("Simulation Distance: ${draft.simulationDistance} chunks (default 4)")
            Slider(
                value = draft.simulationDistance.toFloat(),
                onValueChange = { draft = draft.copy(simulationDistance = it.toInt()) },
                valueRange = 2f..10f,
                steps = 7
            )
            if (draft.perfMode == "auto") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    NumberField("Min View", draft.autoMinViewDistance, Modifier.weight(1f)) {
                        draft = draft.copy(autoMinViewDistance = it.coerceIn(4, 10))
                    }
                    NumberField("Max View", draft.autoMaxViewDistance, Modifier.weight(1f)) {
                        draft = draft.copy(autoMaxViewDistance = it.coerceIn(4, 12))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    NumberField("Min Sim", draft.autoMinSimulationDistance, Modifier.weight(1f)) {
                        draft = draft.copy(autoMinSimulationDistance = it.coerceIn(2, 6))
                    }
                    NumberField("Max Sim", draft.autoMaxSimulationDistance, Modifier.weight(1f)) {
                        draft = draft.copy(autoMaxSimulationDistance = it.coerceIn(2, 8))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    NumberField("Min Mob Cap", draft.autoMinMobCap, Modifier.weight(1f)) {
                        draft = draft.copy(autoMinMobCap = it.coerceIn(2, 40))
                    }
                    NumberField("Max Mob Cap", draft.autoMaxMobCap, Modifier.weight(1f)) {
                        draft = draft.copy(autoMaxMobCap = it.coerceIn(4, 60))
                    }
                }
            }
            SettingSwitch("Entity Activation Range (EAR)", draft.earEnabled) { draft = draft.copy(earEnabled = it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("EAR Range (m)", draft.earActivationRange, Modifier.weight(1f)) {
                    draft = draft.copy(earActivationRange = it.coerceIn(8, 128))
                }
                NumberField("Max Players", draft.maxPlayers, Modifier.weight(1f)) {
                    draft = draft.copy(maxPlayers = it.coerceIn(1, 200))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("Mob Cap / Player", draft.mobCapPerPlayer, Modifier.weight(1f)) {
                    draft = draft.copy(mobCapPerPlayer = it.coerceIn(1, 100))
                }
                NumberField("Global Entity Cap", draft.globalEntityCap, Modifier.weight(1f)) {
                    draft = draft.copy(globalEntityCap = it.coerceIn(20, 2000))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("World Border (±)", draft.worldBorderRadius, Modifier.weight(1f)) {
                    draft = draft.copy(worldBorderRadius = it.coerceIn(100, 30000000))
                }
                NumberField("Pre-gen Radius (±)", draft.pregenRadius, Modifier.weight(1f)) {
                    draft = draft.copy(pregenRadius = it.coerceIn(128, 8000))
                }
            }
            Text("Chunk Format", fontSize = 12.sp, color = TextSecondary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("pump", "anvil").forEach { fmt ->
                    FilterChip(
                        selected = draft.chunkFormat == fmt,
                        onClick = { draft = draft.copy(chunkFormat = fmt) },
                        label = { Text(fmt) }
                    )
                }
            }
        }

        // --- Agent Studio AI Endpoint ---
        SectionCard("Agent Studio AI Endpoint") {
            Text(
                "Optional direct AI endpoint for in-app custom Rhai feature generation (OpenAI-compatible / Gemini / local PC LAN agent). ADB CLI push works without this.",
                color = TextSecondary,
                fontSize = 11.sp
            )
            OutlinedTextField(
                value = draft.aiEndpointUrl,
                onValueChange = { draft = draft.copy(aiEndpointUrl = it) },
                label = { Text("Endpoint URL") },
                placeholder = { Text("https://api.openai.com/v1/chat/completions") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = draft.aiModel,
                onValueChange = { draft = draft.copy(aiModel = it) },
                label = { Text("Model Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = draft.aiApiKey,
                onValueChange = { draft = draft.copy(aiApiKey = it) },
                label = { Text("API Key (optional for LAN)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )
        }

        // --- Native Java Multi-Version (ViaBackwards / ViaRewind) ---
        SectionCard("Multi-Version (ViaBackwards / ViaRewind)") {
            SettingSwitch("Native Java Multi-Version (zero JVM/WASM)", draft.multiversionEnabled) {
                draft = draft.copy(multiversionEnabled = it)
            }
            Text(
                "Java clients: 1.7.2 – 26.4.1 (echoes client protocol on ping). Bedrock: 1.26.70 NetherNet (chunk_caching forced OFF for solid terrain with Anti-Xray).",
                color = TextSecondary,
                fontSize = 11.sp
            )
        }

        // --- Rust Anti-Xray & Deep Section Culling ---
        SectionCard("Anti-Xray (Rust Chunk Layer)") {
            SettingSwitch("Anti-Xray & Deep Section Culling", draft.antiXrayEnabled) {
                draft = draft.copy(antiXrayEnabled = it)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("Deep Cull Y", draft.antiXrayCullY, Modifier.weight(1f)) {
                    draft = draft.copy(antiXrayCullY = it.coerceIn(-64, 64))
                }
                NumberField("Surface Y Trigger", draft.antiXraySurfaceY, Modifier.weight(1f)) {
                    draft = draft.copy(antiXraySurfaceY = it.coerceIn(-32, 200))
                }
            }
        }

        // --- Spawn & Lightweight Native SMP Commands ---
        SectionCard("Spawn & Native SMP Commands") {
            SettingSwitch("Random Safe Spawn (spawn_protection forced to 0)", draft.randomSpawnEnabled) {
                draft = draft.copy(randomSpawnEnabled = it, spawnProtection = if (it) 0 else draft.spawnProtection)
            }
            NumberField("Random Spawn Radius (± blocks)", draft.randomSpawnRadius, Modifier.fillMaxWidth()) {
                draft = draft.copy(randomSpawnRadius = it.coerceIn(64, 10000))
            }
            SettingSwitch("Enable /spawn", draft.smpSpawnEnabled) { draft = draft.copy(smpSpawnEnabled = it) }
            SettingSwitch("Enable /sethome & /home", draft.smpHomeEnabled) { draft = draft.copy(smpHomeEnabled = it) }
            SettingSwitch("Enable /tpa & /tpaccept", draft.smpTpaEnabled) { draft = draft.copy(smpTpaEnabled = it) }
            SettingSwitch("Enable /claim & /unclaim", draft.smpClaimEnabled) { draft = draft.copy(smpClaimEnabled = it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("Claim Radius", draft.smpClaimRadius, Modifier.weight(1f)) {
                    draft = draft.copy(smpClaimRadius = it.coerceIn(4, 64))
                }
                NumberField("Chat Cooldown (ms)", draft.smpChatCooldownMs, Modifier.weight(1f)) {
                    draft = draft.copy(smpChatCooldownMs = it.coerceIn(0, 30000))
                }
            }
        }

        // --- Networking, Proxy Protocol v2 & Playit.gg ---
        SectionCard("Networking & Playit.gg") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("Java Port", draft.javaPort, Modifier.weight(1f)) {
                    draft = draft.copy(javaPort = it.coerceIn(1024, 65535))
                }
                NumberField("Bedrock Port", draft.bedrockPort, Modifier.weight(1f)) {
                    draft = draft.copy(bedrockPort = it.coerceIn(1024, 65535))
                }
            }
            SettingSwitch("LAN Broadcast", draft.lanBroadcast) { draft = draft.copy(lanBroadcast = it) }
            SettingSwitch("Proxy Protocol v2 (real client IP)", draft.proxyProtocolV2Enabled) {
                draft = draft.copy(proxyProtocolV2Enabled = it)
            }
            SettingSwitch("Auto-Start Playit.gg Dual Tunnels", draft.playitAutoStart) {
                draft = draft.copy(playitAutoStart = it)
            }
            OutlinedTextField(
                value = draft.bedrockExternalIp,
                onValueChange = { draft = draft.copy(bedrockExternalIp = it) },
                label = { Text("Bedrock NetherNet External IP (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = draft.bedrockStunServers,
                onValueChange = { draft = draft.copy(bedrockStunServers = it) },
                label = { Text("Bedrock STUN Servers") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // --- WASM Plugins Toggle (Disabled on 32-bit armeabi-v7a) ---
        SectionCard("WASM Plugins") {
            if (!state.wasmSupported) {
                Text(
                    "Disabled on 32-bit armeabi-v7a — this build uses Agent Studio (pure-Rust Rhai) & Real-Time Event Runtime instead.",
                    color = PumpkinAmber,
                    fontSize = 12.sp
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Enable WASM Plugins", fontSize = 14.sp)
                Switch(
                    checked = state.wasmSupported && draft.pluginsEnabled,
                    enabled = state.wasmSupported,
                    onCheckedChange = { draft = draft.copy(pluginsEnabled = it) }
                )
            }
        }

        // --- Power, Backups & Secure Web Panel ---
        SectionCard("Power, Backups & LAN Web Panel") {
            SettingSwitch("Auto-Sleep (releases WakeLock when idle)", draft.autoSleepEnabled) {
                draft = draft.copy(autoSleepEnabled = it)
            }
            NumberField("Auto-Sleep Idle Minutes", draft.autoSleepIdleMinutes, Modifier.fillMaxWidth()) {
                draft = draft.copy(autoSleepIdleMinutes = it.coerceIn(1, 120))
            }
            SettingSwitch("Crash Auto-Restart (with backoff)", draft.crashAutoRestart) {
                draft = draft.copy(crashAutoRestart = it)
            }
            SettingSwitch("Auto-Start on Boot", draft.autoStartOnBoot) {
                draft = draft.copy(autoStartOnBoot = it)
            }
            SettingSwitch("Scheduled Auto-Backup", draft.autoBackupEnabled) {
                draft = draft.copy(autoBackupEnabled = it)
            }
            NumberField("Backup Interval (hours)", draft.autoBackupIntervalHours, Modifier.fillMaxWidth()) {
                draft = draft.copy(autoBackupIntervalHours = it.coerceIn(1, 168))
            }
            if (state.isRooted) {
                SettingSwitch("Root Performance Boost", draft.rootBoostEnabled) {
                    draft = draft.copy(rootBoostEnabled = it)
                }
            }

            Spacer(Modifier.height(6.dp))
            SettingSwitch("LAN Web Panel (private subnets only)", draft.remoteWebEnabled) {
                draft = draft.copy(remoteWebEnabled = it)
            }
            NumberField("Web Panel Port", draft.remoteWebPort, Modifier.fillMaxWidth()) {
                draft = draft.copy(remoteWebPort = it.coerceIn(1024, 65535))
            }
            Text(
                "Stored securely as salted PBKDF2-HMAC-SHA256 hash. Missing PIN returns HTTP 401.",
                color = TextSecondary,
                fontSize = 11.sp
            )
            if (state.settings.sessionWebPinDisplay.isNotBlank()) {
                Text(
                    "Active session PIN: ${state.settings.sessionWebPinDisplay}",
                    color = StatusGreen,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = newPinInput,
                    onValueChange = { newPinInput = it },
                    placeholder = { Text("New Web PIN / password") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(onClick = {
                    val v = onUpdateWebPin(newPinInput)
                    pinFeedback = "Updated Web PIN/password"
                    newPinInput = ""
                    onCopyText("Web PIN", v)
                }) { Text("Set") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val v = onRegeneratePin()
                    pinFeedback = "Generated new 4-digit PIN: $v"
                }) { Text("Regenerate 4-Digit PIN") }
            }
            if (pinFeedback.isNotBlank()) {
                Text(pinFeedback, color = StatusGreen, fontSize = 12.sp)
            }
        }

        // --- Role-specific section ---
        if (org.pumpkinpocket.core.AppRole.isNode) {
            // Node: neutral device identity only. No hub/tunnel/secret details anywhere.
            SectionCard("This Device") {
                OutlinedTextField(
                    value = draft.clusterNodeId,
                    onValueChange = { draft = draft.copy(clusterNodeId = it) },
                    label = { Text("Device ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = draft.clusterNodeName,
                    onValueChange = { draft = draft.copy(clusterNodeName = it) },
                    label = { Text("Device Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        } else {
            SectionCard("Secure Tunnel to Main Server") {
                SettingSwitch("Tunnel Enabled", draft.clusterEnabled) {
                    draft = draft.copy(clusterEnabled = it)
                }
                Text(
                    "This phone is the main hub. Expose its :7777 port with a Playit TCP tunnel so nodes can dial in, and expose :8088 with a second Playit TCP tunnel for the remote web panel. The tunnel secret is baked into node APKs at build time.",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
                OutlinedTextField(
                    value = draft.clusterSecret,
                    onValueChange = { draft = draft.copy(clusterSecret = it) },
                    label = { Text("Tunnel Secret (same on main + all nodes)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(onClick = { onCopyText("Tunnel Secret", draft.clusterSecret) }) {
                    Text("Copy Tunnel Secret")
                }
                if (state.hubAdminPassword.isNotBlank()) {
                    Text("Hub Admin Password: ${state.hubAdminPassword}", color = TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    OutlinedButton(onClick = { onCopyText("Admin Password", state.hubAdminPassword) }) {
                        Text("Copy Admin Password")
                    }
                }
                if (state.hubHandshakeSecret.isNotBlank()) {
                    Text("Launcher Handshake Secret: ${state.hubHandshakeSecret}", color = TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    OutlinedButton(onClick = { onCopyText("Handshake Secret", state.hubHandshakeSecret) }) {
                        Text("Copy Handshake Secret")
                    }
                }
                Text(
                    "Manage and rotate these credentials in the web panel (Nodes tab -> Hub Credentials).",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }
        }

        // --- ADB Agent Bridge & Raw Config ---
        SectionCard("ADB Agent Bridge & Raw TOML") {
            Text(
                "Loopback Bridge: 127.0.0.1:${draft.managementPort} (adb forward tcp:${draft.managementPort} tcp:${draft.managementPort})",
                color = TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    onCopyText("Agent Token", state.settings.managementSecret)
                }) { Text("Copy Agent Token") }
                OutlinedButton(onClick = {
                    rawToml = onLoadRawToml()
                    showRawEditor = true
                }) { Text("Edit pumpkin.toml") }
            }
        }

        Button(
            onClick = {
                onSave(draft)
                savedBanner = true
            },
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            Text("Save All Settings", fontWeight = FontWeight.Bold)
        }
        if (savedBanner) {
            Text("Settings saved to pumpkin.toml & pumpkinpocket.json.", color = StatusGreen, fontSize = 12.sp)
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            content()
        }
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(end = 8.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun NumberField(
    label: String,
    value: Int,
    modifier: Modifier = Modifier,
    onValue: (Int) -> Unit
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            val clean = raw.filter { it.isDigit() || it == '-' }
            text = clean
            clean.toIntOrNull()?.let(onValue)
        },
        label = { Text(label, fontSize = 11.sp) },
        singleLine = true,
        modifier = modifier
    )
}
