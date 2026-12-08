package com.phonetotv.tv

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.webkit.CookieManager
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var connectContainer: LinearLayout
    private lateinit var browserContainer: LinearLayout
    private lateinit var ipInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var googlePhotosBtn: Button
    private lateinit var switchGooglePhotosBtn: Button
    private lateinit var errorText: TextView
    private lateinit var recentTitle: TextView
    private lateinit var recentContainer: LinearLayout
    private lateinit var connectedUrlText: TextView
    private lateinit var reloadBtn: Button
    private lateinit var changeIpBtn: Button
    private lateinit var webView: WebView

    private var currentMode: String = MODE_PHONE
    private val prefs by lazy { getSharedPreferences("phone_to_tv_prefs", Context.MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        connectContainer = findViewById(R.id.connectContainer)
        browserContainer = findViewById(R.id.browserContainer)
        ipInput = findViewById(R.id.ipInput)
        connectBtn = findViewById(R.id.connectBtn)
        googlePhotosBtn = findViewById(R.id.googlePhotosBtn)
        switchGooglePhotosBtn = findViewById(R.id.switchGooglePhotosBtn)
        errorText = findViewById(R.id.errorText)
        recentTitle = findViewById(R.id.recentTitle)
        recentContainer = findViewById(R.id.recentContainer)
        connectedUrlText = findViewById(R.id.connectedUrlText)
        reloadBtn = findViewById(R.id.reloadBtn)
        changeIpBtn = findViewById(R.id.changeIpBtn)
        webView = findViewById(R.id.tvWebView)

        setupWebView()
        ipInput.setText(prefs.getString("last_ip", "") ?: "")
        renderRecentIps()

        connectBtn.setOnClickListener { connectToEnteredIp() }
        googlePhotosBtn.setOnClickListener { openGooglePhotos() }
        switchGooglePhotosBtn.setOnClickListener {
            if (currentMode == MODE_GOOGLE_PHOTOS) showConnectScreen() else openGooglePhotos()
        }
        reloadBtn.setOnClickListener { webView.reload() }
        changeIpBtn.setOnClickListener { showConnectScreen() }
        ipInput.requestFocus()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = WINDOWS_DESKTOP_CHROME_UA
        }
        webView.setBackgroundColor(ContextCompat.getColor(this, R.color.bg_deep))
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                // Block Google Play / native app install redirects so Google Photos stays in Desktop Web mode
                if (url.startsWith("intent://") ||
                    url.startsWith("market://") ||
                    url.contains("play.google.com") ||
                    url.contains("app.goo.gl")
                ) {
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (currentMode == MODE_GOOGLE_PHOTOS) {
                    // Inject strong TV-remote focus outline for Google Photos web buttons/items
                    view?.evaluateJavascript(
                        "(function(){var s=document.createElement('style');s.innerHTML='*:focus{outline:4px solid #facc15 !important;outline-offset:2px !important;}';document.head.appendChild(s);})();",
                        null
                    )
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true && currentMode == MODE_PHONE) {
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
        openMediaUrl(url, MODE_PHONE, "Phone Storage: $url")
    }

    private fun openGooglePhotos() {
        openMediaUrl(GOOGLE_PHOTOS_LOGIN_URL, MODE_GOOGLE_PHOTOS, "Google Photos (Desktop Web)")
    }

    private fun openMediaUrl(url: String, mode: String, headerLabel: String) {
        currentMode = mode
        errorText.visibility = View.GONE
        connectedUrlText.text = headerLabel
        switchGooglePhotosBtn.text = if (mode == MODE_GOOGLE_PHOTOS) "Phone Storage" else "Google Photos"
        connectContainer.visibility = View.GONE
        browserContainer.visibility = View.VISIBLE
        webView.loadUrl(url)
        webView.requestFocus()
    }

    private fun showConnectScreen(errorMessage: String? = null) {
        CookieManager.getInstance().flush()
        webView.loadUrl("about:blank")
        browserContainer.visibility = View.GONE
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
                    openMediaUrl(url, MODE_PHONE, "Phone Storage: $url")
                }
            }
            recentContainer.addView(btn)
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && browserContainer.visibility == View.VISIBLE) {
            if (webView.canGoBack()) webView.goBack() else showConnectScreen()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        private const val MODE_PHONE = "phone"
        private const val MODE_GOOGLE_PHOTOS = "google_photos"
        private const val GOOGLE_PHOTOS_LOGIN_URL = "https://photos.google.com/login"
        private const val WINDOWS_DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
