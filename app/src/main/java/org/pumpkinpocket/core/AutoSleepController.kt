package org.pumpkinpocket.core

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight Java TCP wake proxy for Auto-Sleep.
 * Retries binding the Java port up to 10 seconds so Pumpkin can finish releasing
 * the socket before the wake proxy takes over, and reports bind success/errors.
 */
class AutoSleepController(
    private val onWake: () -> Unit,
    private val onLog: (String) -> Unit = {}
) {
    private val listening = AtomicBoolean(false)
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var lastActivityMs: Long = System.currentTimeMillis()

    fun markActive() {
        lastActivityMs = System.currentTimeMillis()
    }

    fun shouldSleep(idleMinutes: Int, onlinePlayers: Int): Boolean {
        if (onlinePlayers > 0) {
            markActive()
            return false
        }
        if (idleMinutes <= 0) return false
        return System.currentTimeMillis() - lastActivityMs >= idleMinutes * 60_000L
    }

    fun startWakeListener(port: Int) {
        stopWakeListener()
        listening.set(true)
        Thread({
            var bound: ServerSocket? = null
            var lastErr: Exception? = null
            for (attempt in 1..20) {
                if (!listening.get()) return@Thread
                try {
                    val ss = ServerSocket()
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress("0.0.0.0", port))
                    ss.soTimeout = 500
                    bound = ss
                    onLog("[Auto-Sleep] Wake-on-connect listener active on 0.0.0.0:$port")
                    break
                } catch (e: Exception) {
                    lastErr = e
                    try { Thread.sleep(500L) } catch (_: InterruptedException) { return@Thread }
                }
            }
            val ss = bound
            if (ss == null) {
                listening.set(false)
                onLog("[Auto-Sleep] ERROR: could not bind wake listener on :$port (${lastErr?.message}). Waking server back up.")
                onWake()
                return@Thread
            }
            serverSocket = ss
            try {
                while (listening.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    val hasHandshakeBytes = try {
                        client.soTimeout = 400
                        client.getInputStream().read() >= 0
                    } catch (_: Exception) {
                        false
                    } finally {
                        try { client.close() } catch (_: Exception) {}
                    }

                    if (hasHandshakeBytes && listening.getAndSet(false)) {
                        try { ss.close() } catch (_: Exception) {}
                        onLog("[Auto-Sleep] Player connection detected on :$port — waking Pumpkin...")
                        onWake()
                        break
                    }
                }
            } finally {
                try { serverSocket?.close() } catch (_: Exception) {}
                serverSocket = null
            }
        }, "PumpkinPocket-WakeListener").apply { isDaemon = true }.start()
    }

    fun stopWakeListener() {
        listening.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }
}
