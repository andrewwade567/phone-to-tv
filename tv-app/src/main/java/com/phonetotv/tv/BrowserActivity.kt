package com.phonetotv.tv

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject

class BrowserActivity : AppCompatActivity() {

    private data class BrowserTab(
        val webView: WebView,
        var title: String = "New Tab",
        var url: String = HOME_URL,
        var isIncognito: Boolean = false
    )

    private lateinit var chromeToolbar: LinearLayout
    private lateinit var btnBack: AppCompatButton
    private lateinit var btnForward: AppCompatButton
    private lateinit var btnReload: AppCompatButton
    private lateinit var btnHome: AppCompatButton
    private lateinit var urlInput: EditText
    private lateinit var btnGo: AppCompatButton
    private lateinit var btnStar: AppCompatButton
    private lateinit var btnTabs: AppCompatButton
    private lateinit var btnCursorToggle: AppCompatButton
    private lateinit var btnMenu: AppCompatButton
    private lateinit var progressBar: ProgressBar
    private lateinit var webContainer: FrameLayout
    private lateinit var fullscreenVideoContainer: FrameLayout
    private lateinit var tvCursorView: View
    private lateinit var browserToast: TextView

    private val prefs by lazy { getSharedPreferences("tv_chrome_browser_prefs", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val hideToastRunnable = Runnable { browserToast.visibility = View.GONE }

    private val tabs = mutableListOf<BrowserTab>()
    private var activeTabIdx = 0

    private var desktopMode = true
    private var incognitoMode = false
    private var pageZoomPercent = 100
    private var mouseCursorEnabled = true
    private var cursorActiveInPage = false
    private var cursorX = 500f
    private var cursorY = 300f
    private var isLoadingNow = false

    private var customVideoView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)
        enableImmersiveFullscreen()

        chromeToolbar = findViewById(R.id.chromeToolbar)
        btnBack = findViewById(R.id.btnBack)
        btnForward = findViewById(R.id.btnForward)
        btnReload = findViewById(R.id.btnReload)
        btnHome = findViewById(R.id.btnHome)
        urlInput = findViewById(R.id.urlInput)
        btnGo = findViewById(R.id.btnGo)
        btnStar = findViewById(R.id.btnStar)
        btnTabs = findViewById(R.id.btnTabs)
        btnCursorToggle = findViewById(R.id.btnCursorToggle)
        btnMenu = findViewById(R.id.btnMenu)
        progressBar = findViewById(R.id.browserProgress)
        webContainer = findViewById(R.id.webContainer)
        fullscreenVideoContainer = findViewById(R.id.fullscreenVideoContainer)
        tvCursorView = findViewById(R.id.tvCursorView)
        browserToast = findViewById(R.id.browserToast)

        setupToolbarActions()

        // Create initial Chrome New Tab
        val startUrl = intent.getStringExtra(EXTRA_START_URL) ?: HOME_URL
        createNewTab(startUrl, isIncognito = false)

        webContainer.post {
            cursorX = webContainer.width / 2f
            cursorY = webContainer.top + webContainer.height / 2f
            updateCursorPosition()
        }
        urlInput.requestFocus()
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun setupToolbarActions() {
        btnBack.setOnClickListener {
            val wv = currentTab()?.webView ?: return@setOnClickListener
            if (wv.canGoBack()) wv.goBack() else showToast("No previous page")
        }
        btnForward.setOnClickListener {
            val wv = currentTab()?.webView ?: return@setOnClickListener
            if (wv.canGoForward()) wv.goForward() else showToast("No forward page")
        }
        btnReload.setOnClickListener {
            val wv = currentTab()?.webView ?: return@setOnClickListener
            if (isLoadingNow) wv.stopLoading() else wv.reload()
        }
        btnHome.setOnClickListener {
            loadInCurrentTab(HOME_URL)
        }
        btnGo.setOnClickListener {
            navigateFromOmnibox()
        }
        urlInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                navigateFromOmnibox()
                true
            } else false
        }
        btnStar.setOnClickListener {
            toggleBookmarkForCurrentPage()
        }
        btnTabs.setOnClickListener {
            showTabsDialog()
        }
        btnCursorToggle.setOnClickListener {
            mouseCursorEnabled = !mouseCursorEnabled
            btnCursorToggle.text = if (mouseCursorEnabled) "Mouse: ON" else "Mouse: OFF"
            btnCursorToggle.setTextColor(Color.parseColor(if (mouseCursorEnabled) "#34D399" else "#94A3B8"))
            if (!mouseCursorEnabled) {
                exitCursorMode()
            } else {
                enterCursorMode()
            }
            showToast(if (mouseCursorEnabled) "TV Mouse Cursor ON (D-pad to move, OK to click)" else "TV Mouse Cursor OFF (Standard D-pad)")
        }
        btnMenu.setOnClickListener {
            showChromeMenuDialog()
        }

        // Pressing Down from any toolbar control drops right into the webpage / TV Mouse Cursor!
        val toolbarViews = listOf<View>(btnBack, btnForward, btnReload, btnHome, urlInput, btnGo, btnStar, btnTabs, btnCursorToggle, btnMenu)
        for (v in toolbarViews) {
            v.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    hideKeyboard()
                    if (mouseCursorEnabled) {
                        enterCursorMode()
                    } else {
                        currentTab()?.webView?.requestFocus()
                    }
                    true
                } else false
            }
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(urlInput.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun currentTab(): BrowserTab? = tabs.getOrNull(activeTabIdx)

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(isIncognito: Boolean): WebView {
        val wv = WebView(this)
        wv.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        wv.setBackgroundColor(Color.parseColor("#0F172A"))
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = !isIncognito
            databaseEnabled = !isIncognito
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = pageZoomPercent
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = if (desktopMode) DESKTOP_UA else MOBILE_UA
        }

        CookieManager.getInstance().setAcceptCookie(!isIncognito)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, !isIncognito)

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                if (u.startsWith("http://") || u.startsWith("https://") || u == HOME_URL) {
                    return false
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (view != currentTab()?.webView) return
                isLoadingNow = true
                btnReload.text = "✕"
                progressBar.visibility = View.VISIBLE
                progressBar.progress = 15
                if (!url.isNullOrEmpty() && url != "about:blank" && !url.startsWith("data:")) {
                    currentTab()?.url = url
                    urlInput.setText(url)
                }
                updateStarButton()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val tab = tabs.firstOrNull { it.webView == view }
                if (tab != null) {
                    val cleanTitle = view?.title?.takeIf { it.isNotBlank() && !it.startsWith("data:") } ?: "New Tab"
                    tab.title = cleanTitle
                    if (!url.isNullOrEmpty() && !url.startsWith("data:") && url != "about:blank") {
                        tab.url = url
                        if (!tab.isIncognito) {
                            addToHistory(cleanTitle, url)
                        }
                    }
                }
                if (view != currentTab()?.webView) return
                isLoadingNow = false
                btnReload.text = "↻"
                progressBar.visibility = View.GONE
                if (!url.isNullOrEmpty() && !url.startsWith("data:") && url != "about:blank") {
                    urlInput.setText(url)
                } else {
                    urlInput.setText("")
                }
                updateStarButton()
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (view != currentTab()?.webView) return
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val tab = tabs.firstOrNull { it.webView == view } ?: return
                if (!title.isNullOrBlank() && !title.startsWith("data:")) {
                    tab.title = title
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                customVideoView?.let { fullscreenVideoContainer.removeView(it) }
                customVideoView = view
                customViewCallback = callback
                fullscreenVideoContainer.addView(view)
                fullscreenVideoContainer.visibility = View.VISIBLE
                exitCursorMode()
            }

            override fun onHideCustomView() {
                customVideoView?.let { fullscreenVideoContainer.removeView(it) }
                customVideoView = null
                fullscreenVideoContainer.visibility = View.GONE
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
            }
        }
        return wv
    }

    private fun createNewTab(url: String, isIncognito: Boolean) {
        if (tabs.size >= MAX_TABS) {
            showToast("Max $MAX_TABS tabs open — close a tab first")
            return
        }
        val wv = createConfiguredWebView(isIncognito)
        val tab = BrowserTab(wv, if (isIncognito) "Incognito Tab" else "New Tab", url, isIncognito)
        tabs.add(tab)
        switchToTab(tabs.lastIndex)
        loadInCurrentTab(url)
    }

    private fun switchToTab(index: Int) {
        if (index !in tabs.indices) return
        activeTabIdx = index
        val tab = tabs[index]
        incognitoMode = tab.isIncognito
        webContainer.removeAllViews()
        webContainer.addView(tab.webView)
        chromeToolbar.setBackgroundColor(Color.parseColor(if (tab.isIncognito) "#2D1B4E" else "#202124"))
        btnTabs.text = "Tabs (${tabs.size})"
        urlInput.setText(if (tab.url == HOME_URL) "" else tab.url)
        updateStarButton()
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        val removed = tabs.removeAt(index)
        try {
            webContainer.removeView(removed.webView)
            removed.webView.destroy()
        } catch (_: Exception) {
        }
        if (tabs.isEmpty()) {
            createNewTab(HOME_URL, isIncognito = false)
        } else {
            switchToTab(index.coerceAtMost(tabs.lastIndex))
        }
    }

    private fun loadInCurrentTab(rawTarget: String) {
        val tab = currentTab() ?: return
        tab.url = rawTarget
        if (rawTarget == HOME_URL) {
            tab.title = if (tab.isIncognito) "Incognito" else "New Tab"
            urlInput.setText("")
            tab.webView.loadDataWithBaseURL("https://home.local/", buildChromeHomeHtml(tab.isIncognito), "text/html", "UTF-8", null)
        } else {
            urlInput.setText(rawTarget)
            tab.webView.loadUrl(rawTarget)
        }
        updateStarButton()
    }

    private fun navigateFromOmnibox() {
        val raw = urlInput.text.toString().trim()
        if (raw.isEmpty()) return
        hideKeyboard()
        val resolved = resolveUrlOrGoogleSearch(raw)
        loadInCurrentTab(resolved)
        if (mouseCursorEnabled) enterCursorMode() else currentTab()?.webView?.requestFocus()
    }

    private fun resolveUrlOrGoogleSearch(input: String): String {
        val trimmed = input.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        val looksLikeDomain = !trimmed.contains(" ") && trimmed.contains(".") && trimmed.length >= 4
        return if (looksLikeDomain) {
            "https://$trimmed"
        } else {
            val encoded = java.net.URLEncoder.encode(trimmed, "UTF-8")
            "https://www.google.com/search?q=$encoded"
        }
    }

    private fun buildChromeHomeHtml(isIncognito: Boolean): String {
        val bg = if (isIncognito) "#171126" else "#0F172A"
        val badge = if (isIncognito) "INCOGNITO MODE • History & Cookies Off" else "CHROME TV BROWSER • Google Search Ready"
        val accent = if (isIncognito) "#C084FC" else "#38BDF8"
        val bookmarks = getBookmarksList()
        val bmHtml = if (bookmarks.isNotEmpty()) {
            val chips = bookmarks.take(8).joinToString("") { (t, u) ->
                "<a class='tile bm' href='${escHtml(u)}'><span class='t-ico'>&#9733;</span><span class='t-lbl'>${escHtml(t.take(16))}</span></a>"
            }
            "<div class='sec'>Bookmarks</div><div class='grid'>$chips</div>"
        } else ""

        return """<!DOCTYPE html><html><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body { background: $bg; color: #F8FAFC; font-family: system-ui, sans-serif; min-height: 100vh; display: flex; flex-direction: column; align-items: center; padding: 34px 24px 20px; }
  .logo { font-size: 46px; font-weight: 900; letter-spacing: -1px; margin-bottom: 8px; }
  .g1 { color: #4285F4; } .g2 { color: #EA4335; } .g3 { color: #FBBC05; } .g4 { color: #34A853; }
  .badge { font-size: 13px; color: $accent; font-weight: 700; margin-bottom: 22px; background: rgba(255,255,255,0.06); padding: 5px 14px; border-radius: 999px; }
  .search-form { width: 100%; max-width: 620px; display: flex; gap: 10px; margin-bottom: 28px; }
  .search-in { flex: 1; height: 48px; border-radius: 24px; border: 2px solid #334155; background: #1E293B; color: #fff; padding: 0 20px; font-size: 17px; outline: none; }
  .search-in:focus { border-color: #FACC15; }
  .search-btn { height: 48px; padding: 0 24px; border-radius: 24px; border: none; background: $accent; color: #0F172A; font-size: 16px; font-weight: 800; cursor: pointer; }
  .sec { width: 100%; max-width: 780px; font-size: 13px; color: #94A3B8; font-weight: 700; text-transform: uppercase; margin: 6px 0 10px; letter-spacing: 0.8px; }
  .grid { width: 100%; max-width: 780px; display: grid; grid-template-columns: repeat(4, 1fr); gap: 12px; margin-bottom: 20px; }
  .tile { display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 6px; padding: 16px 10px; border-radius: 14px; background: #1E293B; border: 2px solid #334155; color: #F8FAFC; text-decoration: none; font-weight: 700; font-size: 15px; }
  .tile:hover, .tile:focus { border-color: #FACC15; background: #263449; transform: scale(1.04); outline: none; }
  .bm { border-color: #475569; }
  .t-ico { font-size: 22px; }
  .t-lbl { font-size: 14px; text-align: center; }
  .foot { margin-top: auto; padding-top: 16px; color: #64748B; font-size: 13px; font-weight: 700; }
</style></head><body>
  <div class="logo"><span class="g1">G</span><span class="g2">o</span><span class="g3">o</span><span class="g1">g</span><span class="g4">l</span><span class="g2">e</span></div>
  <div class="badge">$badge</div>
  <form class="search-form" action="https://www.google.com/search" method="GET">
    <input class="search-in" name="q" type="text" placeholder="Search Google or type a web address..." />
    <button class="search-btn" type="submit">Search</button>
  </form>
  <div class="sec">Quick Shortcuts</div>
  <div class="grid">
    <a class="tile" href="https://www.google.com"><span class="t-ico">&#128269;</span><span class="t-lbl">Google</span></a>
    <a class="tile" href="https://www.youtube.com"><span class="t-ico">&#9654;</span><span class="t-lbl">YouTube</span></a>
    <a class="tile" href="https://www.wikipedia.org"><span class="t-ico">&#128214;</span><span class="t-lbl">Wikipedia</span></a>
    <a class="tile" href="https://www.cricbuzz.com"><span class="t-ico">&#127951;</span><span class="t-lbl">Cricbuzz</span></a>
    <a class="tile" href="https://news.google.com"><span class="t-ico">&#128240;</span><span class="t-lbl">Google News</span></a>
    <a class="tile" href="https://www.imdb.com"><span class="t-ico">&#127916;</span><span class="t-lbl">IMDb</span></a>
    <a class="tile" href="https://www.weather.com"><span class="t-ico">&#9728;</span><span class="t-lbl">Weather</span></a>
    <a class="tile" href="https://www.amazon.in"><span class="t-ico">&#128722;</span><span class="t-lbl">Amazon</span></a>
  </div>
  $bmHtml
  <div class="foot">Developed by Vinay Pasilkar  •  Press Menu for Chrome Options</div>
</body></html>"""
    }

    private fun escHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    // ---------------- Bookmarks & History ----------------
    private fun getBookmarksList(): MutableList<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            val arr = JSONArray(prefs.getString("bookmarks_json", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(o.optString("title") to o.optString("url"))
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveBookmarksList(list: List<Pair<String, String>>) {
        val arr = JSONArray()
        list.forEach { (t, u) -> arr.put(JSONObject().put("title", t).put("url", u)) }
        prefs.edit().putString("bookmarks_json", arr.toString()).apply()
    }

    private fun isBookmarked(url: String): Boolean = getBookmarksList().any { it.second == url }

    private fun updateStarButton() {
        val u = currentTab()?.url ?: ""
        val starred = u.isNotEmpty() && u != HOME_URL && isBookmarked(u)
        btnStar.text = if (starred) "★" else "☆"
    }

    private fun toggleBookmarkForCurrentPage() {
        val tab = currentTab() ?: return
        if (tab.url.isEmpty() || tab.url == HOME_URL) {
            showToast("Open a website first to bookmark it")
            return
        }
        val list = getBookmarksList()
        val idx = list.indexOfFirst { it.second == tab.url }
        if (idx >= 0) {
            list.removeAt(idx)
            saveBookmarksList(list)
            showToast("Bookmark removed")
        } else {
            list.add(0, (tab.title.ifBlank { tab.url }) to tab.url)
            saveBookmarksList(list)
            showToast("Bookmarked: ${tab.title.take(24)}")
        }
        updateStarButton()
    }

    private fun addToHistory(title: String, url: String) {
        if (url == HOME_URL || url.startsWith("data:") || url == "about:blank") return
        val list = getHistoryList()
        list.removeAll { it.second == url }
        list.add(0, title to url)
        val trimmed = list.take(50)
        val arr = JSONArray()
        trimmed.forEach { (t, u) -> arr.put(JSONObject().put("title", t).put("url", u)) }
        prefs.edit().putString("history_json", arr.toString()).apply()
    }

    private fun getHistoryList(): MutableList<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            val arr = JSONArray(prefs.getString("history_json", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(o.optString("title") to o.optString("url"))
            }
        } catch (_: Exception) {}
        return out
    }

    // ---------------- Dialogs: Tabs, Bookmarks, History, Chrome Menu ----------------
    private fun showTabsDialog() {
        val items = mutableListOf<String>()
        tabs.forEachIndexed { idx, t ->
            val mark = if (idx == activeTabIdx) "● " else "   "
            val inc = if (t.isIncognito) "[Incognito] " else ""
            items.add("$mark$inc${t.title.take(32)}")
        }
        items.add("+ New Tab")
        items.add("+ New Incognito Tab")
        if (tabs.size > 1) items.add("✕ Close Current Tab")

        AlertDialog.Builder(this)
            .setTitle("Open Tabs (${tabs.size})")
            .setItems(items.toTypedArray()) { _, which ->
                when {
                    which < tabs.size -> switchToTab(which)
                    which == tabs.size -> createNewTab(HOME_URL, isIncognito = false)
                    which == tabs.size + 1 -> createNewTab(HOME_URL, isIncognito = true)
                    else -> closeTab(activeTabIdx)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showBookmarksDialog() {
        val list = getBookmarksList()
        if (list.isEmpty()) {
            showToast("No bookmarks saved yet — click ★ on any site")
            return
        }
        val labels = list.map { "${it.first.take(32)}\n${it.second.take(42)}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Bookmarks (${list.size})")
            .setItems(labels) { _, which ->
                loadInCurrentTab(list[which].second)
            }
            .setNeutralButton("Clear All") { _, _ ->
                saveBookmarksList(emptyList())
                updateStarButton()
                showToast("Bookmarks cleared")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showHistoryDialog() {
        val list = getHistoryList()
        if (list.isEmpty()) {
            showToast("History is empty")
            return
        }
        val labels = list.map { "${it.first.take(32)}\n${it.second.take(42)}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Browsing History")
            .setItems(labels) { _, which ->
                loadInCurrentTab(list[which].second)
            }
            .setNeutralButton("Clear History") { _, _ ->
                prefs.edit().remove("history_json").apply()
                showToast("History cleared")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showChromeMenuDialog() {
        val toolbarHidden = chromeToolbar.visibility != View.VISIBLE
        val options = arrayOf(
            "+ New Tab",
            "+ New Incognito Tab",
            "★ Bookmarks",
            "🕘 History",
            "Desktop Site: ${if (desktopMode) "ON" else "OFF"}",
            "Zoom In (${pageZoomPercent}% → ${(pageZoomPercent + 15).coerceAtMost(175)}%)",
            "Zoom Out (${pageZoomPercent}% → ${(pageZoomPercent - 15).coerceAtLeast(70)}%)",
            if (toolbarHidden) "Show Top Toolbar" else "Fullscreen (Hide Toolbar)",
            "Clear Cache & Cookies",
            "Exit Web Browser"
        )
        AlertDialog.Builder(this)
            .setTitle("Chrome Browser Menu")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> createNewTab(HOME_URL, isIncognito = false)
                    1 -> createNewTab(HOME_URL, isIncognito = true)
                    2 -> showBookmarksDialog()
                    3 -> showHistoryDialog()
                    4 -> {
                        desktopMode = !desktopMode
                        tabs.forEach { it.webView.settings.userAgentString = if (desktopMode) DESKTOP_UA else MOBILE_UA }
                        currentTab()?.webView?.reload()
                        showToast("Desktop Site: ${if (desktopMode) "ON" else "OFF"}")
                    }
                    5 -> {
                        pageZoomPercent = (pageZoomPercent + 15).coerceAtMost(175)
                        tabs.forEach { it.webView.settings.textZoom = pageZoomPercent }
                        showToast("Zoom: $pageZoomPercent%")
                    }
                    6 -> {
                        pageZoomPercent = (pageZoomPercent - 15).coerceAtLeast(70)
                        tabs.forEach { it.webView.settings.textZoom = pageZoomPercent }
                        showToast("Zoom: $pageZoomPercent%")
                    }
                    7 -> {
                        if (toolbarHidden) {
                            chromeToolbar.visibility = View.VISIBLE
                            urlInput.requestFocus()
                        } else {
                            chromeToolbar.visibility = View.GONE
                            if (mouseCursorEnabled) enterCursorMode()
                            showToast("Fullscreen ON • Press Menu to show toolbar")
                        }
                    }
                    8 -> {
                        tabs.forEach { it.webView.clearCache(true) }
                        CookieManager.getInstance().removeAllCookies(null)
                        showToast("Cache & Cookies cleared")
                    }
                    9 -> finish()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------------- Virtual TV Mouse Cursor ----------------
    private fun enterCursorMode() {
        cursorActiveInPage = true
        tvCursorView.visibility = View.VISIBLE
        currentTab()?.webView?.requestFocus()
        updateCursorPosition()
    }

    private fun exitCursorMode() {
        cursorActiveInPage = false
        tvCursorView.visibility = View.GONE
    }

    private fun updateCursorPosition() {
        val minY = webContainer.top.toFloat()
        val maxY = (webContainer.bottom - 22).coerceAtLeast(webContainer.top).toFloat()
        val maxX = (webContainer.width - 22).coerceAtLeast(0).toFloat()
        cursorX = cursorX.coerceIn(0f, maxX)
        cursorY = cursorY.coerceIn(minY, maxY)
        tvCursorView.x = cursorX
        tvCursorView.y = cursorY
    }

    private fun simulateClickAtCursor() {
        val wv = currentTab()?.webView ?: return
        val localX = (cursorX - wv.left + 6f).coerceIn(0f, wv.width.toFloat())
        val localY = (cursorY - webContainer.top + 6f).coerceIn(0f, wv.height.toFloat())
        val downTime = SystemClock.uptimeMillis()
        val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, localX, localY, 0)
        val upEvent = MotionEvent.obtain(downTime, downTime + 45, MotionEvent.ACTION_UP, localX, localY, 0)
        wv.dispatchTouchEvent(downEvent)
        wv.dispatchTouchEvent(upEvent)
        downEvent.recycle()
        upEvent.recycle()

        // Visual click pulse on cursor
        tvCursorView.animate().scaleX(1.35f).scaleY(1.35f).setDuration(80).withEndAction {
            tvCursorView.animate().scaleX(1.0f).scaleY(1.0f).setDuration(80).start()
        }.start()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                if (chromeToolbar.visibility != View.VISIBLE) {
                    chromeToolbar.visibility = View.VISIBLE
                }
                exitCursorMode()
                btnMenu.requestFocus()
                showChromeMenuDialog()
                return true
            }

            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (customVideoView != null) {
                    customViewCallback?.onCustomViewHidden()
                    return true
                }
                if (chromeToolbar.visibility != View.VISIBLE) {
                    chromeToolbar.visibility = View.VISIBLE
                    exitCursorMode()
                    urlInput.requestFocus()
                    return true
                }
                val wv = currentTab()?.webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                    return true
                }
                if (tabs.size > 1) {
                    closeTab(activeTabIdx)
                    return true
                }
                finish()
                return true
            }

            // Virtual Mouse Cursor movement inside webpage
            if (mouseCursorEnabled && cursorActiveInPage && customVideoView == null) {
                val step = (24f + (event.repeatCount.coerceAtMost(8) * 10f))
                val wv = currentTab()?.webView
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        cursorX -= step
                        updateCursorPosition()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        cursorX += step
                        updateCursorPosition()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        val minY = webContainer.top.toFloat()
                        if (cursorY <= minY + 12f) {
                            if (wv != null && wv.scrollY > 0) {
                                wv.scrollBy(0, -140)
                            } else if (chromeToolbar.visibility == View.VISIBLE) {
                                exitCursorMode()
                                urlInput.requestFocus()
                            }
                        } else {
                            cursorY -= step
                            updateCursorPosition()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val maxY = (webContainer.bottom - 26).toFloat()
                        if (cursorY >= maxY - 12f) {
                            wv?.scrollBy(0, 140)
                        } else {
                            cursorY += step
                            updateCursorPosition()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        simulateClickAtCursor()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showToast(msg: String) {
        browserToast.text = msg
        browserToast.visibility = View.VISIBLE
        handler.removeCallbacks(hideToastRunnable)
        handler.postDelayed(hideToastRunnable, 2200L)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        tabs.forEach {
            try { it.webView.destroy() } catch (_: Exception) {}
        }
        tabs.clear()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_START_URL = "extra_start_url"
        private const val HOME_URL = "about:chrome-home"
        private const val MAX_TABS = 6
        private const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Redmi TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
