package org.pumpkinpocket.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.pumpkinpocket.core.DashboardUiState
import org.pumpkinpocket.core.PumpkinSettings
import org.pumpkinpocket.ui.theme.CardDark
import org.pumpkinpocket.ui.theme.PumpkinOrange
import org.pumpkinpocket.ui.theme.StatusGreen
import org.pumpkinpocket.ui.theme.TextSecondary

@Composable
fun SetupWizardScreen(
    state: DashboardUiState,
    onFinish: (PumpkinSettings, String) -> Unit,
    onCancel: (() -> Unit)? = null
) {
    var step by remember { mutableIntStateOf(0) }
    var draft by remember { mutableStateOf(state.settings) }
    var webPinInput by remember { mutableStateOf(state.settings.sessionWebPinDisplay) }
    var editionMode by remember {
        mutableStateOf(if (state.settings.bedrockEnabled) "crossplay" else "java")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            "PumpkinPocket Setup",
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            "Step ${step + 1} of 4 • Device ABI: ${state.deviceAbi}",
            color = TextSecondary,
            fontSize = 13.sp
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            repeat(4) { i ->
                Box(
                    modifier = Modifier
                        .size(height = 6.dp, width = if (i == step) 32.dp else 14.dp)
                        .clip(CircleShape)
                        .background(if (i <= step) PumpkinOrange else Color(0xFF343846))
                )
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CardDark),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (step) {
                    0 -> {
                        Text("1. Server Name & Editions", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                        OutlinedTextField(
                            value = draft.motd,
                            onValueChange = { draft = draft.copy(motd = it) },
                            label = { Text("Server MOTD") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("Who can join?", color = TextSecondary, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = editionMode == "crossplay",
                                onClick = {
                                    editionMode = "crossplay"
                                    draft = draft.copy(bedrockEnabled = true)
                                },
                                label = { Text("Java + Bedrock") }
                            )
                            FilterChip(
                                selected = editionMode == "java",
                                onClick = {
                                    editionMode = "java"
                                    draft = draft.copy(bedrockEnabled = false)
                                },
                                label = { Text("Java Only") }
                            )
                        }
                        if (!state.wasmSupported) {
                            Text(
                                "Note: On 32-bit ${state.deviceAbi}, WASM plugins are disabled and replaced by the built-in Real-Time Agent Event Runtime.",
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                    }

                    1 -> {
                        Text("2. Cracked Access & Owner Guard", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                        WizardSwitch(
                            title = "Cracked / Offline Access",
                            subtitle = "Keeps online_mode=false with zero forced login friction. Players may optionally use /pin <4-digit>.",
                            checked = !draft.javaOnlineMode,
                            onCheckedChange = { cracked ->
                                draft = draft.copy(
                                    javaOnlineMode = !cracked,
                                    bedrockOnlineMode = !cracked
                                )
                            }
                        )
                        OutlinedTextField(
                            value = draft.ownerUsernames,
                            onValueChange = { draft = draft.copy(ownerUsernames = it) },
                            label = { Text("Protected Owner Username(s)") },
                            supportingText = { Text("Comma-separated (e.g. DON_GAMER)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        WizardSwitch(
                            title = "Require 1-Tap App Approval",
                            subtitle = "External logins using owner name wait for your tap in PumpkinPocket.",
                            checked = draft.ownerRequireApproval,
                            onCheckedChange = { draft = draft.copy(ownerRequireApproval = it) }
                        )
                        WizardSwitch(
                            title = "Block Creative for Owner",
                            subtitle = "Keeps owner account strictly in Survival mode for security.",
                            checked = draft.ownerBlockCreative,
                            onCheckedChange = { draft = draft.copy(ownerBlockCreative = it) }
                        )
                    }

                    2 -> {
                        Text("3. Manual Performance Preset", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                        Text(
                            "No forced auto-throttling. Tune these values manually anytime.",
                            color = TextSecondary,
                            fontSize = 12.sp
                        )
                        Button(
                            onClick = {
                                draft = draft.copy(
                                    viewDistance = 6,
                                    simulationDistance = 4,
                                    earEnabled = true,
                                    earActivationRange = 24,
                                    mobCapPerPlayer = 12,
                                    globalEntityCap = 180,
                                    worldBorderRadius = 2000,
                                    antiXrayEnabled = true
                                )
                            }
                        ) {
                            Text("Apply SDM450 / 3.5 GB Smooth Preset")
                        }
                        Text("View Distance: ${draft.viewDistance} chunks")
                        Slider(
                            value = draft.viewDistance.toFloat(),
                            onValueChange = { draft = draft.copy(viewDistance = it.toInt()) },
                            valueRange = 4f..16f,
                            steps = 11
                        )
                        Text("Simulation Distance: ${draft.simulationDistance} chunks")
                        Slider(
                            value = draft.simulationDistance.toFloat(),
                            onValueChange = { draft = draft.copy(simulationDistance = it.toInt()) },
                            valueRange = 2f..10f,
                            steps = 7
                        )
                        WizardSwitch(
                            title = "Rust Anti-Xray & Deep Culling",
                            subtitle = "Masks buried ores/chests and culls deep underground sections for faster packets.",
                            checked = draft.antiXrayEnabled,
                            onCheckedChange = { draft = draft.copy(antiXrayEnabled = it) }
                        )
                        WizardSwitch(
                            title = "Random Safe Surface Spawn (±1000)",
                            subtitle = "New joins and bedless deaths spawn safely on the surface.",
                            checked = draft.randomSpawnEnabled,
                            onCheckedChange = { draft = draft.copy(randomSpawnEnabled = it) }
                        )
                    }

                    3 -> {
                        Text("4. Public Playit.gg & Web Panel", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                        WizardSwitch(
                            title = "Auto-Start Playit.gg Dual Tunnels",
                            subtitle = "Exposes Java TCP (:${draft.javaPort}) and Bedrock NetherNet (:${draft.bedrockPort}).",
                            checked = draft.playitAutoStart,
                            onCheckedChange = { draft = draft.copy(playitAutoStart = it) }
                        )
                        WizardSwitch(
                            title = "Proxy Protocol v2 (Real Player IP)",
                            subtitle = "Preserves real player IPs behind Playit. Loopback 127.0.0.1 is never bannable.",
                            checked = draft.proxyProtocolV2Enabled,
                            onCheckedChange = { draft = draft.copy(proxyProtocolV2Enabled = it) }
                        )
                        WizardSwitch(
                            title = "LAN Web Panel (:${draft.remoteWebPort})",
                            subtitle = "Restricted to private LAN subnets with salted PBKDF2 password hash.",
                            checked = draft.remoteWebEnabled,
                            onCheckedChange = { draft = draft.copy(remoteWebEnabled = it) }
                        )
                        OutlinedTextField(
                            value = webPinInput,
                            onValueChange = { webPinInput = it },
                            label = { Text("Web Panel Password / PIN (optional)") },
                            supportingText = { Text("Leave blank to keep existing or auto-generate 4-digit PIN.") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            "Tip: After finishing, tap Pre-gen ±1000 Spawn Zone on Home before inviting players.",
                            color = StatusGreen,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (step > 0) {
                OutlinedButton(
                    onClick = { step -= 1 },
                    modifier = Modifier.weight(1f)
                ) { Text("Back") }
            } else if (onCancel != null) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.weight(1f)
                ) { Text("Cancel") }
            }

            Button(
                onClick = {
                    if (step < 3) {
                        step += 1
                    } else {
                        onFinish(draft.copy(setupComplete = true), webPinInput.trim())
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Text(if (step < 3) "Next" else "Finish Setup")
            }
        }
    }
}

@Composable
private fun WizardSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Text(subtitle, color = TextSecondary, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
