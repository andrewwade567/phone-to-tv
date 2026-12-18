package com.phonetotv.tv

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

@OptIn(UnstableApi::class)
class VideoPlayerActivity : AppCompatActivity() {

    private lateinit var videoRoot: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var osdToast: TextView
    private lateinit var deleteVideoBtn: AppCompatButton
    private lateinit var seekOverlayLeft: LinearLayout
    private lateinit var seekOverlayRight: LinearLayout
    private lateinit var seekLeftArrow1: TextView
    private lateinit var seekLeftArrow2: TextView
    private lateinit var seekLeftText: TextView
    private lateinit var seekRightArrow1: TextView
    private lateinit var seekRightArrow2: TextView
    private lateinit var seekRightText: TextView
    private var videoNames: MutableList<String> = mutableListOf()
    private var player: ExoPlayer? = null
    private var videoUrls: MutableList<String> = mutableListOf()
    private var lastTrackedIndex: Int = 0
    private var pendingResumePosMs: Long = 0L
    private var hasReadyPlayback: Boolean = false
    private var currentVideoHost: String = ""
    private var waitingForReconnect: Boolean = false
    private var lastKnownGoodPosMs: Long = 0L
    private var lastHostSwitchAtMs: Long = 0L
    private var controllerNavMode: Boolean = false
    private var hasPlayedEntryAnim: Boolean = false
    private var hasRenderedFirstFrameForItem: Boolean = false
    private var currentBoundsFraction: Float = 0.50f
    private var isClosing: Boolean = false
    private var sizeAnimator: ValueAnimator? = null

    private val resumePrefs by lazy { getSharedPreferences("video_resume_prefs", Context.MODE_PRIVATE) }
    private val appPrefs by lazy { getSharedPreferences("phone_to_tv_prefs", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val hideToastRunnable = Runnable { osdToast.visibility = View.GONE }
    private val hideLeftSeekRunnable = Runnable { hideSeekPill(isForward = false) }
    private val hideRightSeekRunnable = Runnable { hideSeekPill(isForward = true) }
    private val saveProgressRunnable = object : Runnable {
        override fun run() {
            saveCurrentPosition(sync = false)
            handler.postDelayed(this, 2500L)
        }
    }

    private val resizeModes = listOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT to "Screen: Fit",
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "Screen: Full Zoom",
        AspectRatioFrameLayout.RESIZE_MODE_FILL to "Screen: Stretch"
    )
    private var resizeIdx = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
        }
        setContentView(R.layout.activity_video_player)
        enableImmersiveFullscreen()

        videoRoot = findViewById(R.id.videoRoot)
        playerView = findViewById(R.id.playerView)
        osdToast = findViewById(R.id.osdToast)
        deleteVideoBtn = findViewById(R.id.deleteVideoBtn)
        seekOverlayLeft = findViewById(R.id.seekOverlayLeft)
        seekOverlayRight = findViewById(R.id.seekOverlayRight)
        seekLeftArrow1 = findViewById(R.id.seekLeftArrow1)
        seekLeftArrow2 = findViewById(R.id.seekLeftArrow2)
        seekLeftText = findViewById(R.id.seekLeftText)
        seekRightArrow1 = findViewById(R.id.seekRightArrow1)
        seekRightArrow2 = findViewById(R.id.seekRightArrow2)
        seekRightText = findViewById(R.id.seekRightText)

        setupDeleteVideoButton()

        // Start visibly at half screen (50%) on hardware SurfaceView, then slowly expand to fullscreen
        prepareHalfScreenStart()

        val urlsJson = intent.getStringExtra(EXTRA_URLS) ?: "[]"
        val namesJson = intent.getStringExtra(EXTRA_NAMES) ?: "[]"
        val startIdx = intent.getIntExtra(EXTRA_INDEX, 0)
        try {
            val nArr = JSONArray(namesJson)
            for (i in 0 until nArr.length()) videoNames.add(nArr.getString(i))
        } catch (_: Exception) {}
        initPlayer(urlsJson, startIdx)

        MainActivity.onPhoneHostChangedListener = { newIp, newPort, forceReconnect ->
            runOnUiThread {
                val newHost = "$newIp:$newPort"
                if (newHost != currentVideoHost || waitingForReconnect || forceReconnect) {
                    reconnectToNewHost(newHost)
                }
            }
        }
    }

    private fun setPlayerBoundsFraction(fraction: Float) {
        currentBoundsFraction = fraction.coerceIn(0.50f, 1.0f)
        val rootW = videoRoot.width
        val rootH = videoRoot.height
        if (rootW <= 0 || rootH <= 0) return
        val lp = (playerView.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        lp.gravity = Gravity.CENTER
        if (currentBoundsFraction >= 0.999f) {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
        } else {
            lp.width = (rootW * currentBoundsFraction).toInt().coerceAtLeast(1)
            lp.height = (rootH * currentBoundsFraction).toInt().coerceAtLeast(1)
        }
        playerView.layoutParams = lp
    }

    private fun prepareHalfScreenStart() {
        hasPlayedEntryAnim = false
        hasRenderedFirstFrameForItem = false
        sizeAnimator?.cancel()
        sizeAnimator = null
        videoRoot.post {
            if (!hasPlayedEntryAnim && !isClosing) {
                setPlayerBoundsFraction(0.50f)
            }
        }
    }

    private fun tryStartExpandAfterPlaybackBegins() {
        val exo = player ?: return
        if (hasPlayedEntryAnim || isClosing) return
        if (!hasRenderedFirstFrameForItem || !exo.isPlaying) return
        runFullscreenExpandAnim()
    }

    private fun runFullscreenExpandAnim() {
        if (hasPlayedEntryAnim || isClosing) return
        hasPlayedEntryAnim = true
        videoRoot.post {
            if (isClosing) return@post
            val rootW = videoRoot.width
            val rootH = videoRoot.height
            if (rootW <= 0 || rootH <= 0) return@post

            setPlayerBoundsFraction(0.50f)
            sizeAnimator?.cancel()
            sizeAnimator = ValueAnimator.ofFloat(0.50f, 1.0f).apply {
                startDelay = 250L
                duration = 10_000L
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { anim ->
                    if (!isClosing) {
                        setPlayerBoundsFraction(anim.animatedValue as Float)
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (!isClosing) {
                            setPlayerBoundsFraction(1.0f)
                        }
                    }
                })
                start()
            }
        }
    }

    private fun animateExitAndFinish() {
        if (isClosing) return
        isClosing = true
        saveCurrentPosition(sync = true)
        playerView.hideController()
        player?.pause()
        sizeAnimator?.cancel()

        val rootW = videoRoot.width
        val rootH = videoRoot.height
        val startFrac = currentBoundsFraction.coerceIn(0.50f, 1.0f)
        if (rootW <= 0 || rootH <= 0 || startFrac <= 0.52f) {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
            return
        }
        sizeAnimator = ValueAnimator.ofFloat(startFrac, 0.50f).apply {
            duration = 280L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                setPlayerBoundsFraction(anim.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    finish()
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                }
            })
            start()
        }
    }

    private fun extractHostPort(url: String): String {
        return try {
            val u = Uri.parse(url)
            val h = u.host ?: ""
            val p = if (u.port > 0) u.port else 8080
            if (h.isNotEmpty()) "$h:$p" else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun rewriteUrlHost(url: String, newHostPort: String): String {
        return try {
            val u = Uri.parse(url)
            val path = u.encodedPath ?: ""
            val query = u.encodedQuery
            if (query != null) "http://$newHostPort$path?$query" else "http://$newHostPort$path"
        } catch (_: Exception) {
            url
        }
    }

    private fun reconnectToNewHost(newHostPort: String) {
        val exo = player ?: return
        if (videoUrls.isEmpty()) return
        val now = System.currentTimeMillis()
        if (newHostPort == currentVideoHost && !waitingForReconnect && (now - lastHostSwitchAtMs < 3000L)) {
            return
        }
        if (now - lastHostSwitchAtMs < 1800L && newHostPort == currentVideoHost) {
            return
        }
        lastHostSwitchAtMs = now

        val idx = exo.currentMediaItemIndex.coerceIn(0, videoUrls.lastIndex)
        val livePos = if (hasReadyPlayback && exo.currentPosition >= 3_000L) exo.currentPosition else 0L
        val savedPos = getSavedPosition(videoUrls[idx])
        val resumeMs = maxOf(livePos, lastKnownGoodPosMs, savedPos)

        if (resumeMs >= 3_000L) {
            resumePrefs.edit().putLong(resumeKeyFor(videoUrls[idx]), resumeMs).commit()
        }

        val updatedUrls = videoUrls.map { rewriteUrlHost(it, newHostPort) }.toMutableList()
        val updatedItems = updatedUrls.map { MediaItem.fromUri(it) }

        videoUrls = updatedUrls
        currentVideoHost = newHostPort
        waitingForReconnect = false
        hasReadyPlayback = false
        pendingResumePosMs = resumeMs
        lastKnownGoodPosMs = resumeMs

        exo.setMediaItems(updatedItems, idx, resumeMs)
        exo.prepare()
        exo.playWhenReady = true

        val label = if (resumeMs >= 3_000L) {
            "Wi-Fi switched • Resuming at ${fmtMs(resumeMs)}"
        } else {
            "Wi-Fi switched • Reconnected"
        }
        showOsd(label, durationMs = 2600L)
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun resumeKeyFor(url: String): String {
        val path = try { Uri.parse(url).path } catch (_: Exception) { null }
        return "pos_" + (if (!path.isNullOrEmpty()) path else url)
    }

    private fun updateLastPlayedVideo(url: String) {
        try {
            val rawPath = Uri.parse(url).path ?: return
            if (rawPath.startsWith("/media/")) {
                val rel = rawPath.removePrefix("/media/")
                val folder = if (rel.contains("/")) rel.substringBeforeLast("/") else ""
                appPrefs.edit()
                    .putString("last_media_folder", folder)
                    .putString("last_media_type", "video")
                    .putString("last_media_path", rel)
                    .apply()
            }
        } catch (_: Exception) {
        }
    }

    private fun getSavedPosition(url: String): Long {
        val pos = resumePrefs.getLong(resumeKeyFor(url), 0L)
        return if (pos >= 3_000L) pos else 0L
    }

    private fun clearSavedPosition(url: String) {
        resumePrefs.edit().remove(resumeKeyFor(url)).commit()
    }

    private fun saveCurrentPosition(sync: Boolean) {
        val exo = player ?: return
        if (!hasReadyPlayback) return
        val idx = exo.currentMediaItemIndex
        if (idx !in videoUrls.indices) return
        val pos = exo.currentPosition
        val dur = exo.duration
        val key = resumeKeyFor(videoUrls[idx])

        // Only clear if actually near the end; NEVER overwrite a saved position with 0 during startup/buffering
        if (dur > 10_000L && pos >= dur - 5_000L) {
            lastKnownGoodPosMs = 0L
            val ed = resumePrefs.edit().remove(key)
            if (sync) ed.commit() else ed.apply()
        } else if (pos >= 3_000L) {
            lastKnownGoodPosMs = pos
            val ed = resumePrefs.edit().putLong(key, pos)
            if (sync) ed.commit() else ed.apply()
        }
    }

    private fun setupDeleteVideoButton() {
        val applyStyle: (Boolean) -> Unit = { focused ->
            val bg = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(if (focused) Color.parseColor("#DC2626") else Color.parseColor("#CC991B1B"))
                if (focused) setStroke(5, Color.parseColor("#FACC15"))
                else setStroke(2, Color.parseColor("#FCA5A5"))
            }
            deleteVideoBtn.background = bg
        }
        applyStyle(false)
        deleteVideoBtn.setOnFocusChangeListener { v, hasFocus ->
            applyStyle(hasFocus)
            v.animate()
                .scaleX(if (hasFocus) 1.08f else 1.0f)
                .scaleY(if (hasFocus) 1.08f else 1.0f)
                .setDuration(100)
                .start()
        }
        deleteVideoBtn.setOnClickListener {
            confirmDeleteCurrentVideo()
        }
    }

    private fun confirmDeleteCurrentVideo() {
        val exo = player ?: return
        val idx = exo.currentMediaItemIndex
        if (idx !in videoUrls.indices) return
        val targetUrl = videoUrls[idx]
        val rawPath = try { Uri.parse(targetUrl).path ?: "" } catch (_: Exception) { "" }
        if (!rawPath.startsWith("/media/")) {
            showOsd("Cannot delete this item")
            return
        }
        val relPath = rawPath.removePrefix("/media/")
        val fileName = videoNames.getOrNull(idx) ?: relPath.substringAfterLast("/")

        exo.pause()
        playerView.controllerShowTimeoutMs = 0

        val dialog = AlertDialog.Builder(this)
            .setTitle("Delete Video from Phone?")
            .setMessage("$fileName\n\nThis will permanently delete this video from your mobile phone.")
            .setNegativeButton("Cancel") { d, _ ->
                d.dismiss()
                playerView.controllerShowTimeoutMs = 6000
                playerView.showController()
            }
            .setPositiveButton("Yes, Delete") { d, _ ->
                d.dismiss()
                executeDeleteVideo(idx, targetUrl, relPath)
            }
            .setOnCancelListener {
                playerView.controllerShowTimeoutMs = 6000
            }
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
    }

    private fun executeDeleteVideo(idx: Int, targetUrl: String, relPath: String) {
        val exo = player ?: return
        val host = extractHostPort(targetUrl).ifEmpty { currentVideoHost }
        if (host.isEmpty()) {
            showOsd("Phone server not connected")
            return
        }
        // Release active HTTP stream to the file before deleting on phone
        exo.stop()
        showOsd("Deleting from phone...", durationMs = 3000L)

        Thread {
            var ok = false
            var errMsg = "Delete failed"
            try {
                val encoded = URLEncoder.encode(relPath, "UTF-8")
                val conn = (URL("http://$host/api/delete?path=$encoded").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 4000
                }
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    ok = json.optBoolean("ok", false)
                    if (!ok) errMsg = json.optString("error", errMsg)
                }
            } catch (e: Exception) {
                errMsg = e.message ?: "Connection error"
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (ok) {
                    clearSavedPosition(targetUrl)
                    MainActivity.needsGalleryRefreshOnResume = true
                    if (idx in videoUrls.indices) videoUrls.removeAt(idx)
                    if (idx in videoNames.indices) videoNames.removeAt(idx)
                    controllerNavMode = false
                    deleteVideoBtn.visibility = View.GONE
                    showOsd("Deleted from phone!", durationMs = 2200L)

                    if (videoUrls.isEmpty()) {
                        appPrefs.edit().remove("last_media_path").apply()
                        finish()
                    } else {
                        val nextIdx = idx.coerceAtMost(videoUrls.lastIndex)
                        lastTrackedIndex = nextIdx
                        lastKnownGoodPosMs = 0L
                        updateLastPlayedVideo(videoUrls[nextIdx])
                        val items = videoUrls.map { MediaItem.fromUri(it) }
                        val saved = getSavedPosition(videoUrls[nextIdx])
                        pendingResumePosMs = saved
                        prepareHalfScreenStart()
                        exo.setMediaItems(items, nextIdx, saved)
                        exo.prepare()
                        exo.playWhenReady = true
                        playerView.controllerShowTimeoutMs = 2500
                        playerView.hideController()
                    }
                } else {
                    showOsd(errMsg, durationMs = 2600L)
                    // Restore playback of the same item since delete did not succeed
                    exo.prepare()
                    playerView.controllerShowTimeoutMs = 6000
                }
            }
        }.start()
    }

    private fun setupControllerFocusHighlights() {
        val ids = intArrayOf(
            androidx.media3.ui.R.id.exo_settings,
            androidx.media3.ui.R.id.exo_play_pause,
            androidx.media3.ui.R.id.exo_prev,
            androidx.media3.ui.R.id.exo_next,
            androidx.media3.ui.R.id.exo_rew,
            androidx.media3.ui.R.id.exo_ffwd
        )
        for (id in ids) {
            val btn = playerView.findViewById<View>(id) ?: continue
            btn.isFocusable = true
            btn.nextFocusUpId = R.id.deleteVideoBtn
            btn.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    val bg = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#66FACC15"))
                        setStroke(4, Color.parseColor("#FACC15"))
                    }
                    v.background = bg
                    v.animate().scaleX(1.25f).scaleY(1.25f).setDuration(100).start()
                } else {
                    v.background = null
                    v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(100).start()
                }
            }
        }
    }

    private fun openControlsAndFocusSettings() {
        controllerNavMode = true
        deleteVideoBtn.visibility = View.VISIBLE
        deleteVideoBtn.nextFocusDownId = androidx.media3.ui.R.id.exo_settings
        playerView.controllerShowTimeoutMs = 6000
        playerView.showController()
        playerView.post {
            setupControllerFocusHighlights()
            val settingsBtn = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_settings)
            if (settingsBtn != null && settingsBtn.visibility == View.VISIBLE) {
                settingsBtn.isFocusable = true
                settingsBtn.requestFocus()
            }
        }
        showOsd("Controls Open • OK: Settings | Up: Delete Video", durationMs = 2400L)
    }

    private fun initPlayer(urlsJson: String, startIdx: Int) {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 45_000, 1_000, 2_000)
            .build()

        val exo = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()

        val arr = JSONArray(urlsJson)
        val urls = mutableListOf<String>()
        val items = mutableListOf<MediaItem>()
        for (i in 0 until arr.length()) {
            val u = arr.getString(i)
            urls.add(u)
            items.add(MediaItem.fromUri(u))
        }
        videoUrls = urls
        currentVideoHost = urls.firstOrNull()?.let { extractHostPort(it) } ?: ""

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    hasReadyPlayback = true
                    waitingForReconnect = false
                    if (pendingResumePosMs > 3_000L) {
                        val target = pendingResumePosMs
                        pendingResumePosMs = 0L
                        val dur = exo.duration
                        val safeTarget = if (dur > 0L) target.coerceAtMost((dur - 3_000L).coerceAtLeast(0L)) else target
                        if (safeTarget > 3_000L && kotlin.math.abs(exo.currentPosition - safeTarget) > 2_000L) {
                            exo.seekTo(safeTarget)
                        }
                        lastKnownGoodPosMs = safeTarget
                        showOsd("Resumed at ${fmtMs(safeTarget)}")
                    }
                } else if (playbackState == Player.STATE_ENDED) {
                    val idx = exo.currentMediaItemIndex
                    if (idx in videoUrls.indices) {
                        clearSavedPosition(videoUrls[idx])
                    }
                }
            }

            override fun onRenderedFirstFrame() {
                hasRenderedFirstFrameForItem = true
                tryStartExpandAfterPlaybackBegins()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    tryStartExpandAfterPlaybackBegins()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                saveCurrentPosition(sync = true)
                waitingForReconnect = true
                showOsd("Wi-Fi changed • Waiting for phone to reconnect...", durationMs = 10_000L)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val newIdx = exo.currentMediaItemIndex
                if (newIdx != lastTrackedIndex && newIdx in videoUrls.indices) {
                    lastTrackedIndex = newIdx
                    lastKnownGoodPosMs = 0L
                    updateLastPlayedVideo(videoUrls[newIdx])
                    prepareHalfScreenStart()
                    val saved = getSavedPosition(videoUrls[newIdx])
                    if (saved > 3_000L) {
                        pendingResumePosMs = saved
                        lastKnownGoodPosMs = saved
                        exo.seekTo(saved)
                        showOsd("Resumed at ${fmtMs(saved)}")
                    }
                }
            }
        })

        if (items.isNotEmpty()) {
            val safeIdx = startIdx.coerceIn(0, items.lastIndex)
            lastTrackedIndex = safeIdx
            val savedPos = getSavedPosition(videoUrls[safeIdx])
            pendingResumePosMs = savedPos
            lastKnownGoodPosMs = savedPos
            exo.setMediaItems(items, safeIdx, savedPos)
            exo.prepare()
            exo.playWhenReady = true
            if (savedPos > 3_000L) {
                showOsd("Resuming at ${fmtMs(savedPos)}...")
            }
        }

        playerView.player = exo
        playerView.controllerShowTimeoutMs = 2500
        playerView.resizeMode = resizeModes[resizeIdx].first
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            if (visibility != View.VISIBLE) {
                controllerNavMode = false
                deleteVideoBtn.visibility = View.GONE
                playerView.controllerShowTimeoutMs = 2500
            } else {
                setupControllerFocusHighlights()
                if (controllerNavMode) deleteVideoBtn.visibility = View.VISIBLE
            }
        })
        player = exo
        handler.postDelayed(saveProgressRunnable, 2500L)
    }

    private fun showSeekPill(isForward: Boolean, targetMs: Long) {
        val pill = if (isForward) seekOverlayRight else seekOverlayLeft
        val otherPill = if (isForward) seekOverlayLeft else seekOverlayRight
        val label = if (isForward) seekRightText else seekLeftText
        val firstArrow = if (isForward) seekRightArrow1 else seekLeftArrow2
        val secondArrow = if (isForward) seekRightArrow2 else seekLeftArrow1
        val hideThis = if (isForward) hideRightSeekRunnable else hideLeftSeekRunnable
        val hideOther = if (isForward) hideLeftSeekRunnable else hideRightSeekRunnable

        handler.removeCallbacks(hideOther)
        otherPill.animate().cancel()
        otherPill.visibility = View.GONE

        label.text = if (isForward) "10s (${fmtMs(targetMs)})" else "-10s (${fmtMs(targetMs)})"

        val wasVisible = pill.visibility == View.VISIBLE && pill.alpha > 0.5f
        pill.animate().cancel()
        pill.visibility = View.VISIBLE
        if (!wasVisible) {
            pill.translationX = if (isForward) 90f else -90f
            pill.alpha = 0.25f
        }
        pill.animate()
            .translationX(0f)
            .alpha(1.0f)
            .setDuration(140L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        // Sequential double-chevron ripple animation (▶ ▶ or ◀ ◀)
        firstArrow.animate().cancel()
        secondArrow.animate().cancel()
        firstArrow.alpha = 0.35f
        secondArrow.alpha = 0.20f
        firstArrow.animate().alpha(1.0f).setDuration(140L).withEndAction {
            firstArrow.animate().alpha(0.55f).setDuration(220L).start()
        }.start()
        secondArrow.animate().alpha(1.0f).setStartDelay(95L).setDuration(160L).withEndAction {
            secondArrow.animate().alpha(0.45f).setDuration(220L).start()
        }.start()

        handler.removeCallbacks(hideThis)
        handler.postDelayed(hideThis, 700L)
    }

    private fun hideSeekPill(isForward: Boolean) {
        val pill = if (isForward) seekOverlayRight else seekOverlayLeft
        if (pill.visibility != View.VISIBLE) return
        pill.animate().cancel()
        pill.animate()
            .translationX(if (isForward) 110f else -110f)
            .alpha(0f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                pill.visibility = View.GONE
                pill.translationX = 0f
            }
            .start()
    }

    private fun showOsd(msg: String, durationMs: Long = 1600L) {
        osdToast.text = msg
        osdToast.visibility = View.VISIBLE
        handler.removeCallbacks(hideToastRunnable)
        handler.removeCallbacks(hideLeftSeekRunnable)
        handler.removeCallbacks(hideRightSeekRunnable)
        handler.postDelayed(hideToastRunnable, durationMs)
    }

    private fun fmtMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val exo = player
        if (event.action == KeyEvent.ACTION_DOWN && exo != null) {
            if (controllerNavMode) {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    controllerNavMode = false
                    deleteVideoBtn.visibility = View.GONE
                    playerView.hideController()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    val dur = exo.duration.coerceAtLeast(0L)
                    val target = if (dur > 0) (exo.currentPosition + 10_000L).coerceAtMost(dur) else exo.currentPosition + 10_000L
                    exo.seekTo(target)
                    lastKnownGoodPosMs = target
                    saveCurrentPosition(sync = true)
                    showSeekPill(isForward = true, targetMs = target)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    val target = (exo.currentPosition - 10_000L).coerceAtLeast(0L)
                    exo.seekTo(target)
                    lastKnownGoodPosMs = target
                    saveCurrentPosition(sync = true)
                    showSeekPill(isForward = false, targetMs = target)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (exo.isPlaying) {
                        exo.pause()
                        saveCurrentPosition(sync = true)
                        showOsd("Paused")
                    } else {
                        exo.play()
                        showOsd("Playing")
                    }
                    playerView.showController()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    resizeIdx = (resizeIdx + 1) % resizeModes.size
                    playerView.resizeMode = resizeModes[resizeIdx].first
                    showOsd(resizeModes[resizeIdx].second)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                    openControlsAndFocusSettings()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    animateExitAndFinish()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        saveCurrentPosition(sync = true)
        super.onPause()
    }

    override fun onStop() {
        saveCurrentPosition(sync = true)
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        MainActivity.onPhoneHostChangedListener = null
        sizeAnimator?.cancel()
        sizeAnimator = null
        saveCurrentPosition(sync = true)
        handler.removeCallbacks(saveProgressRunnable)
        handler.removeCallbacks(hideToastRunnable)
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URLS = "extra_urls"
        const val EXTRA_NAMES = "extra_names"
        const val EXTRA_INDEX = "extra_index"
    }
}
