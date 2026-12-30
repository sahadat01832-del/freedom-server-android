package org.pumpkinpocket.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.pumpkinpocket.core.DashboardUiState
import org.pumpkinpocket.core.FeatureUiRecord
import org.pumpkinpocket.core.PluginRecord
import org.pumpkinpocket.core.PumpkinSettings
import org.pumpkinpocket.ui.theme.CardDark
import org.pumpkinpocket.ui.theme.PumpkinAmber
import org.pumpkinpocket.ui.theme.StatusGreen
import org.pumpkinpocket.ui.theme.StatusRed
import org.pumpkinpocket.ui.theme.TextSecondary
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class MarketPluginItem(
    val id: Int,
    val name: String,
    val version: String,
    val category: String,
    val author: String,
    val downloads: Int,
    val price: Double
)

private val DEFAULT_HORDE_JSON = """
{
  "id": "zombie_horde",
  "name": "Zombie Horde Night",
  "trigger": "manual",
  "auto_start": false,
  "duration_secs": 240,
  "announcement": "§c§lZombie Horde Night has begun! Survive for rare loot!",
  "boss_bar_title": "Zombie Horde Night",
  "tournament_pvp": false,
  "waves": [
    {
      "entity": "zombie",
      "count": 6,
      "custom_name": "Horde Walker",
      "health": 30.0,
      "speed": 0.28,
      "damage": 5.0,
      "helmet": "iron_helmet",
      "weapon": "iron_sword",
      "spawn_radius": 14.0
    }
  ],
  "kill_reward": {
    "xp": 25,
    "points": 10,
    "items": [{"item": "emerald", "count": 1, "chance": 0.35}]
  }
}
""".trimIndent()

private val SAMPLE_FEATURE_JSON = """
{
  "id": "emerald_drop",
  "name": "Emerald Blood Drop",
  "description": "Zombies reward an emerald when defeated.",
  "enabled": false,
  "commands": [],
  "hooks": ["on_mob_kill"],
  "script": "fn on_mob_kill(player, mob, x, y, z) { if mob == \"zombie\" { give_item(player, \"emerald\", 1); send_actionbar(player, \"§a+1 Emerald drop!\"); } }"
}
""".trimIndent()

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PluginsScreen(
    state: DashboardUiState,
    onImportWasm: () -> Unit,
    onDownloadUrl: (String) -> Unit,
    onTogglePlugin: (PluginRecord, Boolean) -> Unit,
    onDeletePlugin: (PluginRecord) -> Unit,
    onSaveSettings: (PumpkinSettings) -> Unit,
    onEventAction: (action: String, id: String, payloadJson: String) -> Unit,
    onFeatureAction: (action: String, id: String, payloadJson: String) -> Unit,
    onGenerateAiFeature: suspend (String) -> Result<String>,
    onBackupAction: (action: String, fileName: String) -> Unit
) {
    var subTab by remember { mutableIntStateOf(0) }
    var urlInput by remember { mutableStateOf("") }
    var showEventDialog by remember { mutableStateOf(false) }
    var eventJsonDraft by remember { mutableStateOf(DEFAULT_HORDE_JSON) }
    var restoreConfirmFile by remember { mutableStateOf<String?>(null) }

    // Agent Studio state
    var aiPrompt by remember { mutableStateOf("") }
    var aiBusy by remember { mutableStateOf(false) }
    var aiError by remember { mutableStateOf("") }
    var featureJsonDraft by remember { mutableStateOf(SAMPLE_FEATURE_JSON) }
    var showFeatureEditor by remember { mutableStateOf(false) }
    var editingFeatureTitle by remember { mutableStateOf("Create / Edit Feature JSON") }

    var marketLoading by remember { mutableStateOf(false) }
    var marketError by remember { mutableStateOf("") }
    var marketItems by remember { mutableStateOf<List<MarketPluginItem>>(emptyList()) }
    var marketQuery by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun fetchMarket() {
        if (marketLoading) return
        marketLoading = true
        marketError = ""
        scope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    val conn = (URL("https://market.pumpkinmc.org/api/v1/rest/plugins").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 8000
                        readTimeout = 10000
                        setRequestProperty("Accept", "application/json")
                    }
                    try {
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        val arr = JSONArray(body)
                        buildList {
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i) ?: continue
                                add(
                                    MarketPluginItem(
                                        id = obj.optInt("id"),
                                        name = obj.optString("name", "Plugin"),
                                        version = obj.optString("version", ""),
                                        category = obj.optString("category", "General"),
                                        author = obj.optString("dev_name", "Unknown"),
                                        downloads = obj.optInt("downloads", 0),
                                        price = obj.optDouble("price", 0.0)
                                    )
                                )
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
                marketItems = list
            } catch (e: Exception) {
                marketError = e.message ?: "Could not reach Pumpkin Market"
            } finally {
                marketLoading = false
            }
        }
    }

    LaunchedEffect(subTab) {
        if (subTab == 2 && marketItems.isEmpty() && marketError.isBlank()) {
            fetchMarket()
        }
        if (subTab == 1) {
            onFeatureAction("refresh", "", "")
        }
    }

    if (showEventDialog) {
        AlertDialog(
            onDismissRequest = { showEventDialog = false },
            title = { Text("Push Event JSON (Manual)") },
            text = {
                OutlinedTextField(
                    value = eventJsonDraft,
                    onValueChange = { eventJsonDraft = it },
                    modifier = Modifier.fillMaxWidth().height(260.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                )
            },
            confirmButton = {
                Button(onClick = {
                    onEventAction("push", "custom", eventJsonDraft)
                    showEventDialog = false
                }) { Text("Save Event") }
            },
            dismissButton = {
                TextButton(onClick = { showEventDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showFeatureEditor) {
        AlertDialog(
            onDismissRequest = { showFeatureEditor = false },
            title = { Text(editingFeatureTitle) },
            text = {
                OutlinedTextField(
                    value = featureJsonDraft,
                    onValueChange = { featureJsonDraft = it },
                    modifier = Modifier.fillMaxWidth().height(300.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                )
            },
            confirmButton = {
                Button(onClick = {
                    onFeatureAction("push", "custom", featureJsonDraft)
                    showFeatureEditor = false
                }) { Text("Install & Hot-Reload") }
            },
            dismissButton = {
                TextButton(onClick = { showFeatureEditor = false }) { Text("Cancel") }
            }
        )
    }

    restoreConfirmFile?.let { fileName ->
        AlertDialog(
            onDismissRequest = { restoreConfirmFile = null },
            title = { Text("Restore Backup?") },
            text = { Text("This stops the server and restores $fileName into the server folder.") },
            confirmButton = {
                Button(onClick = {
                    onBackupAction("restore", fileName)
                    restoreConfirmFile = null
                }) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { restoreConfirmFile = null }) { Text("Cancel") }
            }
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = subTab) {
            Tab(selected = subTab == 0, onClick = { subTab = 0 }, text = { Text("Events", fontSize = 12.sp) })
            Tab(selected = subTab == 1, onClick = { subTab = 1 }, text = { Text("Agent Studio", fontSize = 12.sp) })
            Tab(selected = subTab == 2, onClick = { subTab = 2 }, text = { Text("Market", fontSize = 12.sp) })
            Tab(selected = subTab == 3, onClick = { subTab = 3 }, text = { Text("WASM (${state.plugins.size})", fontSize = 12.sp) })
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Always show WASM status banner clearly on 32-bit armeabi-v7a.
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (state.wasmSupported) CardDark else Color(0xFF282018)
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                Text("WASM Plugins (${state.deviceAbi})", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                if (!state.wasmSupported) {
                                    Text(
                                        "Disabled on 32-bit armeabi-v7a: uses native Agent Studio (Rhai) & Real-Time Event Runtime instead.",
                                        color = PumpkinAmber,
                                        fontSize = 11.sp
                                    )
                                } else {
                                    Text("Supported on 64-bit arm64-v8a.", color = StatusGreen, fontSize = 11.sp)
                                }
                            }
                            Switch(
                                checked = state.wasmSupported && state.settings.pluginsEnabled,
                                enabled = state.wasmSupported,
                                onCheckedChange = { onSaveSettings(state.settings.copy(pluginsEnabled = it)) }
                            )
                        }
                    }
                }
            }

            when (subTab) {
                0 -> {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardDark),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Custom Events (Manual Default OFF)", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Master Custom Events", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                                        Text("OFF stops all active events & clears boss bars.", color = TextSecondary, fontSize = 11.sp)
                                    }
                                    Switch(
                                        checked = state.settings.eventsEnabled,
                                        onCheckedChange = { on ->
                                            onEventAction(if (on) "enable" else "disable", "", "")
                                        }
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Global Auto-Trigger", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                                        Text("Allow events with auto_start=true to run at night.", color = TextSecondary, fontSize = 11.sp)
                                    }
                                    Switch(
                                        checked = state.settings.eventsAutoTrigger,
                                        enabled = state.settings.eventsEnabled,
                                        onCheckedChange = { on ->
                                            onEventAction("auto_trigger", "", on.toString())
                                        }
                                    )
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Button(
                                        enabled = state.settings.eventsEnabled,
                                        onClick = { onEventAction("start", "zombie_horde", "") }
                                    ) { Text("Start Horde") }
                                    OutlinedButton(onClick = { showEventDialog = true }) {
                                        Text("Push JSON")
                                    }
                                }
                            }
                        }
                    }

                    if (state.events.isEmpty()) {
                        item {
                            Text(
                                "Start the server to list loaded events from events/*.json.",
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                    } else {
                        items(state.events, key = { it.id }) { ev ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = CardDark),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(ev.name, fontWeight = FontWeight.Bold)
                                            Text("${ev.id} • trigger=${ev.trigger}", color = TextSecondary, fontSize = 11.sp)
                                        }
                                        val badgeText = when {
                                            !state.settings.eventsEnabled -> "OFF"
                                            ev.paused -> "PAUSED"
                                            ev.active -> "ACTIVE"
                                            else -> "Manual Ready"
                                        }
                                        val badgeColor = when {
                                            !state.settings.eventsEnabled -> StatusRed
                                            ev.active && !ev.paused -> StatusGreen
                                            ev.paused -> PumpkinAmber
                                            else -> TextSecondary
                                        }
                                        Text(badgeText, color = badgeColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("Auto-Start on Trigger", fontSize = 12.sp, color = TextSecondary)
                                        Switch(
                                            checked = ev.autoStart,
                                            onCheckedChange = { on -> onEventAction("auto_start", ev.id, on.toString()) }
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (!ev.active) {
                                            OutlinedButton(
                                                enabled = state.settings.eventsEnabled,
                                                onClick = { onEventAction("start", ev.id, "") }
                                            ) { Text("Start") }
                                        } else {
                                            OutlinedButton(
                                                onClick = { onEventAction(if (ev.paused) "resume" else "pause", ev.id, "") }
                                            ) { Text(if (ev.paused) "Resume" else "Pause") }
                                            OutlinedButton(onClick = { onEventAction("stop", ev.id, "") }) { Text("Stop") }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    item {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("World Backups (${state.backups.size})", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                            Button(onClick = { onBackupAction("create", "") }) { Text("Backup Now") }
                        }
                    }

                    if (state.backups.isEmpty()) {
                        item {
                            Text("No backups yet. Create one before big updates.", color = TextSecondary, fontSize = 12.sp)
                        }
                    } else {
                        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                        items(state.backups, key = { it.fileName }) { b ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = CardDark),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(b.fileName, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                                        Text(
                                            "${b.sizeBytes / 1024} KB • ${fmt.format(Date(b.modifiedMs))}",
                                            color = TextSecondary,
                                            fontSize = 11.sp
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(onClick = { restoreConfirmFile = b.fileName }) { Text("Restore") }
                                        OutlinedButton(onClick = { onBackupAction("delete", b.fileName) }) {
                                            Text("Del", color = StatusRed)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                1 -> {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardDark),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Create with AI Agent (Rhai • Zero Restart)", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                Text(
                                    if (state.settings.aiEndpointUrl.isBlank()) {
                                        "Set an OpenAI-compatible / Gemini / PC LAN URL in Config → Agent Studio, or push via ADB CLI: pumpkin-agent-ctl.py feature push <file.json>."
                                    } else {
                                        "Endpoint: ${state.settings.aiEndpointUrl} (${state.settings.aiModel})"
                                    },
                                    color = TextSecondary,
                                    fontSize = 11.sp
                                )
                                OutlinedTextField(
                                    value = aiPrompt,
                                    onValueChange = { aiPrompt = it },
                                    placeholder = { Text("e.g. Add /kit starter with 24h cooldown...") },
                                    modifier = Modifier.fillMaxWidth().height(90.dp)
                                )
                                if (aiError.isNotBlank()) {
                                    Text(aiError, color = StatusRed, fontSize = 11.sp)
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Button(
                                        enabled = !aiBusy && aiPrompt.isNotBlank(),
                                        onClick = {
                                            aiBusy = true
                                            aiError = ""
                                            scope.launch {
                                                val res = onGenerateAiFeature(aiPrompt.trim())
                                                aiBusy = false
                                                res.onSuccess { json ->
                                                    featureJsonDraft = json
                                                    editingFeatureTitle = "Preview AI-Generated Feature"
                                                    showFeatureEditor = true
                                                }.onFailure { err ->
                                                    aiError = err.message ?: "Generation failed"
                                                }
                                            }
                                        }
                                    ) { Text(if (aiBusy) "Generating..." else "Generate & Preview") }
                                    OutlinedButton(onClick = {
                                        editingFeatureTitle = "New Custom Feature JSON"
                                        featureJsonDraft = SAMPLE_FEATURE_JSON
                                        showFeatureEditor = true
                                    }) { Text("Manual JSON") }
                                    OutlinedButton(onClick = { onFeatureAction("reload", "", "") }) { Text("Reload All") }
                                }
                            }
                        }
                    }

                    if (state.features.isEmpty()) {
                        item {
                            Text(
                                "No custom features loaded yet. Start the server to see bundled sample `starter_kit`.",
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                    } else {
                        items(state.features, key = { it.id }) { feat ->
                            FeatureCard(
                                feat = feat,
                                onToggle = { en -> onFeatureAction(if (en) "enable" else "disable", feat.id, "") },
                                onReload = { onFeatureAction("reload", feat.id, "") },
                                onEdit = {
                                    featureJsonDraft = JSONObject()
                                        .put("id", feat.id)
                                        .put("name", feat.name)
                                        .put("description", feat.description)
                                        .put("enabled", feat.enabled)
                                        .put("commands", JSONArray(feat.commands))
                                        .put("hooks", JSONArray(feat.hooks))
                                        .put("script", feat.script)
                                        .toString(2)
                                    editingFeatureTitle = "Edit ${feat.name}"
                                    showFeatureEditor = true
                                },
                                onDelete = { onFeatureAction("delete", feat.id, "") }
                            )
                        }
                    }

                    if (state.featureLogs.isNotEmpty()) {
                        item {
                            Card(
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1117)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Agent Studio Runtime Log", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = PumpkinAmber)
                                    state.featureLogs.takeLast(12).forEach { line ->
                                        Text(line, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary)
                                    }
                                }
                            }
                        }
                    }
                }

                2 -> {
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = marketQuery,
                                onValueChange = { marketQuery = it },
                                placeholder = { Text("Search Pumpkin Market...") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(onClick = { fetchMarket() }) { Text("Refresh") }
                        }
                    }
                    if (marketLoading) {
                        item { Text("Loading Pumpkin Market catalog...", color = TextSecondary) }
                    } else if (marketError.isNotBlank()) {
                        item { Text("Market error: $marketError", color = StatusRed, fontSize = 12.sp) }
                    } else {
                        val filtered = marketItems.filter {
                            marketQuery.isBlank() ||
                                it.name.contains(marketQuery, ignoreCase = true) ||
                                it.category.contains(marketQuery, ignoreCase = true) ||
                                it.author.contains(marketQuery, ignoreCase = true)
                        }
                        items(filtered.take(40), key = { it.id }) { item ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = CardDark),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp).fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                        Text(item.name, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        Text(
                                            "${item.category} • ${item.author} • v${item.version.ifBlank { "latest" }} • ${item.downloads} dl",
                                            color = TextSecondary,
                                            fontSize = 11.sp
                                        )
                                    }
                                    Button(
                                        enabled = state.wasmSupported && item.price <= 0.0,
                                        onClick = {
                                            onDownloadUrl("https://market.pumpkinmc.org/api/v1/rest/plugins/${item.id}/download")
                                        }
                                    ) {
                                        Text(
                                            when {
                                                !state.wasmSupported -> "64-bit"
                                                item.price > 0.0 -> "$${item.price}"
                                                else -> "Install"
                                            },
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                3 -> {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardDark),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(onClick = onImportWasm, enabled = state.wasmSupported) {
                                        Text("Import .wasm")
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedTextField(
                                        value = urlInput,
                                        onValueChange = { urlInput = it },
                                        placeholder = { Text("Direct .wasm URL...") },
                                        enabled = state.wasmSupported,
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        enabled = state.wasmSupported && urlInput.isNotBlank(),
                                        onClick = {
                                            onDownloadUrl(urlInput.trim())
                                            urlInput = ""
                                        }
                                    ) { Text("Get") }
                                }
                            }
                        }
                    }

                    if (state.plugins.isEmpty()) {
                        item { Text("No .wasm plugins installed.", color = TextSecondary, fontSize = 12.sp) }
                    } else {
                        items(state.plugins, key = { it.fileName }) { plugin ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = CardDark),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp).fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(plugin.displayName, fontWeight = FontWeight.Bold)
                                        Text("${plugin.sizeBytes / 1024} KB", color = TextSecondary, fontSize = 11.sp)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Switch(
                                            checked = plugin.enabled,
                                            enabled = state.wasmSupported,
                                            onCheckedChange = { onTogglePlugin(plugin, it) }
                                        )
                                        OutlinedButton(onClick = { onDeletePlugin(plugin) }) {
                                            Text("Del", color = StatusRed)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeatureCard(
    feat: FeatureUiRecord,
    onToggle: (Boolean) -> Unit,
    onReload: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(feat.name, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    val cmds = if (feat.commands.isEmpty()) "" else " • " + feat.commands.joinToString { "/$it" }
                    Text("${feat.id}$cmds", color = TextSecondary, fontSize = 11.sp)
                    if (feat.description.isNotBlank()) {
                        Text(feat.description, color = TextSecondary, fontSize = 11.sp)
                    }
                }
                Switch(checked = feat.enabled, onCheckedChange = onToggle)
            }
            if (feat.lastError.isNotBlank()) {
                Text("Error (${feat.errorCount}): ${feat.lastError}", color = StatusRed, fontSize = 11.sp)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = onReload) { Text("Reload", fontSize = 11.sp) }
                OutlinedButton(onClick = onEdit) { Text("View/Edit", fontSize = 11.sp) }
                OutlinedButton(onClick = onDelete) { Text("Delete", color = StatusRed, fontSize = 11.sp) }
            }
        }
    }
}
