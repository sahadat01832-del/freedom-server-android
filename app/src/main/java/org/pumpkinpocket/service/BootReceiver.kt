package org.pumpkinpocket.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.pumpkinpocket.core.AppRole
import org.pumpkinpocket.core.ServerController

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (AppRole.isNode) {
            // Node: always bring the persistent service + agent back (no root needed).
            // Minecraft only restarts if it was running before the reboot.
            try {
                ServerController.initialize(context.applicationContext)
            } catch (_: Exception) {}
            try {
                ServerForegroundService.keepAlive(context.applicationContext)
            } catch (_: Exception) {}
            val prefs = context.getSharedPreferences("pumpkin_pocket", Context.MODE_PRIVATE)
            if (prefs.getBoolean("server_should_run", false)) {
                try {
                    ServerForegroundService.start(context.applicationContext)
                } catch (_: Exception) {}
            }
        } else {
            // Hub: legacy behavior, only when auto-start on boot is enabled.
            val prefs = context.getSharedPreferences("pumpkin_pocket", Context.MODE_PRIVATE)
            if (prefs.getBoolean("auto_start_on_boot", false)) {
                ServerController.initialize(context)
                ServerForegroundService.start(context)
            }
        }
    }
}
