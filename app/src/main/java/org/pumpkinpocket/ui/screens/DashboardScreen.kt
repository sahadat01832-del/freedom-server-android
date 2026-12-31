package org.pumpkinpocket.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import org.pumpkinpocket.ui.theme.CardRaised
import org.pumpkinpocket.ui.theme.PumpkinAmber
import org.pumpkinpocket.ui.theme.PumpkinOrange
import org.pumpkinpocket.ui.theme.StatusGreen
import org.pumpkinpocket.ui.theme.StatusRed
import org.pumpkinpocket.ui.theme.TextPrimary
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

    // Smooth TPS bar (cheap single float animation, only visible card recomposes).
    val tpsFraction by animateFloatAsState(
        targetValue = (state.tps / 20f).coerceIn(0f, 1f),
        animationSpec = tween(600),
        label = "tps"
    )

    // LazyColumn keeps off-screen cards out of composition, which removes most
    // jank on low-end phones while telemetry updates every second.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 14.dp, top = 14.dp, end = 14.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "hero") {
            Surface(
                color = CardDark,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(11.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Spacer(Modifier.size(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Freedom Server",
                                color = TextPrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 20.sp
                            )
                            Text(
                                "${state.runState.name} · ${state.deviceAbi} · ${state.binarySource}",
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                        IconButton(onClick = onOpenLiveWebUi) {
                            Icon(
                                Icons.Rounded.OpenInBrowser,
                                contentDescription = "Live Web UI",
                                tint = StatusGreen
                            )
                        }
                        IconButton(onClick = onOpenWizard) {
                            Icon(
                                Icons.Rounded.Tune,
                                contentDescription = "Setup Wizard",
                                tint = PumpkinAmber
                            )
                        }
                    }

                    if (!state.engineAvailable) {
                        Text(
                            "libpumpkin.so is missing for ${state.deviceAbi}.",
                            color = StatusRed,
                            fontSize = 12.sp
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!running) {
                            Button(
                                onClick = onStart,
                                modifier = Modifier.weight(1f).height(48.dp),
                                enabled = state.engineAvailable,
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = PumpkinOrange,
                                    contentColor = Color(0xFF1B0E04)
                                )
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                                Spacer(Modifier.size(4.dp))
                                Text("Start", fontWeight = FontWeight.Bold)
                            }
                        } else {
                            Button(
                                onClick = onStop,
                                modifier = Modifier.weight(1f).height(48.dp),
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = StatusRed)
                            ) {
                                Icon(Icons.Rounded.Stop, contentDescription = null)
                                Spacer(Modifier.size(4.dp))
                                Text("Stop", fontWeight = FontWeight.Bold)
                            }
                        }
                        OutlinedButton(
                            onClick = onRestart,
                            modifier = Modifier.height(48.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(Modifier.size(4.dp))
                            Text("Restart")
                        }
                        OutlinedButton(
                            onClick = onSaveWorld,
                            modifier = Modifier.height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Save,
                                contentDescription = "Save world",
                                modifier = Modifier.size(17.dp)
                            )
                        }
                    }
                }
            }
        }

        item(key = "telemetry") {
            Surface(
                color = CardDark,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Performance",
                            color = TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp
                        )
                        val isAuto = state.settings.perfMode == "auto"
                        Text(
                            if (isAuto) "AUTO-SCALE" else "FIXED",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isAuto) Color(0xFF06251A) else TextSecondary,
                            modifier = Modifier
                                .background(
                                    if (isAuto) StatusGreen else CardRaised,
                                    RoundedCornerShape(6.dp)
                                )
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    LinearProgressIndicator(
                        progress = { tpsFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = if (state.tps >= 18f) StatusGreen else PumpkinAmber,
                        trackColor = CardRaised
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricTile("TPS", String.format("%.1f", state.tps), if (state.tps >= 18f) StatusGreen else PumpkinAmber, Modifier.weight(1f))
                        MetricTile("MSPT", String.format("%.1f ms", state.mspt), if (state.mspt <= 50f) StatusGreen else StatusRed, Modifier.weight(1f))
                        MetricTile("Players", "${state.onlinePlayers}/${state.settings.maxPlayers}", TextPrimary, Modifier.weight(1f))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricTile("RAM", "${state.serverRssMb} / ${state.ramAvailableMb} MB", if (state.ramAvailableMb >= 400) TextPrimary else StatusRed, Modifier.weight(1f))
                        val tColor = when (state.thermalState) {
                            ThermalState.NOMINAL -> StatusGreen
                            ThermalState.MODERATE -> PumpkinAmber
                            ThermalState.SEVERE, ThermalState.CRITICAL -> StatusRed
                        }
                        MetricTile("Temp / CPU", "${state.batteryTempC.toInt()}°C · ${state.cpuLoadPercent.toInt()}%", tColor, Modifier.weight(1f))
                    }
                    Text(
                        "view ${state.effectiveViewDistance} · sim ${state.effectiveSimulationDistance} · mobs ${state.effectiveMobCap} · " +
                            "EAR ${if (state.settings.earEnabled) "${state.settings.earActivationRange}m" else "off"} · " +
                            "X-ray ${if (state.settings.antiXrayEnabled) "on" else "off"}",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }
        }

        if (state.pendingOwners.isNotEmpty()) {
            item(key = "owners") {
                Surface(
                    color = Color(0xFF241A0F),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Rounded.Security, contentDescription = null, tint = PumpkinAmber)
                            Text(
                                "Owner Login Approval",
                                fontWeight = FontWeight.Bold,
                                color = PumpkinAmber,
                                fontSize = 14.sp
                            )
                        }
                        state.pendingOwners.forEach { req ->
                            Text(
                                "${req.username} from ${req.ip}",
                                color = TextPrimary,
                                fontSize = 13.sp
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Button(
                                    onClick = { onOwnerAction(req.username, true, false) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = StatusGreen,
                                        contentColor = Color(0xFF06251A)
                                    )
                                ) { Text("Approve") }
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

        if (!state.batteryOptIgnored) {
            item(key = "battery") {
                Surface(
                    color = Color(0xFF221518),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp).fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Rounded.BatteryAlert, contentDescription = null, tint = PumpkinAmber)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Battery optimization is on",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                color = TextPrimary
                            )
                            Text(
                                "Samsung One UI can pause the server in the background.",
                                color = TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                        Button(
                            onClick = onRequestBatteryOpt,
                            shape = RoundedCornerShape(12.dp)
                        ) { Text("Allow", fontSize = 12.sp) }
                    }
                }
            }
        }

        item(key = "playit") {
            Surface(
                color = CardDark,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Cross-Play Addresses",
                            color = TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp
                        )
                        Text(
                            state.playit.status,
                            color = if (state.playit.running) StatusGreen else TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    AddressRow(
                        label = "Java · TCP ${state.settings.javaPort}",
                        value = state.playit.javaPublicAddress.ifBlank { "Waiting for tunnel..." },
                        copyEnabled = state.playit.javaPublicAddress.isNotBlank(),
                        onCopy = { onCopyText("Java Address", state.playit.javaPublicAddress) }
                    )
                    AddressRow(
                        label = "Bedrock · NetherNet ${state.settings.bedrockPort}",
                        value = state.playit.bedrockPublicAddress.ifBlank { "Waiting for tunnel..." },
                        copyEnabled = state.playit.bedrockPublicAddress.isNotBlank(),
                        onCopy = { onCopyText("Bedrock Address", state.playit.bedrockPublicAddress) }
                    )
                    AddressRow(
                        label = "LAN web panel",
                        value = "http://${state.lanIp}:${state.settings.remoteWebPort}",
                        copyEnabled = state.lanIp.isNotBlank(),
                        onCopy = { onCopyText("Web Panel URL", "http://${state.lanIp}:${state.settings.remoteWebPort}") }
                    )
                    Text(
                        if (state.settings.multiversionEnabled) {
                            "Java 1.7.2 – 26.4.1 · Bedrock 1.26.70"
                        } else {
                            "Java 26.4.1 only · Bedrock 1.26.70"
                        },
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                    if (state.playit.claimUrl.isNotBlank()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Button(
                                onClick = { onOpenUrl(state.playit.claimUrl) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = PumpkinOrange,
                                    contentColor = Color(0xFF1B0E04)
                                )
                            ) {
                                Icon(
                                    Icons.Rounded.OpenInBrowser,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.size(6.dp))
                                Text("Claim Playit Agent")
                            }
                            IconButton(onClick = { onCopyText("Claim URL", state.playit.claimUrl) }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy claim URL")
                            }
                        }
                    }
                    val btnPad = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedButton(onClick = { onPlayitAction("start") }, contentPadding = btnPad, shape = RoundedCornerShape(10.dp)) { Text("Start", fontSize = 12.sp) }
                        OutlinedButton(onClick = { onPlayitAction("stop") }, contentPadding = btnPad, shape = RoundedCornerShape(10.dp)) { Text("Stop", fontSize = 12.sp) }
                        OutlinedButton(onClick = { onPlayitAction("refresh") }, contentPadding = btnPad, shape = RoundedCornerShape(10.dp)) { Text("Claim URL", fontSize = 12.sp) }
                        OutlinedButton(onClick = { onPlayitAction("reset") }, contentPadding = btnPad, shape = RoundedCornerShape(10.dp)) { Text("Reset Claim", fontSize = 12.sp) }
                    }
                }
            }
        }

        item(key = "pregen") {
            Surface(
                color = CardDark,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "World Pre-Generator",
                            color = TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp
                        )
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

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("overworld" to "Overworld", "nether" to "Nether", "end" to "End").forEach { (key, label) ->
                            FilterChip(
                                selected = pgDim == key,
                                onClick = { pgDim = key },
                                label = { Text(label, fontSize = 11.sp) }
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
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

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(500, 1000, 1500, 2000).forEach { rPreset ->
                            FilterChip(
                                selected = effectiveRadius == rPreset,
                                onClick = { pgRadiusText = rPreset.toString() },
                                label = { Text("±$rPreset", fontSize = 11.sp) }
                            )
                        }
                    }

                    Text(
                        "Chunk rate: $pgRate/sec (lower = cooler phone)",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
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

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Pause above 42°C", fontSize = 12.sp, color = TextPrimary)
                        Switch(checked = pgPauseTemp, onCheckedChange = { pgPauseTemp = it })
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Pause when players join", fontSize = 12.sp, color = TextPrimary)
                        Switch(checked = pgPausePlayers, onCheckedChange = { pgPausePlayers = it })
                    }

                    LinearProgressIndicator(
                        progress = { (state.pregen.percent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = PumpkinOrange,
                        trackColor = CardRaised
                    )
                    val etaText = if (state.pregen.etaSecs > 0) {
                        val m = state.pregen.etaSecs / 60
                        val s = state.pregen.etaSecs % 60
                        "${m}m ${s}s"
                    } else "—"
                    Text(
                        "${state.pregen.doneChunks} / ${state.pregen.totalChunks} chunks · " +
                            "${String.format("%.1f", state.pregen.chunksPerSec)} ch/s · ETA $etaText · " +
                            "${String.format("%.1f", state.pregen.worldSizeMb)} MB",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            enabled = state.runState == ServerRunState.RUNNING && !state.pregen.running,
                            shape = RoundedCornerShape(12.dp),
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
                            OutlinedButton(
                                shape = RoundedCornerShape(12.dp),
                                onClick = {
                                    onPregenAction("pause", pgDim, effectiveCx, effectiveCz, effectiveRadius, pgRate, pgPauseTemp, pgPausePlayers)
                                }
                            ) { Text("Pause") }
                        }
                        if ((state.pregen.running && state.pregen.paused) || (!state.pregen.running && state.pregen.canResume)) {
                            OutlinedButton(
                                enabled = state.runState == ServerRunState.RUNNING,
                                shape = RoundedCornerShape(12.dp),
                                onClick = {
                                    onPregenAction("resume", pgDim, effectiveCx, effectiveCz, effectiveRadius, pgRate, pgPauseTemp, pgPausePlayers)
                                }
                            ) { Text("Resume") }
                        }
                        if (state.pregen.running || state.pregen.canResume) {
                            OutlinedButton(
                                shape = RoundedCornerShape(12.dp),
                                onClick = {
                                    onPregenAction("stop", pgDim, effectiveCx, effectiveCz, effectiveRadius, pgRate, pgPauseTemp, pgPausePlayers)
                                }
                            ) { Text("Stop") }
                        }
                    }
                }
            }
        }

        item(key = "quick") {
            Surface(
                color = CardDark,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "Quick Controls",
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = onApplyPreset, shape = RoundedCornerShape(12.dp)) { Text("Safe Preset") }
                        OutlinedButton(onClick = { onQuickCommand("time set day") }, shape = RoundedCornerShape(12.dp)) { Text("Day") }
                        OutlinedButton(onClick = { onQuickCommand("time set night") }, shape = RoundedCornerShape(12.dp)) { Text("Night") }
                        OutlinedButton(onClick = { onQuickCommand("weather clear") }, shape = RoundedCornerShape(12.dp)) { Text("Clear Weather") }
                        OutlinedButton(onClick = { onQuickCommand("save-all") }, shape = RoundedCornerShape(12.dp)) { Text("Save World") }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = broadcast,
                            onValueChange = { broadcast = it },
                            placeholder = { Text("Broadcast message...") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            shape = RoundedCornerShape(12.dp),
                            onClick = {
                                if (broadcast.isNotBlank()) {
                                    onBroadcast(broadcast.trim())
                                    broadcast = ""
                                }
                            }
                        ) { Text("Say") }
                    }
                    if (state.events.any { it.active }) {
                        val activeNames = state.events.filter { it.active }.joinToString { it.name }
                        Text("Active events: $activeNames", color = StatusGreen, fontSize = 12.sp)
                    }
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
            .background(CardRaised, RoundedCornerShape(12.dp))
            .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = TextSecondary, fontSize = 10.sp)
            Text(
                value,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = TextPrimary,
                maxLines = 1
            )
        }
        IconButton(onClick = onCopy, enabled = copyEnabled) {
            Icon(
                Icons.Rounded.ContentCopy,
                contentDescription = "Copy $label",
                modifier = Modifier.size(17.dp),
                tint = TextSecondary
            )
        }
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(CardRaised, RoundedCornerShape(12.dp))
            .padding(horizontal = 11.dp, vertical = 9.dp)
    ) {
        Text(label, color = TextSecondary, fontSize = 10.sp)
        Text(
            value,
            color = color,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            maxLines = 1
        )
    }
}
