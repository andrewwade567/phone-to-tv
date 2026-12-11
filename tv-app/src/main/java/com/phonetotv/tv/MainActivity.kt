package com.phonetotv.tv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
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
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var connectContainer: LinearLayout
    private lateinit var autoStatusText: TextView
    private lateinit var ipInput: EditText
    private lateinit var connectBtn: AppCompatButton
    private lateinit var googlePhotosBtn: AppCompatButton
    private lateinit var errorText: TextView
    private lateinit var recentTitle: TextView
    private lateinit var recentContainer: LinearLayout
    private lateinit var webView: WebView

    private val prefs by lazy { getSharedPreferences("phone_to_tv_prefs", Context.MODE_PRIVATE) }

    @Volatile
    private var discoveryActive: Boolean = false

    @Volatile
    private var allowAutoConnect: Boolean = true

    private var udpThread: Thread? = null
    private var udpSocket: DatagramSocket? = null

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
        errorText = findViewById(R.id.errorText)
        recentTitle = findViewById(R.id.recentTitle)
        recentContainer = findViewById(R.id.recentContainer)
        webView = findViewById(R.id.tvWebView)

        attachFocusZoom(connectBtn)
        attachFocusZoom(googlePhotosBtn)
        attachFocusZoom(ipInput)

        setupWebView()
        ipInput.setText(prefs.getString("last_ip", "") ?: "")
        renderRecentIps()

        connectBtn.setOnClickListener { connectToEnteredIp() }
        googlePhotosBtn.setOnClickListener { openPhoneScreenCast() }
        ipInput.requestFocus()

        startAutoDiscoveryAndConnect()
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
                    val isCasting = pingRes.optBoolean("casting", false)
                    runOnUiThread {
                        if (allowAutoConnect && webView.visibility != View.VISIBLE) {
                            autoConnectFoundPhone(lastIp, 8080, isCasting)
                        }
                    }
                }
            }.start()
        }

        // 2. Live UDP Auto-Discovery listener (finds phone even if IP changed, or if user starts server later!)
        udpThread = Thread {
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1500
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                udpSocket = sock
                val buf = ByteArray(256)
                while (discoveryActive) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        if (msg.startsWith("PHONETOTV:")) {
                            val parts = msg.split(":")
                            if (parts.size >= 3) {
                                val foundIp = parts[1].trim()
                                val foundPort = parts[2].trim().toIntOrNull() ?: 8080
                                val isCasting = parts.getOrNull(3) == "1"
                                if (foundIp.isNotEmpty()) {
                                    runOnUiThread {
                                        if (ipInput.text.toString().trim() != foundIp) {
                                            ipInput.setText(foundIp)
                                        }
                                        saveRecentIp(foundIp)
                                        if (allowAutoConnect && webView.visibility != View.VISIBLE) {
                                            autoConnectFoundPhone(foundIp, foundPort, isCasting)
                                        } else if (webView.visibility != View.VISIBLE) {
                                            autoStatusText.text = "Phone Ready on Wi-Fi ($foundIp) — Click Connect or Cast"
                                        }
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { udpSocket?.close() } catch (_: Exception) {}
                udpSocket = null
            }
        }.apply {
            name = "TvAutoDiscovery"
            start()
        }
    }

    private fun pingPhoneServer(baseUrl: String): JSONObject? {
        return try {
            val conn = (URL("$baseUrl/api/ping").openConnection() as HttpURLConnection).apply {
                connectTimeout = 700
                readTimeout = 700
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

    private fun autoConnectFoundPhone(ip: String, port: Int, isCasting: Boolean) {
        allowAutoConnect = false
        ipInput.setText(ip)
        saveRecentIp(ip)
        val baseUrl = if (ip.contains(":")) "http://$ip" else "http://$ip:$port"
        val targetUrl = if (isCasting) "$baseUrl/cast" else "$baseUrl/?autoResume=1"
        autoStatusText.text = "Connected to $ip!"
        openPhoneStorage(targetUrl)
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
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    showConnectScreen("Could not reach phone server. Make sure Phone Media Server is running on same Wi-Fi.")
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
        val url = if (raw.contains(":")) "http://$raw" else "http://$raw:8080"
        saveRecentIp(raw)
        openPhoneStorage(url)
    }

    private fun openPhoneStorage(url: String) {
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
        val baseUrl = if (raw.contains(":")) "http://$raw" else "http://$raw:8080"
        saveRecentIp(raw)
        openPhoneStorage("$baseUrl/cast")
    }

    private fun showConnectScreen(errorMessage: String? = null) {
        allowAutoConnect = false
        webView.loadUrl("about:blank")
        webView.visibility = View.GONE
        connectContainer.visibility = View.VISIBLE
        renderRecentIps()
        if (!errorMessage.isNullOrEmpty()) showError(errorMessage)
        else errorText.visibility = View.GONE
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
                    val url = if (ip.contains(":")) "http://$ip" else "http://$ip:8080"
                    openPhoneStorage(url)
                }
            }
            attachFocusZoom(btn)
            recentContainer.addView(btn)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView.visibility == View.VISIBLE) {
            if (webView.canGoBack()) webView.goBack() else showConnectScreen()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        discoveryActive = false
        try { udpSocket?.close() } catch (_: Exception) {}
        try { udpThread?.interrupt() } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        const val DISCOVERY_PORT = 45678
    }
}
