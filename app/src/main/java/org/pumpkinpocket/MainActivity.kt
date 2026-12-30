package org.pumpkinpocket

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.pumpkinpocket.core.AppRole
import org.pumpkinpocket.core.ServerController
import org.pumpkinpocket.service.ServerForegroundService
import org.pumpkinpocket.ui.screens.ConsoleScreen
import org.pumpkinpocket.ui.screens.DashboardScreen
import org.pumpkinpocket.ui.screens.LiveWebUiScreen
import org.pumpkinpocket.ui.screens.PlayersScreen
import org.pumpkinpocket.ui.screens.PluginsScreen
import org.pumpkinpocket.ui.screens.SettingsScreen
import org.pumpkinpocket.ui.screens.SetupWizardScreen
import org.pumpkinpocket.ui.theme.PumpkinPocketTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServerController.initialize(this)
        if (AppRole.isNode) {
            // Persistent node service (agent + LAN panel stay alive even without Minecraft).
            try {
                ServerForegroundService.keepAlive(this)
            } catch (_: Exception) {}
            val prefs = getSharedPreferences("pumpkin_pocket", Context.MODE_PRIVATE)
            if (!ServerController.isBatteryOptimizationIgnored(this) &&
                !prefs.getBoolean("asked_battery_opt", false)
            ) {
                prefs.edit().putBoolean("asked_battery_opt", true).apply()
                ServerController.requestIgnoreBatteryOptimizations(this)
            }
        }

        setContent {
            PumpkinPocketTheme {
                val state by ServerController.uiState.collectAsState()
                var tab by remember { mutableIntStateOf(0) }
                var showWizard by remember { mutableStateOf(false) }
                var showLiveWebUi by remember { mutableStateOf(false) }

                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            ServerController.refreshTelemetry(this@MainActivity)
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                val notifPermission = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { }

                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }

                val wasmPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        ServerController.importPlugin(this, uri)
                    }
                }

                val copyHelper: (String, String) -> Unit = { label, value ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText(label, value))
                    Toast.makeText(this, "Copied $label", Toast.LENGTH_SHORT).show()
                }

                val openUrlHelper: (String) -> Unit = { url ->
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (e: Exception) {
                        Toast.makeText(this, "Cannot open URL: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }

                if (showLiveWebUi) {
                    LiveWebUiScreen(
                        url = "http://127.0.0.1:${state.settings.remoteWebPort}/",
                        uiSource = state.uiSource,
                        onClose = { showLiveWebUi = false }
                    )
                } else if (!state.settings.setupComplete || showWizard) {
                    SetupWizardScreen(
                        state = state,
                        onFinish = { updated, optionalPin ->
                            ServerController.updateSettings(this@MainActivity, updated)
                            if (optionalPin.isNotBlank()) {
                                ServerController.updateWebPin(this@MainActivity, optionalPin)
                            }
                            showWizard = false
                        },
                        onCancel = if (state.settings.setupComplete) ({ showWizard = false }) else null
                    )
                } else {
                    Scaffold(
                        bottomBar = {
                            NavigationBar {
                                NavigationBarItem(
                                    selected = tab == 0,
                                    onClick = { tab = 0 },
                                    icon = { Icon(Icons.Default.Dashboard, contentDescription = null) },
                                    label = { Text("Home") }
                                )
                                NavigationBarItem(
                                    selected = tab == 1,
                                    onClick = { tab = 1 },
                                    icon = { Icon(Icons.Default.Terminal, contentDescription = null) },
                                    label = { Text("Console") }
                                )
                                NavigationBarItem(
                                    selected = tab == 2,
                                    onClick = { tab = 2 },
                                    icon = { Icon(Icons.Default.Groups, contentDescription = null) },
                                    label = { Text("Players") }
                                )
                                NavigationBarItem(
                                    selected = tab == 3,
                                    onClick = { tab = 3 },
                                    icon = { Icon(Icons.Default.Extension, contentDescription = null) },
                                    label = { Text("Events") }
                                )
                                NavigationBarItem(
                                    selected = tab == 4,
                                    onClick = { tab = 4 },
                                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                                    label = { Text("Config") }
                                )
                            }
                        }
                    ) { padding ->
                        Box(modifier = Modifier.padding(padding)) {
                            when (tab) {
                                0 -> DashboardScreen(
                                    state = state,
                                    onStart = { ServerForegroundService.start(this@MainActivity) },
                                    onStop = { ServerForegroundService.stop(this@MainActivity) },
                                    onRestart = { ServerController.restartServer(this@MainActivity) },
                                    onSaveWorld = { ServerController.saveWorldNow() },
                                    onApplyPreset = { ServerController.applyRecommendedManualPreset(this@MainActivity) },
                                    onBroadcast = { ServerController.broadcastMessage(it) },
                                    onQuickCommand = { ServerController.sendCommand(it) },
                                    onCopyText = copyHelper,
                                    onOpenUrl = openUrlHelper,
                                    onPlayitAction = { action -> ServerController.handlePlayitAction(this@MainActivity, action) },
                                    onOwnerAction = { name, approve, banIp ->
                                        ServerController.handleOwnerAction(name, approve, banIp)
                                    },
                                    onPregenAction = { action, dim, cx, cz, radius, rate, pauseTemp, pausePlayers ->
                                        ServerController.handlePregenAction(
                                            action = action,
                                            dimension = dim,
                                            centerX = cx,
                                            centerZ = cz,
                                            radius = radius,
                                            rate = rate,
                                            autoPauseTempEnabled = pauseTemp,
                                            autoPausePlayers = pausePlayers
                                        )
                                    },
                                    onSaveSettings = { updated ->
                                        ServerController.updateSettings(this@MainActivity, updated)
                                    },
                                    onRequestBatteryOpt = {
                                        ServerController.requestIgnoreBatteryOptimizations(this@MainActivity)
                                    },
                                    onOpenLiveWebUi = { showLiveWebUi = true },
                                    onOpenWizard = { showWizard = true }
                                )
                                1 -> ConsoleScreen(
                                    state = state,
                                    onSendCommand = { ServerController.sendCommand(it) }
                                )
                                2 -> PlayersScreen(
                                    state = state,
                                    onModerate = { action, name, reason ->
                                        ServerController.moderatePlayer(action, name, reason)
                                    },
                                    onOwnerAction = { name, approve, banIp ->
                                        ServerController.handleOwnerAction(name, approve, banIp)
                                    },
                                    onRawCommand = { ServerController.sendCommand(it) }
                                )
                                3 -> PluginsScreen(
                                    state = state,
                                    onImportWasm = { wasmPicker.launch(arrayOf("*/*")) },
                                    onDownloadUrl = { url -> ServerController.importPluginFromUrl(this@MainActivity, url) },
                                    onTogglePlugin = { plugin, enable ->
                                        ServerController.togglePlugin(this@MainActivity, plugin, enable)
                                    },
                                    onDeletePlugin = { plugin ->
                                        ServerController.deletePlugin(this@MainActivity, plugin)
                                    },
                                    onSaveSettings = { updated ->
                                        ServerController.updateSettings(this@MainActivity, updated)
                                    },
                                    onEventAction = { action, id, json ->
                                        ServerController.handleEventAction(action, id, json)
                                    },
                                    onFeatureAction = { action, id, json ->
                                        ServerController.handleFeatureAction(action, id, json)
                                    },
                                    onGenerateAiFeature = { prompt ->
                                        ServerController.generateFeatureWithAi(prompt)
                                    },
                                    onBackupAction = { action, fileName ->
                                        ServerController.handleBackupAction(this@MainActivity, action, fileName)
                                    }
                                )
                                4 -> SettingsScreen(
                                    state = state,
                                    onSave = { updated ->
                                        ServerController.updateSettings(this@MainActivity, updated)
                                    },
                                    onUpdateWebPin = { pin -> ServerController.updateWebPin(this@MainActivity, pin) },
                                    onRegeneratePin = { ServerController.regenerateWebPin(this@MainActivity) },
                                    onApplyPreset = { ServerController.applyRecommendedManualPreset(this@MainActivity) },
                                    onCopyText = copyHelper,
                                    onLoadRawToml = { ServerController.readRawConfig(this@MainActivity) },
                                    onSaveRawToml = { raw -> ServerController.saveRawConfig(this@MainActivity, raw) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
