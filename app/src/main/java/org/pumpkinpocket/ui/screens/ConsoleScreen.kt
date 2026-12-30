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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.pumpkinpocket.core.DashboardUiState

@Composable
fun ConsoleScreen(
    state: DashboardUiState,
    onSendCommand: (String) -> Unit
) {
    var cmd by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = { onSendCommand("list") }) { Text("list") }
            OutlinedButton(onClick = { onSendCommand("tps") }) { Text("tps") }
            OutlinedButton(onClick = { onSendCommand("plugins") }) { Text("plugins") }
            OutlinedButton(onClick = { onSendCommand("save-all") }) { Text("save-all") }
            OutlinedButton(onClick = { onSendCommand("time set day") }) { Text("day") }
            OutlinedButton(onClick = { onSendCommand("weather clear") }) { Text("clear") }
            OutlinedButton(onClick = { onSendCommand("whitelist reload") }) { Text("whitelist") }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF0E1015), RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (state.logs.isEmpty()) {
                item {
                    Text(
                        "No console output yet. Start the server to view live logs.",
                        color = Color(0xFF9AA3B2),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }
            } else {
                items(state.logs) { line ->
                    Text(
                        line,
                        color = Color(0xFFE5E7EB),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = cmd,
                onValueChange = { cmd = it },
                placeholder = { Text("Enter command...") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    if (cmd.isNotBlank()) {
                        onSendCommand(cmd)
                        cmd = ""
                    }
                }
            ) {
                Text("Send")
            }
        }
    }
}
