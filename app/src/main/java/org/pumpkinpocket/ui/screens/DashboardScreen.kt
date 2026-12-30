package org.pumpkinpocket.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.pumpkinpocket.core.DashboardUiState
import org.pumpkinpocket.core.PumpkinSettings
import org.pumpkinpocket.core.ServerRunState
import org.pumpkinpocket.core.ThermalState
import org.pumpkinpocket.ui.theme.CardDark
import org.pumpkinpocket.ui.theme.PumpkinAmber
import org.pumpkinpocket.ui.theme.PumpkinOrange
import org.pumpkinpocket.ui.theme.StatusGreen
import org.pumpkinpocket.ui.theme.StatusRed
import org.pumpkinpocket.ui.theme.TextSecondary

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    state: DashboardUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onSaveWorld: () -> Unit,
    onApplyPreset: () -> Unit,
    onBroadcast: (String) -> Unit,
    onQuickCommand: (String) -> Unit,
    onCopyText: (String, String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onPlayitAction: (String) -> Unit,
    onOwnerAction: (name: String, approve: Boolean, banIp: Boolean) -> Unit,
    onPregenAction: (
        action: String,
        dimension: String,
        centerX: Int,
        centerZ: Int,
        radius: Int,
        rate: Int,
        autoPauseTemp: Boolean,
        autoPausePlayers: Boolean
    ) -> Unit,
    onSaveSettings: (PumpkinSettings) -> Unit,
    onRequestBatteryOpt: () -> Unit,
    onOpenLiveWebUi: () -> Unit,
    onOpenWizard: () -> Unit
) {
    var broadcast by remember { mutableStateOf("") }

    // World Pre-Generator local controls (synced with persisted settings)
    var pgDim by remember { mutableStateOf(state.settings.pregenDimension) }
    var pgCenterX by remember { mutableStateOf(state.settings.pregenCenterX.toString()) }
    var pgCenterZ by remember { mutableStateOf(state.settings.pregenCenterZ.toString()) }
    var pgRadiusText by remember { mutableStateOf(state.settings.pregenRadius.toString()) }
    var pgRate by remember { mutableIntStateOf(state.settings.pregenRateChunksPerSec.coerceIn(2, 60)) }
    var pgPauseTemp by remember { mutableStateOf(state.settings.pregenAutoPauseTempEnabled) }
    var pgPausePlayers by remember { mutableStateOf(state.settings.pregenAutoPausePlayers) }

    LaunchedEffect(state.settings.pregenDimension, state.settings.pregenRadius, state.settings.pregenRateChunksPerSec) {
        pgDim = state.settings.pregenDimension
        pgRadiusText = state.settings.pregenRadius.toString()
        pgRate = state.settings.pregenRateChunksPerSec.coerceIn(2, 60)
    }

    val running = state.runState == ServerRunState.RUNNING || state.runState == ServerRunState.STARTING
    val statusColor = when (state.runState) {
        ServerRunState.RUNNING -> StatusGreen
        ServerRunState.STARTING, ServerRunState.STOPPING, ServerRunState.SLEEPING -> PumpkinAmber
        ServerRunState.CRASHED -> StatusRed
        ServerRunState.STOPPED -> TextSecondary
    }
    val effectiveRadius = (pgRadiusText.toIntOrNull() ?: 1000).coerceIn(128, 8000)
    val effectiveCx = pgCenterX.toIntOrNull() ?: 0
    val effectiveCz = pgCenterZ.toIntOrNull() ?: 0

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // --- Header & Power Controls ---
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(statusColor))
                            Text("Freedom Server v0.3.4", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        }
                        Text(
                            "${state.runState.name} • ${state.binarySource} • ${state.deviceAbi}",
                            color = TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onOpenLiveWebUi) {
                            Icon(Icons.Default.OpenInBrowser, contentDescription = "Live Web UI", tint = StatusGreen)
                        }
                        IconButton(onClick = onOpenWizard) {
                            Icon(Icons.Default.Tune, contentDescription = "Setup Wizard", tint = PumpkinAmber)
                        }
                    }
                }

                if (!state.engineAvailable) {
                    Text(
                        "Warning: libpumpkin.so missing for ${state.deviceAbi}.",
                        color = StatusRed,
                        fontSize = 12.sp
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    if (!running) {
                        Button(
                            onClick = onStart,
                            modifier = Modifier.weight(1f),
                            enabled = state.engineAvailable,
                            colors = ButtonDefaults.buttonColors(containerColor = PumpkinOrange)
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(Modifier.size(4.dp))
                            Text("Start")
                        }
                    } else {
                        Button(
                            onClick = onStop,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = StatusRed)
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null)
                            Spacer(Modifier.size(4.dp))
                            Text("Stop")
                        }
                    }
                    OutlinedButton(onClick = onRestart, modifier = Modifier.weight(0.75f)) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("Restart")
                    }
                    OutlinedButton(onClick = onSaveWorld) {
                        Icon(Icons.Default.Save, contentDescription = "Save", modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        // --- Owner Account 1-Tap Approval Banner ---
        if (state.pendingOwners.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF2B2114)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.Security, contentDescription = null, tint = PumpkinAmber)
                        Text("Owner Login Approval Needed", fontWeight = FontWeight.Bold, color = PumpkinAmber)
                    }
                    state.pendingOwners.forEach { req ->
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("${req.username} tried to join from ${req.ip}", fontSize = 13.sp)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(
                                    onClick = { onOwnerAction(req.username, true, false) },
                                    colors = ButtonDefaults.buttonColors(containerColor = StatusGreen)
                                ) { Text("Approve", color = Color.Black) }
                                OutlinedButton(onClick = { onOwnerAction(req.username, false, false) }) {
                                    Text("Deny")
                                }
                                OutlinedButton(onClick = { onOwnerAction(req.username, false, true) }) {
                                    Text("Deny + IP Ban", color = StatusRed)
                                }
                            }
                        }
                    }
                }
            }
        }

        // --- Battery Optimization Whitelist Prompt ---
        if (!state.batteryOptIgnored) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF2A1D1E)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Default.BatteryAlert, contentDescription = null, tint = PumpkinAmber)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Battery Optimization Active", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Text(
                            "Samsung One UI may pause or kill background servers. Whitelist Freedom Server.",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Button(onClick = onRequestBatteryOpt) { Text("Allow", fontSize = 12.sp) }
                }
            }
        }

        // --- Playit.gg Dual Free Tunnels ---
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Playit.gg Public Cross-Play", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(
                        state.playit.status,
                        color = if (state.playit.running) StatusGreen else TextSecondary,
                        fontSize = 12.sp
                    )
                }

                AddressRow(
                    label = "Java (TCP → :${state.settings.javaPort})",
                    value = state.playit.javaPublicAddress.ifBlank { "Waiting for tunnel..." },
                    copyEnabled = state.playit.javaPublicAddress.isNotBlank(),
                    onCopy = { onCopyText("Java Address", state.playit.javaPublicAddress) }
                )
                AddressRow(
                    label = "Bedrock NetherNet (→ :${state.settings.bedrockPort})",
                    value = state.playit.bedrockPublicAddress.ifBlank { "Waiting for tunnel..." },
                    copyEnabled = state.playit.bedrockPublicAddress.isNotBlank(),
                    onCopy = { onCopyText("Bedrock Address", state.playit.bedrockPublicAddress) }
                )
                Text(
                    if (state.settings.multiversionEnabled) {
                        "Java: 1.7.2 – 26.4.1 (Native Multi-Version ON)  •  Bedrock: 1.26.70 (NetherNet)"
                    } else {
                        "Java: 26.4.1 only (Multi-Version OFF)  •  Bedrock: 1.26.70 (NetherNet)"
                    },
                    color = TextSecondary,
                    fontSize = 11.sp
                )
                AddressRow(
                    label = "Public IP / LAN Web Panel",
                    value = "${state.playit.publicIp.ifBlank { "—" }}  •  http://${state.lanIp}:${state.settings.remoteWebPort}",
                    copyEnabled = state.lanIp.isNotBlank(),
                    onCopy = { onCopyText("Web Panel URL", "http://${state.lanIp}:${state.settings.remoteWebPort}") }
                )

                if (state.playit.claimUrl.isNotBlank()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { onOpenUrl(state.playit.claimUrl) },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = PumpkinOrange)
                        ) {
                            Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Claim Playit Agent (1-Tap)")
                        }
                        IconButton(onClick = { onCopyText("Claim URL", state.playit.claimUrl) }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "Copy Claim URL")
                        }
                    }
                }

                // Compact wrapping button row so Reset Claim never clips on 1080px screens.
                val btnPad = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedButton(onClick = { onPlayitAction("start") }, contentPadding = btnPad) { Text("Start", fontSize = 12.sp) }
                    OutlinedButton(onClick = { onPlayitAction("stop") }, contentPadding = btnPad) { Text("Stop", fontSize = 12.sp) }
                    OutlinedButton(onClick = { onPlayitAction("refresh") }, contentPadding = btnPad) { Text("Claim URL", fontSize = 12.sp) }
                    OutlinedButton(onClick = { onPlayitAction("reset") }, contentPadding = btnPad) { Text("Reset Claim", fontSize = 12.sp) }
                }
            }
        }

        // --- Live Telemetry ---
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Live Telemetry", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    val isAuto = state.settings.perfMode == "auto"
                    Text(
                        if (isAuto) "AUTO-SCALE" else "FIXED",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isAuto) Color.Black else Color.White,
                        modifier = Modifier
                            .background(if (isAuto) StatusGreen else Color(0xFF2D3342), RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricBox("TPS", String.format("%.1f", state.tps), if (state.tps >= 18f) StatusGreen else PumpkinAmber, Modifier.weight(1f))
                    MetricBox("MSPT", String.format("%.1f ms", state.mspt), if (state.mspt <= 50f) StatusGreen else StatusRed, Modifier.weight(1f))
                    MetricBox("Players", "${state.onlinePlayers}/${state.settings.maxPlayers}", Color.White, Modifier.weight(1f))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricBox("Server RSS", "${state.serverRssMb} MB", Color.White, Modifier.weight(1f))
                    MetricBox("MemAvail", "${state.ramAvailableMb} MB", if (state.ramAvailableMb >= 400) StatusGreen else StatusRed, Modifier.weight(1f))
                    val tColor = when (state.thermalState) {
                        ThermalState.NOMINAL -> StatusGreen
                        ThermalState.MODERATE -> PumpkinAmber
                        ThermalState.SEVERE, ThermalState.CRITICAL -> StatusRed
                    }
                    MetricBox("Temp / CPU", "${state.batteryTempC.toInt()}°C • ${state.cpuLoadPercent.toInt()}%", tColor, Modifier.weight(1f))
                }
                Text(
                    "Effective: view=${state.effectiveViewDistance}, sim=${state.effectiveSimulationDistance}, mobCap=${state.effectiveMobCap} • " +
                        "EAR=${if (state.settings.earEnabled) "${state.settings.earActivationRange}m" else "OFF"} • " +
                        "Anti-Xray=${if (state.settings.antiXrayEnabled) "ON" else "OFF"} • " +
                        "Events=${if (state.settings.eventsEnabled) "ON" else "OFF"}",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }
        }

        // --- Dedicated In-App World Pre-Generator ---
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("World Pre-Generator", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(
                        when {
                            state.pregen.paused -> if (state.pregen.pauseReason.isNotBlank()) "Paused (${state.pregen.pauseReason})" else "Paused"
                            state.pregen.running -> String.format("%.1f%%", state.pregen.percent)
                            state.pregen.canResume -> "Resumable (${String.format("%.1f%%", state.pregen.percent)})"
                            else -> "Idle"
                        },
                        color = if (state.pregen.running || state.pregen.canResume) PumpkinAmber else TextSecondary,
                        fontSize = 11.sp
                    )
                }

                // Dimension selector
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("overworld" to "Overworld", "nether" to "Nether", "end" to "End").forEach { (key, label) ->
                        FilterChip(
                            selected = pgDim == key,
                            onClick = { pgDim = key },
                            label = { Text(label, fontSize = 11.sp) }
                        )
                    }
                }

                // Center X/Z & custom radius
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = pgCenterX,
                        onValueChange = { pgCenterX = it.filter { ch -> ch.isDigit() || ch == '-' } },
                        label = { Text("Center X", fontSize = 11.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = pgCenterZ,
                        onValueChange = { pgCenterZ = it.filter { ch -> ch.isDigit() || ch == '-' } },
                        label = { Text("Center Z", fontSize = 11.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = pgRadiusText,
                        onValueChange = { pgRadiusText = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Radius", fontSize = 11.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }

                // Radius presets
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(500, 1000, 1500, 2000).forEach { rPreset ->
                        FilterChip(
                            selected = effectiveRadius == rPreset,
                            onClick = { pgRadiusText = rPreset.toString() },
                            label = { Text("±$rPreset", fontSize = 11.sp) }
                        )
                    }
                }

                Text("Chunk Rate Limit: $pgRate chunks/sec (lower = cooler phone)", fontSize = 12.sp, color = TextSecondary)
                Slider(
                    value = pgRate.toFloat(),
                    onValueChange = { pgRate = it.toInt() },
                    onValueChangeFinished = {
                        if (state.pregen.running) {
                            onPregenAction("rate", pgDim, effectiveCx, effectiveCz, effectiveRadius, pgRate, pgPauseTemp, pgPausePlayers)
                        }
                    },
                    valueRange = 2f..60f
                )

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-pause > 42°C (resume ≤ 39°C)", fontSize = 12.sp)
                    Switch(checked = pgPauseTemp, onCheckedChange = { pgPauseTemp = it })
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-pause when players join", fontSize = 12.sp)
                    Switch(checked = pgPausePlayers, onCheckedChange = { pgPausePlayers = it })
                }

                LinearProgressIndicator(
                    progress = { (state.pregen.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                    color = PumpkinOrange,
                    trackColor = Color(0xFF2B2F3C)
                )
                val etaText = if (state.pregen.etaSecs > 0) {
                    val m = state.pregen.etaSecs / 60
                    val s = state.pregen.etaSecs % 60
                    "${m}m ${s}s"
                } else "—"
                Text(
                    "${state.pregen.doneChunks} / ${state.pregen.totalChunks} chunks • " +
                        "${String.format("%.1f", state.pregen.chunksPerSec)} ch/s • ETA $etaText • " +
                        "World ${String.format("%.1f", state.pregen.worldSizeMb)} MB",
                    color = TextSecondary,
                    fontSize = 11.sp
                )

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        enabled = state.runState == ServerRunState.RUNNING && !state.pregen.running,
                        onClick = {
                            onSaveSettings(
                                state.settings.copy(
                                    pregenDimension = pgDim,
                                    pregenCenterX = effectiveCx,
                                    pregenCenterZ = effectiveCz,
                                    pregenRadius = effectiveRadius,
                                    pregenRateChunksPerSec = pgRate,
                                    pregenAutoPauseTempEnabled = pgPauseTemp,
                                    pregenAutoPausePlayers = pgPausePlayers
                                )
                            )
                            onPregenAction("start", pgDim, effectiveCx, effectiveCz, effectiveRadius, pgRate, pgPauseTemp, pgPausePlayers)
                        }
                    ) { Text("Start") }

                    if (state.pregen.running && !state.pregen.paused) {
                        OutlinedButton(onClick = {
                            onPregenAction("pause", pgDim, effectiveCx, effectiveCz, effectiveRadius, pgRate, pgPauseTemp, pgPausePlayers)
                        }) { Text("Pause") }
                    }
                    if ((state.pregen.running && state.pregen.paused) || (!state.pregen.running && state.pregen.canResume)) {
                        OutlinedButton(
                            enabled = state.runState == ServerRunState.RUNNING,
                            onClick = {
                                onPregenAction("resume", pgDim, effectiveCx, effectiveCz, effectiveRadius, pgRate, pgPauseTemp, pgPausePlayers)
                            }
                        ) { Text("Resume") }
                    }
                    if (state.pregen.running || state.pregen.canResume) {
                        OutlinedButton(onClick = {
                            onPregenAction("stop", pgDim, effectiveCx, effectiveCz, effectiveRadius, pgRate, pgPauseTemp, pgPausePlayers)
                        }) { Text("Stop") }
                    }
                }
            }
        }

        // --- Quick Actions & Broadcast ---
        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Quick Controls", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = onApplyPreset) { Text("SDM450 Preset") }
                    OutlinedButton(onClick = { onQuickCommand("time set day") }) { Text("Day") }
                    OutlinedButton(onClick = { onQuickCommand("time set night") }) { Text("Night") }
                    OutlinedButton(onClick = { onQuickCommand("weather clear") }) { Text("Clear Weather") }
                    OutlinedButton(onClick = { onQuickCommand("save-all") }) { Text("Save World") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = broadcast,
                        onValueChange = { broadcast = it },
                        placeholder = { Text("Broadcast message to server...") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = {
                        if (broadcast.isNotBlank()) {
                            onBroadcast(broadcast.trim())
                            broadcast = ""
                        }
                    }) { Text("Say") }
                }
                if (state.events.any { it.active }) {
                    val activeNames = state.events.filter { it.active }.joinToString { it.name }
                    Text("Active Events: $activeNames", color = StatusGreen, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun AddressRow(
    label: String,
    value: String,
    copyEnabled: Boolean,
    onCopy: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF14161E), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = TextSecondary, fontSize = 11.sp)
            Text(value, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
        IconButton(onClick = onCopy, enabled = copyEnabled) {
            Icon(Icons.Default.ContentCopy, contentDescription = "Copy $label", modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun MetricBox(
    label: String,
    value: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(Color(0xFF14161E), RoundedCornerShape(10.dp))
            .padding(10.dp)
    ) {
        Text(label, color = TextSecondary, fontSize = 10.sp)
        Text(value, color = color, fontWeight = FontWeight.Bold, fontSize = 15.sp)
    }
}
