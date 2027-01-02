package org.pumpkinpocket.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.net.Inet4Address
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.pumpkinpocket.MainActivity
import org.pumpkinpocket.core.AppRole
import org.pumpkinpocket.core.ServerController
import org.pumpkinpocket.core.ServerRunState

/**
 * Persistent background service.
 *
 * Hub: start = initialize + start Minecraft server; Stop = stop everything (legacy).
 * Node: the service stays alive even when the Minecraft server is stopped so the
 * outbound agent and the LAN panel stay reachable. "Stop Server" only stops
 * Minecraft; the service keeps running until Android stops it. Notification text
 * on nodes stays neutral (server state only).
 */
class ServerForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastNetworkKey: String = ""
    private var monitorJob: Job? = null
    private var lastNotificationText: String = ""
    private var lastNotificationAtMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Hub: legacy full stop. Node: never kill the agent from the notification.
                if (AppRole.isNode) {
                    ServerController.stopServer()
                    return START_STICKY
                }
                ServerController.stopServer()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_SERVER -> {
                ServerController.stopServer()
                if (!AppRole.isNode) {
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            ACTION_KEEP_ALIVE -> {
                // Node only: keep the service, agent and web panel alive without starting Minecraft.
                acquireWakeLock()
                val st = ServerController.uiState.value
                val initial = notificationText(st)
                lastNotificationText = initial
                lastNotificationAtMs = System.currentTimeMillis()
                startForeground(NOTIFICATION_ID, buildNotification(initial))
                ServerController.initialize(this)
                if (monitorJob?.isActive != true) startTelemetryLoop()
            }
            ACTION_START, null -> {
                acquireWakeLock()
                val st = ServerController.uiState.value
                val alreadyActive = st.runState == ServerRunState.RUNNING || st.runState == ServerRunState.STARTING
                val initial = if (alreadyActive) {
                    st.statusNote.ifBlank { "Online • Cross-play ready" }
                } else {
                    "Starting Pumpkin server..."
                }
                lastNotificationText = initial
                lastNotificationAtMs = System.currentTimeMillis()
                startForeground(NOTIFICATION_ID, buildNotification(initial))
                ServerController.initialize(this)
                if (!alreadyActive) {
                    ServerController.startServer(this)
                }
                if (monitorJob?.isActive != true) {
                    startTelemetryLoop()
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the persistent service alive when the task is swiped from recents.
        if (AppRole.isNode) {
            try {
                val restart = Intent(applicationContext, ServerForegroundService::class.java).apply {
                    action = ACTION_KEEP_ALIVE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    applicationContext.startForegroundService(restart)
                } else {
                    applicationContext.startService(restart)
                }
            } catch (_: Exception) {}
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun notificationText(st: org.pumpkinpocket.core.DashboardUiState): String = when (st.runState) {
        ServerRunState.RUNNING ->
            "${st.onlinePlayers}/${st.settings.maxPlayers} online • TPS ${"%.1f".format(st.tps)} • ${"%.1f".format(st.batteryTempC)}°C"
        ServerRunState.SLEEPING -> "Auto-Sleep — WakeLock released"
        ServerRunState.STARTING -> "Starting server..."
        ServerRunState.STOPPING -> "Stopping server..."
        ServerRunState.CRASHED -> "Server crashed"
        ServerRunState.STOPPED -> if (AppRole.isNode) "Server stopped" else st.statusNote
    }

    private fun startTelemetryLoop() {
        monitorJob?.cancel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        monitorJob = serviceScope.launch {
            while (isActive) {
                val st = ServerController.uiState.value

                if (AppRole.isNode) {
                    // Node: keep the CPU awake while idle so the outbound agent keeps polling.
                    // Released only when the system stops the service.
                    acquireWakeLock()
                    ServerController.ensureTunnelAgentRunning(applicationContext)
                } else {
                    if (st.runState == ServerRunState.SLEEPING) {
                        releaseWakeLock()
                    } else if (st.runState == ServerRunState.RUNNING || st.runState == ServerRunState.STARTING) {
                        acquireWakeLock()
                    }
                }

                val text = notificationText(st)
                val now = System.currentTimeMillis()
                val screenOn = pm.isInteractive
                val meaningfulChange = text != lastNotificationText
                val staleAfter60s = screenOn && (now - lastNotificationAtMs >= 60_000L)

                if (meaningfulChange || staleAfter60s) {
                    lastNotificationText = text
                    lastNotificationAtMs = now
                    nm.notify(NOTIFICATION_ID, buildNotification(text))
                }

                delay(15_000L)
            }
        }
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ServerForegroundService::class.java).apply {
                action = if (AppRole.isNode) ACTION_STOP_SERVER else ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Freedom Server")
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, if (AppRole.isNode) "Stop Server" else "Stop", stopIntent)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Pumpkin Server",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PumpkinPocket::ServerWakeLock")
                .apply {
                    try {
                        acquire(24 * 60 * 60 * 1000L)
                    } catch (_: Exception) {}
                }
        }
        if (AppRole.isNode && wifiLock?.isHeld != true) {
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "PumpkinPocket::NodeWifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {}
        }
    }

    private fun releaseWakeLock() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wakeLock = null
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wifiLock = null
    }

    private fun buildNetworkSignature(network: Network, lp: LinkProperties?): String {
        if (lp == null) return ""
        val addrs = lp.linkAddresses.map { it.address }
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        val v4 = addrs.filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress?.takeIf(String::isNotEmpty) }
            .sorted()
        val ipPart = if (v4.isNotEmpty()) {
            v4.joinToString(",")
        } else {
            addrs.mapNotNull { it.hostAddress?.takeIf(String::isNotEmpty) }
                .sorted()
                .joinToString(",")
        }
        if (ipPart.isEmpty()) return ""
        val dnsPart = lp.dnsServers
            .mapNotNull { it.hostAddress?.takeIf(String::isNotEmpty) }
            .sorted()
            .joinToString(",")
        return "$network|ip=$ipPart|dns=$dnsPart"
    }

    private fun handleNetworkUpdate(cm: ConnectivityManager, network: Network, lp: LinkProperties?) {
        val activeNet = cm.activeNetwork
        if (activeNet != null && activeNet != network) return
        val caps = cm.getNetworkCapabilities(network) ?: return
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
        val sig = buildNetworkSignature(network, lp ?: cm.getLinkProperties(network))
        if (sig.isEmpty()) return
        val prev = lastNetworkKey
        if (prev.isEmpty()) {
            lastNetworkKey = sig
            return
        }
        if (sig != prev) {
            lastNetworkKey = sig
            val ipSummary = sig.substringAfter("ip=", "").substringBefore("|")
            ServerController.onNetworkChanged(applicationContext, "network change -> $ipSummary")
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (AppRole.isNode) {
                        ServerController.ensureTunnelAgentRunning(applicationContext)
                        ServerController.wakeTunnelAgent()
                    }
                    handleNetworkUpdate(cm, network, null)
                }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    handleNetworkUpdate(cm, network, linkProperties)
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (AppRole.isNode && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        ServerController.wakeTunnelAgent()
                    }
                }
            }
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        } catch (_: Exception) {}
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        unregisterNetworkCallback()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "pumpkin_pocket_server"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "org.pumpkinpocket.action.START"
        const val ACTION_STOP = "org.pumpkinpocket.action.STOP"
        const val ACTION_KEEP_ALIVE = "org.pumpkinpocket.action.KEEP_ALIVE"
        const val ACTION_STOP_SERVER = "org.pumpkinpocket.action.STOP_SERVER"

        private fun send(context: Context, action: String) {
            val intent = Intent(context, ServerForegroundService::class.java).apply {
                this.action = action
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Starts the service and the Minecraft server (hub button / node Start). */
        fun start(context: Context) = send(context, ACTION_START)

        /** Node: starts/keeps the persistent service + agent without starting Minecraft. */
        fun keepAlive(context: Context) = send(context, ACTION_KEEP_ALIVE)

        /** Stops the Minecraft server. On hub this also stops the service; on node the app stays alive. */
        fun stop(context: Context) {
            if (AppRole.isNode) send(context, ACTION_STOP_SERVER) else send(context, ACTION_STOP)
        }
    }
}
