package com.phonetotv.phone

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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat

class MediaServerService : Service() {

    private var server: LocalMediaServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var wifiCallbackRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.postDelayed({ evaluateWifiAndToggleServer() }, 800L)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            mainHandler.postDelayed({ evaluateWifiAndToggleServer() }, 500L)
        }

        override fun onLost(network: Network) {
            mainHandler.postDelayed({ evaluateWifiAndToggleServer() }, 500L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Starting Phone Media Server..."))
        isRunning = true

        registerWifiWatcher()
        evaluateWifiAndToggleServer()
        return START_STICKY
    }

    private fun registerWifiWatcher() {
        if (wifiCallbackRegistered) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, wifiCallback)
            wifiCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun isWifiConnectedNow(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Exception) {
            false
        }
    }

    private fun evaluateWifiAndToggleServer() {
        val autoWifi = prefs.getBoolean(KEY_AUTO_WIFI, false)
        val homePrefix = (prefs.getString(KEY_HOME_PREFIX, "") ?: "").trim()
        val ip = MainActivity.getLocalWifiIp()
        val onWifi = isWifiConnectedNow() && ip != "127.0.0.1"

        val shouldServe = if (!autoWifi) {
            true
        } else {
            onWifi && (homePrefix.isEmpty() || ip.startsWith(homePrefix))
        }

        if (shouldServe) {
            startHttpServer(ip, autoWifi)
        } else {
            pauseHttpServerToStandby(homePrefix)
        }
    }

    private fun startHttpServer(ip: String, autoWifi: Boolean) {
        acquireLocks()
        if (server == null) {
            server = LocalMediaServer(applicationContext).also { it.start() }
        }
        isServing = true
        val msg = if (autoWifi) {
            "Home Wi-Fi Ready ($ip) • Auto-connects to Mi TV"
        } else {
            "Ready on Wi-Fi ($ip) • Auto-connects to Mi TV"
        }
        updateNotification("Phone Media Server Running", msg)
    }

    private fun pauseHttpServerToStandby(homePrefix: String) {
        server?.stop()
        server = null
        releaseLocks()
        isServing = false
        val hint = if (homePrefix.isNotEmpty()) {
            "Waiting for Home Wi-Fi (${homePrefix}x)..."
        } else {
            "Waiting for Wi-Fi connection..."
        }
        updateNotification("Phone Media Server (Standby)", hint)
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneToTV::ServerWakeLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "PhoneToTV::WifiHighPerf").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
            wifiLock = null
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        if (wifiCallbackRegistered) {
            try { connectivityManager?.unregisterNetworkCallback(wifiCallback) } catch (_: Exception) {}
            wifiCallbackRegistered = false
        }
        server?.stop()
        server = null
        releaseLocks()
        isServing = false
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Phone Media Server", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun updateNotification(title: String, content: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(content, title))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(content: String, title: String = "Phone Media Server Active"): Notification {
        val pending = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "phone_media_server_ch"
        private const val NOTIF_ID = 1001
        const val PREFS_NAME = "phone_server_prefs"
        const val KEY_AUTO_WIFI = "auto_wifi_enabled"
        const val KEY_HOME_PREFIX = "home_wifi_prefix"

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var isServing: Boolean = false
    }
}
