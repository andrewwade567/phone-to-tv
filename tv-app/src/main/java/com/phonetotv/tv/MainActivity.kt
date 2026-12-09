package com.phonetotv.tv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : AppCompatActivity() {

    private lateinit var connectContainer: LinearLayout
    private lateinit var ipInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var googlePhotosBtn: Button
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

        setupWebView()
        ipInput.setText(prefs.getString("last_ip", "") ?: "")
        renderRecentIps()

        connectBtn.setOnClickListener { connectToEnteredIp() }
        googlePhotosBtn.setOnClickListener { openGooglePhotosSecurely() }
        ipInput.requestFocus()
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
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

    private fun openGooglePhotosSecurely() {
        val uri = Uri.parse("https://photos.google.com/")
        try {
            val customTabs = CustomTabsIntent.Builder()
                .setShowTitle(false)
                .build()
            customTabs.launchUrl(this, uri)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    "Install a TV browser (like TV Bro) from Play Store to sign in to Google Photos.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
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
            val btn = Button(this).apply {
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
