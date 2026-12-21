package com.phonetotv.tv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var connectContainer: LinearLayout
    private lateinit var autoStatusText: TextView
    private lateinit var ipInput: EditText
    private lateinit var connectBtn: AppCompatButton
    private lateinit var googlePhotosBtn: AppCompatButton
    private lateinit var browserBtn: AppCompatButton
    private lateinit var errorText: TextView
    private lateinit var recentTitle: TextView
    private lateinit var recentContainer: LinearLayout
    private lateinit var webView: WebView

    private val prefs by lazy { getSharedPreferences("phone_to_tv_prefs", Context.MODE_PRIVATE) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var connectivityManager: ConnectivityManager? = null
    private var wifiCallbackRegistered = false

    @Volatile
    private var discoveryActive: Boolean = false

    @Volatile
    private var allowAutoConnect: Boolean = true

    @Volatile
    private var currentConnectedIp: String = ""

    @Volatile
    private var currentConnectedPort: Int = 8080

    @Volatile
    private var currentWebUrl: String = ""

    @Volatile
    private var pendingWifiReconnect: Boolean = false

    @Volatile
    private var needsWebViewSyncOnResume: Boolean = false

    @Volatile
    private var lastReconnectAtMs: Long = 0L

    private var udpThread: Thread? = null
    private var okLongPressConsumed: Boolean = false
    private var udpSocket: DatagramSocket? = null

    private val wifiSwitchRestartRunnable = Runnable {
        onWifiNetworkChanged()
    }

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.removeCallbacks(wifiSwitchRestartRunnable)
            mainHandler.postDelayed(wifiSwitchRestartRunnable, 600L)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            mainHandler.removeCallbacks(wifiSwitchRestartRunnable)
            mainHandler.postDelayed(wifiSwitchRestartRunnable, 600L)
        }

        override fun onLost(network: Network) {
            pendingWifiReconnect = true
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        connectContainer = findViewById(R.id.connectContainer)
        autoStatusText = findViewById(R.id.autoStatusText)
        ipInput = findViewById(R.id.ipInput)
        connectBtn = findViewById(R.id.connectBtn)
        googlePhotosBtn = findViewById(R.id.googlePhotosBtn)
        browserBtn = findViewById(R.id.browserBtn)
        errorText = findViewById(R.id.errorText)
        recentTitle = findViewById(R.id.recentTitle)
        recentContainer = findViewById(R.id.recentContainer)
        webView = findViewById(R.id.tvWebView)

        attachFocusZoom(connectBtn)
        attachFocusZoom(googlePhotosBtn)
        attachFocusZoom(browserBtn)
        attachFocusZoom(ipInput)

        setupWebView()
        ipInput.setText(prefs.getString("last_ip", "") ?: "")
        renderRecentIps()

        connectBtn.setOnClickListener { connectToEnteredIp() }
        googlePhotosBtn.setOnClickListener { openPhoneScreenCast() }
        browserBtn.setOnClickListener { startActivity(Intent(this, BrowserActivity::class.java)) }
        ipInput.requestFocus()

        triggerFastDiscoveryCallback = {
            runOnUiThread {
                pendingWifiReconnect = true
                restartUdpListener()
                startSubnetPingFallback()
            }
        }
        registerWifiWatcher()
        startAutoDiscoveryAndConnect()
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveFullscreen()
        if (suppressNextAutoResume) {
            pendingWifiReconnect = false
        }
        if (needsWebViewSyncOnResume && currentConnectedIp.isNotEmpty() && webView.visibility == View.VISIBLE) {
            needsWebViewSyncOnResume = false
            needsGalleryRefreshOnResume = false
            val targetUrl = if (currentWebUrl.contains("/cast")) {
                "http://$currentConnectedIp:$currentConnectedPort/cast"
            } else {
                "http://$currentConnectedIp:$currentConnectedPort/"
            }
            openPhoneStorage(targetUrl, currentConnectedIp, currentConnectedPort)
        } else if (needsGalleryRefreshOnResume && webView.visibility == View.VISIBLE) {
            needsGalleryRefreshOnResume = false
            webView.evaluateJavascript("if (window.refreshCurrentFolder) { window.refreshCurrentFolder(); }", null)
        }
        suppressNextAutoResume = false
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

    private fun onWifiNetworkChanged() {
        // Only treat as a switch if we already had a connection or were waiting for one
        if (currentConnectedIp.isNotEmpty() || webView.visibility == View.VISIBLE || onPhoneHostChangedListener != null) {
            pendingWifiReconnect = true
        }
        if (webView.visibility != View.VISIBLE) {
            allowAutoConnect = true
            autoStatusText.text = "Wi-Fi switched • Searching for your phone..."
            autoStatusText.visibility = View.VISIBLE
        }
        // Rebind UDP socket cleanly to the new Wi-Fi interface + fallback subnet scan
        restartUdpListener()
        mainHandler.postDelayed({
            if (pendingWifiReconnect || webView.visibility != View.VISIBLE) {
                startSubnetPingFallback()
            }
        }, 2000L)
    }

    private fun startAutoDiscoveryAndConnect() {
        discoveryActive = true
        autoStatusText.text = "Auto-Connect: Searching for your phone on Wi-Fi..."
        autoStatusText.visibility = View.VISIBLE

        // 1. Instant ping to last known phone IP (< 700ms)
        val lastIp = (prefs.getString("last_ip", "") ?: "").trim()
        if (lastIp.isNotEmpty() && allowAutoConnect) {
            Thread {
                val baseUrl = if (lastIp.contains(":")) "http://$lastIp" else "http://$lastIp:8080"
                val pingRes = pingPhoneServer(baseUrl)
                if (pingRes != null && allowAutoConnect && webView.visibility != View.VISIBLE) {
                    val isCamera = pingRes.optBoolean("camera", false)
                    val isCasting = pingRes.optBoolean("casting", false)
                    val mode = when { isCamera -> 2; isCasting -> 1; else -> 0 }
                    runOnUiThread {
                        if (allowAutoConnect && webView.visibility != View.VISIBLE) {
                            autoConnectFoundPhone(lastIp, 8080, mode)
                        }
                    }
                }
            }.start()
        }

        // 2. Live UDP Auto-Discovery listener (finds phone even if IP or Wi-Fi changes!)
        startUdpListenerLoop()

        // 3. Fallback fast subnet ping scan if router/hotspot blocks UDP broadcast
        mainHandler.postDelayed({
            if (allowAutoConnect && webView.visibility != View.VISIBLE) {
                startSubnetPingFallback()
            }
        }, 2500L)
    }

    private fun restartUdpListener() {
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
        if (!discoveryActive) {
            discoveryActive = true
            startUdpListenerLoop()
        } else if (udpThread == null || udpThread?.isAlive != true) {
            startUdpListenerLoop()
        }
    }

    private fun startUdpListenerLoop() {
        udpThread = Thread {
            val buf = ByteArray(256)
            while (discoveryActive) {
                try {
                    val sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        soTimeout = 1500
                        bind(InetSocketAddress(DISCOVERY_PORT))
                    }
                    udpSocket = sock
                    while (discoveryActive && !sock.isClosed) {
                        try {
                            val packet = DatagramPacket(buf, buf.size)
                            sock.receive(packet)
                            val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                            if (msg.startsWith("PHONETOTV:")) {
                                val parts = msg.split(":")
                                if (parts.size >= 3) {
                                    val foundIp = parts[1].trim()
                                    val foundPort = parts[2].trim().toIntOrNull() ?: 8080
                                    val mode = parts.getOrNull(3)?.trim()?.toIntOrNull() ?: 0
                                    if (foundIp.isNotEmpty()) {
                                        runOnUiThread {
                                            handleDiscoveredPhone(foundIp, foundPort, mode)
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                    try { Thread.sleep(500L) } catch (_: InterruptedException) { break }
                } finally {
                    try { udpSocket?.close() } catch (_: Exception) {}
                    udpSocket = null
                }
            }
        }.apply {
            name = "TvAutoDiscovery"
            start()
        }
    }

    private val subnetScanning = AtomicBoolean(false)

    private fun getLocalTvWifiIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            return ip
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return ""
    }

    private fun startSubnetPingFallback() {
        if (!subnetScanning.compareAndSet(false, true)) return
        Thread {
            val pool = Executors.newFixedThreadPool(24)
            try {
                val myIp = getLocalTvWifiIp()
                val lastDot = myIp.lastIndexOf('.')
                if (lastDot <= 0) return@Thread
                val prefix = myIp.substring(0, lastDot + 1)
                val found = AtomicBoolean(false)
                for (i in 1..254) {
                    val candidate = "$prefix$i"
                    if (candidate == myIp) continue
                    pool.execute {
                        if (found.get()) return@execute
                        val res = pingPhoneServer("http://$candidate:8080", timeoutMs = 420)
                        if (res != null && found.compareAndSet(false, true)) {
                            val mode = when {
                                res.optBoolean("camera", false) -> 2
                                res.optBoolean("casting", false) -> 1
                                else -> 0
                            }
                            runOnUiThread {
                                handleDiscoveredPhone(candidate, 8080, mode)
                            }
                        }
                    }
                }
                pool.shutdown()
                pool.awaitTermination(3500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            } finally {
                try { pool.shutdownNow() } catch (_: Exception) {}
                subnetScanning.set(false)
            }
        }.start()
    }

    private fun handleDiscoveredPhone(foundIp: String, foundPort: Int, mode: Int) {
        if (ipInput.text.toString().trim() != foundIp) {
            ipInput.setText(foundIp)
        }
        saveRecentIp(foundIp)

        val videoListener = onPhoneHostChangedListener
        val ipChanged = currentConnectedIp.isNotEmpty() && foundIp != currentConnectedIp
        val shouldSwitch = ipChanged || pendingWifiReconnect
        val now = System.currentTimeMillis()

        // Case 1: Native VideoPlayerActivity is currently playing in foreground
        if (videoListener != null) {
            val force = pendingWifiReconnect
            if (ipChanged) {
                currentConnectedIp = foundIp
                currentConnectedPort = foundPort
                needsWebViewSyncOnResume = true
            }
            pendingWifiReconnect = false
            if (ipChanged || force) {
                videoListener.invoke(foundIp, foundPort, force)
            }
            return
        }

        // Case 2: WebView is currently open (photo viewer, gallery, cast, or live camera)
        if (webView.visibility == View.VISIBLE) {
            // Auto-open Live Camera on TV if phone just started Live Camera!
            if (mode == 2 && !currentWebUrl.contains("/camera") && (now - lastReconnectAtMs > 2000L)) {
                lastReconnectAtMs = now
                pendingWifiReconnect = false
                currentConnectedIp = foundIp
                currentConnectedPort = foundPort
                openPhoneStorage("http://$foundIp:$foundPort/camera", foundIp, foundPort)
                return
            }

            if (ipChanged && (now - lastReconnectAtMs > 2500L)) {
                lastReconnectAtMs = now
                pendingWifiReconnect = false
                currentConnectedIp = foundIp
                currentConnectedPort = foundPort
                val baseUrl = "http://$foundIp:$foundPort"
                val targetUrl = when {
                    mode == 2 || currentWebUrl.contains("/camera") -> "$baseUrl/camera"
                    mode == 1 || currentWebUrl.contains("/cast") -> "$baseUrl/cast"
                    suppressNextAutoResume -> "$baseUrl/"
                    else -> "$baseUrl/?autoResume=1"
                }
                suppressNextAutoResume = false
                openPhoneStorage(targetUrl, foundIp, foundPort)
                Toast.makeText(
                    this,
                    "Wi-Fi switched • Reconnected ($foundIp)",
                    Toast.LENGTH_SHORT
                ).show()
            } else if (pendingWifiReconnect && !ipChanged) {
                pendingWifiReconnect = false
            }
            return
        }

        // Case 3: Connect screen is visible
        if (allowAutoConnect || pendingWifiReconnect) {
            pendingWifiReconnect = false
            lastReconnectAtMs = now
            autoConnectFoundPhone(foundIp, foundPort, mode)
        } else {
            autoStatusText.text = "Phone Ready on Wi-Fi ($foundIp) — Click Connect or Cast"
        }
    }

    private fun pingPhoneServer(baseUrl: String, timeoutMs: Int = 700): JSONObject? {
        return try {
            val conn = (URL("$baseUrl/api/ping").openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                if (json.optString("app") == "phone-to-tv") json else null
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun autoConnectFoundPhone(ip: String, port: Int, mode: Int) {
        allowAutoConnect = false
        val hostOnly = ip.substringBefore(":")
        val resolvedPort = if (ip.contains(":")) ip.substringAfter(":").toIntOrNull() ?: port else port
        ipInput.setText(hostOnly)
        saveRecentIp(hostOnly)
        val baseUrl = "http://$hostOnly:$resolvedPort"
        val targetUrl = when (mode) {
            2 -> "$baseUrl/camera"
            1 -> "$baseUrl/cast"
            else -> "$baseUrl/?autoResume=1"
        }
        autoStatusText.text = "Connected to $hostOnly!"
        openPhoneStorage(targetUrl, hostOnly, resolvedPort)
    }

    private fun attachFocusZoom(view: View) {
        view.setOnFocusChangeListener { v, hasFocus ->
            v.animate()
                .scaleX(if (hasFocus) 1.05f else 1.0f)
                .scaleY(if (hasFocus) 1.05f else 1.0f)
                .setDuration(110)
                .start()
        }
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    inner class TvJsBridge {
        @JavascriptInterface
        fun playVideoList(urlsJson: String, namesJson: String, startIndex: Int) {
            runOnUiThread {
                val intent = Intent(this@MainActivity, VideoPlayerActivity::class.java).apply {
                    putExtra(VideoPlayerActivity.EXTRA_URLS, urlsJson)
                    putExtra(VideoPlayerActivity.EXTRA_NAMES, namesJson)
                    putExtra(VideoPlayerActivity.EXTRA_INDEX, startIndex)
                }
                startActivity(intent)
                @Suppress("DEPRECATION")
                overridePendingTransition(android.R.anim.fade_in, 0)
            }
        }

        @JavascriptInterface
        fun saveLastMedia(folder: String, mediaType: String, mediaPath: String) {
            prefs.edit()
                .putString("last_media_folder", folder)
                .putString("last_media_type", mediaType)
                .putString("last_media_path", mediaPath)
                .commit()
        }

        @JavascriptInterface
        fun getLastMediaJson(): String {
            return JSONObject()
                .put("folder", prefs.getString("last_media_folder", "") ?: "")
                .put("type", prefs.getString("last_media_type", "") ?: "")
                .put("path", prefs.getString("last_media_path", "") ?: "")
                .toString()
        }

        @JavascriptInterface
        fun setPhotoViewerOpen(open: Boolean) {
            isPhotoViewerOpen = open
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.addJavascriptInterface(TvJsBridge(), "AndroidTV")
        webView.setBackgroundColor(ContextCompat.getColor(this, R.color.bg_deep))
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (!url.isNullOrEmpty() && url != "about:blank") {
                    currentWebUrl = url
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    // Keep auto-connect ON so Wi-Fi switching reconnects automatically!
                    showConnectScreen(
                        "Connection interrupted — Auto-reconnecting as soon as phone is on same Wi-Fi...",
                        keepAutoConnect = true
                    )
                }
            }
        }
    }

    private fun connectToEnteredIp() {
        val raw = ipInput.text.toString().trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")
        if (raw.isEmpty()) {
            showError("Start Phone Media Server on your phone (auto-connects) or enter IP.")
            return
        }
        allowAutoConnect = false
        val hostOnly = raw.substringBefore(":")
        val port = if (raw.contains(":")) raw.substringAfter(":").toIntOrNull() ?: 8080 else 8080
        val url = "http://$hostOnly:$port/?autoResume=1"
        saveRecentIp(hostOnly)
        openPhoneStorage(url, hostOnly, port)
    }

    private fun openPhoneStorage(url: String, hostIp: String = currentConnectedIp, hostPort: Int = currentConnectedPort) {
        currentConnectedIp = hostIp
        currentConnectedPort = hostPort
        currentWebUrl = url
        errorText.visibility = View.GONE
        connectContainer.visibility = View.GONE
        webView.visibility = View.VISIBLE
        webView.loadUrl(url)
        webView.requestFocus()
    }

    private fun openPhoneScreenCast() {
        val raw = ipInput.text.toString().trim()
            .ifEmpty { prefs.getString("last_ip", "") ?: "" }
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")
        if (raw.isEmpty()) {
            showError("Start Phone Media Server on your phone first (same Wi-Fi).")
            ipInput.requestFocus()
            return
        }
        allowAutoConnect = false
        val hostOnly = raw.substringBefore(":")
        val port = if (raw.contains(":")) raw.substringAfter(":").toIntOrNull() ?: 8080 else 8080
        saveRecentIp(hostOnly)
        openPhoneStorage("http://$hostOnly:$port/cast", hostOnly, port)
    }

    private fun showConnectScreen(errorMessage: String? = null, keepAutoConnect: Boolean = false) {
        isPhotoViewerOpen = false
        allowAutoConnect = keepAutoConnect
        webView.loadUrl("about:blank")
        webView.visibility = View.GONE
        connectContainer.visibility = View.VISIBLE
        renderRecentIps()
        if (!errorMessage.isNullOrEmpty()) showError(errorMessage)
        else errorText.visibility = View.GONE
        if (keepAutoConnect) {
            autoStatusText.text = "Auto-Connect: Waiting for your phone on Wi-Fi..."
            autoStatusText.visibility = View.VISIBLE
        }
        connectBtn.requestFocus()
    }

    private fun showError(msg: String) {
        errorText.text = msg
        errorText.visibility = View.VISIBLE
    }

    private fun saveRecentIp(ip: String) {
        val existing = (prefs.getString("recent_ips", "") ?: "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() && it != ip }
        val updated = (listOf(ip) + existing).take(3).joinToString(",")
        prefs.edit().putString("last_ip", ip).putString("recent_ips", updated).apply()
    }

    private fun renderRecentIps() {
        recentContainer.removeAllViews()
        val items = (prefs.getString("recent_ips", "") ?: "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (items.isEmpty()) {
            recentTitle.visibility = View.GONE
            return
        }
        recentTitle.visibility = View.VISIBLE
        items.forEach { ip ->
            val btn = AppCompatButton(this).apply {
                text = ip
                isAllCaps = false
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.btn_secondary)
                isFocusable = true
                setPadding(24, 10, 24, 10)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 12 }
                setOnClickListener {
                    allowAutoConnect = false
                    val hostOnly = ip.substringBefore(":")
                    val port = if (ip.contains(":")) ip.substringAfter(":").toIntOrNull() ?: 8080 else 8080
                    openPhoneStorage("http://$hostOnly:$port/?autoResume=1", hostOnly, port)
                }
            }
            attachFocusZoom(btn)
            recentContainer.addView(btn)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (webView.visibility == View.VISIBLE) {
            if (isPhotoViewerOpen &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT)
            ) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                    webView.evaluateJavascript(
                        "if (window.stepPhoto && !document.getElementById('deleteConfirmModal').classList.contains('open')) { window.stepPhoto($delta); }",
                        null
                    )
                }
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        okLongPressConsumed = false
                    } else if (event.repeatCount >= 3 && !okLongPressConsumed) {
                        okLongPressConsumed = true
                        webView.evaluateJavascript(
                            "if (window.triggerLongPressDeleteOnFocused) { window.triggerLongPressDeleteOnFocused(); }",
                            null
                        )
                        return true
                    } else if (okLongPressConsumed) {
                        return true
                    }
                } else if (event.action == KeyEvent.ACTION_UP && okLongPressConsumed) {
                    okLongPressConsumed = false
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView.visibility == View.VISIBLE) {
            webView.evaluateJavascript(
                "(function(){ return (typeof window.handleTvBack === 'function') ? window.handleTvBack() : 'exit'; })()"
            ) { raw ->
                val res = raw?.trim()?.trim('"') ?: "exit"
                if (res != "handled") {
                    if (webView.canGoBack()) webView.goBack() else showConnectScreen(keepAutoConnect = false)
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        triggerFastDiscoveryCallback = null
        mainHandler.removeCallbacksAndMessages(null)
        if (wifiCallbackRegistered) {
            try { connectivityManager?.unregisterNetworkCallback(wifiCallback) } catch (_: Exception) {}
            wifiCallbackRegistered = false
        }
        discoveryActive = false
        try { udpSocket?.close() } catch (_: Exception) {}
        try { udpThread?.interrupt() } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        const val DISCOVERY_PORT = 45678

        @Volatile
        var onPhoneHostChangedListener: ((ip: String, port: Int, forceReconnect: Boolean) -> Unit)? = null

        @Volatile
        var needsGalleryRefreshOnResume: Boolean = false

        @Volatile
        var triggerFastDiscoveryCallback: (() -> Unit)? = null

        @Volatile
        var suppressNextAutoResume: Boolean = false

        @Volatile
        var isPhotoViewerOpen: Boolean = false
    }
}
