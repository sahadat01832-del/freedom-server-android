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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import org.pumpkinpocket.ui.theme.CardDark
import org.pumpkinpocket.ui.theme.PumpkinOrange
import org.pumpkinpocket.ui.theme.PumpkinPocketTheme
import org.pumpkinpocket.ui.theme.SurfaceDark
import org.pumpkinpocket.ui.theme.TextSecondary

private data class NavItem(val label: String, val icon: ImageVector)

private val NAV_ITEMS = listOf(
    NavItem("Home", Icons.Rounded.Dashboard),
    NavItem("Console", Icons.Rounded.Terminal),
    NavItem("Players", Icons.Rounded.Groups),
    NavItem("Events", Icons.Rounded.Extension),
    NavItem("Config", Icons.Rounded.Settings)
)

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
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color(0xFF0A0C11), Color(0xFF0D1119))
                                )
                            )
                    ) {
                        Scaffold(
                            containerColor = Color.Transparent,
                            bottomBar = {
                                PocketBottomBar(selected = tab, onSelect = { tab = it })
                            }
                        ) { padding ->
                            Box(modifier = Modifier.padding(padding).fillMaxSize()) {
                                AnimatedContent(
                                    targetState = tab,
                                    transitionSpec = {
                                        (fadeIn(tween(180)) + slideInHorizontally(tween(220)) { it / 28 })
                                            .togetherWith(fadeOut(tween(120)))
                                    },
                                    label = "pocket-tab"
                                ) { current ->
                                    when (current) {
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
    }
}

@Composable
private fun PocketBottomBar(selected: Int, onSelect: (Int) -> Unit) {
    Surface(color = CardDark, contentColor = TextSecondary) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            NAV_ITEMS.forEachIndexed { index, item ->
                val active = selected == index
                val tint by animateColorAsState(
                    targetValue = if (active) PumpkinOrange else TextSecondary,
                    animationSpec = tween(180),
                    label = "nav-tint"
                )
                val bg by animateColorAsState(
                    targetValue = if (active) PumpkinOrange.copy(alpha = 0.12f) else Color.Transparent,
                    animationSpec = tween(180),
                    label = "nav-bg"
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(bg)
                        .clickable(role = Role.Tab) { onSelect(index) }
                        .padding(vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = item.label,
                        tint = tint,
                        modifier = Modifier.size(21.dp)
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = item.label,
                        color = tint,
                        fontSize = 10.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
