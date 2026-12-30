package org.pumpkinpocket.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.pumpkinpocket.core.DashboardUiState
import org.pumpkinpocket.ui.theme.CardDark
import org.pumpkinpocket.ui.theme.PumpkinAmber
import org.pumpkinpocket.ui.theme.StatusGreen
import org.pumpkinpocket.ui.theme.StatusRed
import org.pumpkinpocket.ui.theme.TextSecondary

@Composable
fun PlayersScreen(
    state: DashboardUiState,
    onModerate: (action: String, target: String, reason: String) -> Unit,
    onOwnerAction: (name: String, approve: Boolean, banIp: Boolean) -> Unit,
    onRawCommand: (String) -> Unit
) {
    var targetName by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    var whisperText by remember { mutableStateOf("") }
    val isLoopback = targetName.trim() == "127.0.0.1" || targetName.trim() == "::1"

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state.pendingOwners.isNotEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2B2114)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Pending Owner Approvals", fontWeight = FontWeight.Bold, color = PumpkinAmber)
                        state.pendingOwners.forEach { req ->
                            Text("${req.username} • ${req.ip}", fontSize = 13.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { onOwnerAction(req.username, true, false) },
                                    colors = ButtonDefaults.buttonColors(containerColor = StatusGreen)
                                ) { Text("Approve", color = Color.Black) }
                                OutlinedButton(onClick = { onOwnerAction(req.username, false, false) }) { Text("Deny") }
                                OutlinedButton(onClick = { onOwnerAction(req.username, false, true) }) {
                                    Text("Ban IP", color = StatusRed)
                                }
                            }
                        }
                    }
                }
            }
        }

        // --- Manual Moderation Bar ---
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Player & Security Actions", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    OutlinedTextField(
                        value = targetName,
                        onValueChange = { targetName = it },
                        label = { Text("Username or Real IP") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = reason,
                        onValueChange = { reason = it },
                        label = { Text("Reason (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (isLoopback) {
                        Text(
                            "Safety guard: 127.0.0.1 and ::1 can never be IP-banned.",
                            color = StatusRed,
                            fontSize = 12.sp
                        )
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = { onModerate("kick", targetName, reason) }) { Text("Kick") }
                        OutlinedButton(onClick = { onModerate("ban", targetName, reason) }) { Text("Ban") }
                        OutlinedButton(
                            onClick = { onModerate("ban_ip", targetName, reason) },
                            enabled = targetName.isNotBlank() && !isLoopback
                        ) { Text("IP Ban", color = if (!isLoopback) StatusRed else TextSecondary) }
                        OutlinedButton(onClick = { onModerate("unban", targetName, reason) }) { Text("Unban") }
                        OutlinedButton(onClick = { onModerate("pin_reset", targetName, "") }) { Text("Reset PIN") }
                        OutlinedButton(onClick = { onModerate("mute", targetName, "") }) { Text("Mute") }
                        OutlinedButton(onClick = { onModerate("unmute", targetName, "") }) { Text("Unmute") }
                        OutlinedButton(onClick = { onModerate("op", targetName, "") }) { Text("OP") }
                        OutlinedButton(onClick = { onModerate("deop", targetName, "") }) { Text("De-OP") }
                        OutlinedButton(onClick = { onModerate("whitelist_add", targetName, "") }) { Text("WL +") }
                        OutlinedButton(onClick = { onModerate("whitelist_remove", targetName, "") }) { Text("WL -") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = whisperText,
                            onValueChange = { whisperText = it },
                            placeholder = { Text("Whisper message...") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = {
                            if (targetName.isNotBlank() && whisperText.isNotBlank()) {
                                onRawCommand("tell ${targetName.trim()} ${whisperText.trim()}")
                                whisperText = ""
                            }
                        }) { Text("PM") }
                    }
                }
            }
        }

        item {
            Text(
                "Online Players (${state.players.size})",
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp
            )
        }

        if (state.players.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "No players online right now.",
                        color = TextSecondary,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            items(state.players, key = { it.name }) { p ->
                val pLoopback = p.ip == "127.0.0.1" || p.ip == "::1"
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(p.name, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                Text(
                                    "${p.edition} • ${p.ip.ifBlank { "IP pending" }}",
                                    color = TextSecondary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (p.frozen) BadgePill("PIN LOCK", StatusRed)
                                else if (p.hasPin) BadgePill("PIN ON", StatusGreen)
                                if (p.muted) BadgePill("MUTED", PumpkinAmber)
                                if (p.isOp) BadgePill("OP", PumpkinAmber)
                            }
                        }

                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(onClick = { onModerate("kick", p.name, "Kicked by host") }) { Text("Kick") }
                            OutlinedButton(onClick = { onModerate("ban", p.name, "Banned by host") }) { Text("Ban") }
                            OutlinedButton(
                                onClick = { onModerate("ban_ip", p.ip.ifBlank { p.name }, "IP banned by host") },
                                enabled = !pLoopback
                            ) { Text("IP Ban", color = if (!pLoopback) StatusRed else TextSecondary) }
                            OutlinedButton(
                                onClick = { onModerate(if (p.muted) "unmute" else "mute", p.name, "") }
                            ) { Text(if (p.muted) "Unmute" else "Mute") }
                            if (p.hasPin || p.frozen) {
                                OutlinedButton(onClick = { onModerate("pin_reset", p.name, "") }) { Text("Reset PIN") }
                            }
                            OutlinedButton(onClick = { onModerate(if (p.isOp) "deop" else "op", p.name, "") }) {
                                Text(if (p.isOp) "De-OP" else "OP")
                            }
                            OutlinedButton(onClick = { onRawCommand("gamemode survival ${p.name}") }) { Text("Survival") }
                            OutlinedButton(onClick = { onRawCommand("tp ${p.name} 0 80 0") }) { Text("TP 0,0") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BadgePill(text: String, color: Color) {
    Text(
        text = text,
        color = color,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .background(color.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}
