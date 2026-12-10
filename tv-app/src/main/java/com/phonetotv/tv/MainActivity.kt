package com.phonetotv.tv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : AppCompatActivity() {

    private lateinit var connectContainer: LinearLayout
    private lateinit var ipInput: EditText
    private lateinit var connectBtn: AppCompatButton
    private lateinit var googlePhotosBtn: AppCompatButton
    private lateinit var errorText: TextView
    private lateinit var recentTitle: TextView
    private lateinit var recentContainer: LinearLayout
    private lateinit var webView: WebView

    private val prefs by lazy { getSharedPreferences("phone_to_tv_prefs", Context.MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        connectContainer = findViewById(R.id.connectContainer)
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
                    showConnectScreen("Could not reach phone server. Check Wi-Fi and IP address.")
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
            showError("Enter your phone's IP address (e.g. 192.168.1.12)")
            return
        }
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
            showError("Enter your phone's IP address first (e.g. 192.168.1.12)")
            ipInput.requestFocus()
            return
        }
        val baseUrl = if (raw.contains(":")) "http://$raw" else "http://$raw:8080"
        saveRecentIp(raw)
        openPhoneStorage("$baseUrl/cast")
    }

    private fun showConnectScreen(errorMessage: String? = null) {
        webView.loadUrl("about:blank")
        webView.visibility = View.GONE
        connectContainer.visibility = View.VISIBLE
        renderRecentIps()
        if (!errorMessage.isNullOrEmpty()) showError(errorMessage)
        else errorText.visibility = View.GONE
        ipInput.requestFocus()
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
}
