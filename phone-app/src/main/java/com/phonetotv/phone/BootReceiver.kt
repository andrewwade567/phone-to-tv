package com.phonetotv.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val prefs = context.getSharedPreferences(MediaServerService.PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(MediaServerService.KEY_AUTO_WIFI, false)) {
                try {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, MediaServerService::class.java)
                    )
                } catch (_: Exception) {
                }
            }
        }
    }
}
