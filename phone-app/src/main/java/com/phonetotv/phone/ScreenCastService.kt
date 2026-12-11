package com.phonetotv.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream

class ScreenCastService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var displayManager: DisplayManager? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null

    // Reusable buffers to avoid per-frame GC stutter on phone
    private var reusableRawBitmap: Bitmap? = null
    private var reusableCropBitmap: Bitmap? = null
    private var reusableCropCanvas: Canvas? = null
    private val reusableBaos = ByteArrayOutputStream(160 * 1024)
    private val srcRect = Rect()
    private val dstRect = Rect()

    // Cached auto-crop rect (recomputed every 10 frames in landscape)
    private var cropFrameCounter: Int = 0
    private var cachedCropRect: Rect? = null

    @Volatile
    private var audioRunning: Boolean = false

    private var mutePhoneSpeaker: Boolean = true
    private var hdQuality: Boolean = true
    private var savedMusicVolume: Int = -1
    private var lastEncodeMs: Long = 0L
    private var lastRotCheckMs: Long = 0L
    private var lastRotation: Int = -1
    private var currentCapW: Int = 0
    private var currentCapH: Int = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCastAndSelf()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && ScreenCastHolder.isCasting && virtualDisplay != null) {
                captureHandler?.post { resizeVirtualDisplayIfNeeded() }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCastAndSelf()
            return START_NOT_STICKY
        }

        mutePhoneSpeaker = intent?.getBooleanExtra(EXTRA_MUTE_PHONE, true) ?: true
        hdQuality = intent?.getBooleanExtra(EXTRA_HD_QUALITY, true) ?: true

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopCastAndSelf()
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        startCapture(resultCode, resultData)
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, resultData: Intent) {
        releaseCaptureResources()

        val thread = HandlerThread("PhoneToTVScreenCast").apply { start() }
        captureThread = thread
        captureHandler = Handler(thread.looper)

        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager = dm
        dm.registerDisplayListener(displayListener, captureHandler)

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            stopCastAndSelf()
            return
        }
        mediaProjection = projection
        projection.registerCallback(projectionCallback, captureHandler)

        ScreenCastHolder.isCasting = true
        createInitialVirtualDisplay()
        startInternalAudioCapture(projection)
    }

    private fun getCurrentDisplayRotation(): Int {
        val dm = displayManager ?: (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
        return dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    }

    private fun getRealDisplayDimensions(): Triple<Int, Int, Int> {
        val dm = displayManager ?: (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val rotation = display?.rotation ?: Surface.ROTATION_0
        val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(160)

        var w: Int
        var h: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds = wm.maximumWindowMetrics.bounds
            w = bounds.width()
            h = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display?.getRealMetrics(metrics)
            w = metrics.widthPixels
            h = metrics.heightPixels
        }

        val isLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        if (isLandscape && w < h) {
            val tmp = w; w = h; h = tmp
        } else if (!isLandscape && w > h) {
            val tmp = w; w = h; h = tmp
        }
        lastRotation = rotation
        return Triple(w.coerceAtLeast(360), h.coerceAtLeast(360), dpi)
    }

    private fun computeCaptureSize(): Triple<Int, Int, Int> {
        val (rawW, rawH, dpi) = getRealDisplayDimensions()
        // Balanced crisp HD resolution for fast 25-30 FPS encoding + smooth TV decoding
        val maxSide = if (hdQuality) (if (rawW > rawH) 1600.0 else 1200.0) else (if (rawW > rawH) 1080.0 else 840.0)
        val scale = minOf(1.0, maxSide / maxOf(rawW, rawH).toDouble())
        val capW = ((rawW * scale).toInt() and 1.inv()).coerceAtLeast(320)
        val capH = ((rawH * scale).toInt() and 1.inv()).coerceAtLeast(320)
        return Triple(capW, capH, dpi)
    }

    private fun buildImageReader(capW: Int, capH: Int, handler: Handler): ImageReader {
        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r ->
            val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (now - lastRotCheckMs > 350L) {
                    lastRotCheckMs = now
                    val currentRot = getCurrentDisplayRotation()
                    if (currentRot != lastRotation) {
                        handler.post { resizeVirtualDisplayIfNeeded() }
                    }
                }

                // Target ~30 FPS (33ms interval) for smooth motion
                val minIntervalMs = if (hdQuality) 40L else 33L
                if (now - lastEncodeMs < minIntervalMs) return@setOnImageAvailableListener
                lastEncodeMs = now

                val imgW = image.width
                val imgH = image.height
                if (imgW <= 0 || imgH <= 0) return@setOnImageAvailableListener

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * imgW
                val paddedWidth = imgW + rowPadding / pixelStride

                var rawBmp = reusableRawBitmap
                if (rawBmp == null || rawBmp.isRecycled || rawBmp.width != paddedWidth || rawBmp.height != imgH) {
                    try { rawBmp?.recycle() } catch (_: Exception) {}
                    rawBmp = Bitmap.createBitmap(paddedWidth, imgH, Bitmap.Config.ARGB_8888)
                    reusableRawBitmap = rawBmp
                    cachedCropRect = null
                    cropFrameCounter = 0
                }
                rawBmp.copyPixelsFromBuffer(buffer)

                // Recompute black-border auto-crop every 10 frames in landscape
                val cropRect = if (imgW > imgH) {
                    if (cachedCropRect == null || cropFrameCounter % 10 == 0) {
                        cachedCropRect = detectBlackBorderCrop(rawBmp, imgW, imgH)
                    }
                    cropFrameCounter++
                    cachedCropRect
                } else {
                    cachedCropRect = null
                    null
                }

                val targetLeft = cropRect?.left ?: 0
                val targetTop = cropRect?.top ?: 0
                val targetW = cropRect?.width() ?: imgW
                val targetH = cropRect?.height() ?: imgH

                val bmpToEncode: Bitmap = if (targetLeft == 0 && targetTop == 0 && targetW == paddedWidth && targetH == imgH) {
                    rawBmp
                } else {
                    var cropBmp = reusableCropBitmap
                    if (cropBmp == null || cropBmp.isRecycled || cropBmp.width != targetW || cropBmp.height != targetH) {
                        try { cropBmp?.recycle() } catch (_: Exception) {}
                        cropBmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        reusableCropBitmap = cropBmp
                        reusableCropCanvas = Canvas(cropBmp)
                    }
                    srcRect.set(targetLeft, targetTop, targetLeft + targetW, targetTop + targetH)
                    dstRect.set(0, 0, targetW, targetH)
                    reusableCropCanvas?.drawBitmap(rawBmp, srcRect, dstRect, null)
                    cropBmp
                }

                reusableBaos.reset()
                val jpegQuality = if (hdQuality) 84 else 68
                bmpToEncode.compress(Bitmap.CompressFormat.JPEG, jpegQuality, reusableBaos)
                ScreenCastHolder.updateFrame(reusableBaos.toByteArray(), targetW, targetH)
            } catch (_: Exception) {
            } finally {
                try { image.close() } catch (_: Exception) {}
            }
        }, handler)
        return reader
    }

    private fun isDarkPixel(px: Int): Boolean {
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF
        return r < 18 && g < 18 && b < 18
    }

    private fun detectBlackBorderCrop(bmp: Bitmap, w: Int, h: Int): Rect? {
        if (w < 120 || h < 120) return null

        val ys = intArrayOf(h / 4, h / 2, (h * 3) / 4)
        val xs = intArrayOf(w / 4, w / 2, (w * 3) / 4)
        val step = 6

        var left = 0
        while (left < w / 3) {
            var allDark = true
            for (y in ys) {
                if (!isDarkPixel(bmp.getPixel(left, y))) { allDark = false; break }
            }
            if (!allDark) break
            left += step
        }

        var right = w - 1
        while (right > (w * 2) / 3) {
            var allDark = true
            for (y in ys) {
                if (!isDarkPixel(bmp.getPixel(right, y))) { allDark = false; break }
            }
            if (!allDark) break
            right -= step
        }

        var top = 0
        while (top < h / 3) {
            var allDark = true
            for (x in xs) {
                if (!isDarkPixel(bmp.getPixel(x, top))) { allDark = false; break }
            }
            if (!allDark) break
            top += step
        }

        var bottom = h - 1
        while (bottom > (h * 2) / 3) {
            var allDark = true
            for (x in xs) {
                if (!isDarkPixel(bmp.getPixel(x, bottom))) { allDark = false; break }
            }
            if (!allDark) break
            bottom -= step
        }

        val cropW = (right - left + 1) and 1.inv()
        val cropH = (bottom - top + 1) and 1.inv()
        val hasRealBorder = left >= 10 || (w - 1 - right) >= 10 || top >= 10 || (h - 1 - bottom) >= 10
        if (!hasRealBorder || cropW < (w * 45) / 100 || cropH < (h * 45) / 100) {
            return null
        }
        return Rect(left, top, left + cropW, top + cropH)
    }

    // Called ONCE per MediaProjection token (Android 14/15 forbids calling createVirtualDisplay twice!)
    private fun createInitialVirtualDisplay() {
        val projection = mediaProjection ?: return
        val handler = captureHandler ?: return

        val (capW, capH, dpi) = computeCaptureSize()
        currentCapW = capW
        currentCapH = capH

        val reader = buildImageReader(capW, capH, handler)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "PhoneToTVCast",
            capW,
            capH,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun resizeVirtualDisplayIfNeeded() {
        val vd = virtualDisplay ?: return
        val handler = captureHandler ?: return

        val (newW, newH, dpi) = computeCaptureSize()
        if (newW == currentCapW && newH == currentCapH) return

        try {
            val oldReader = imageReader
            val newReader = buildImageReader(newW, newH, handler)
            currentCapW = newW
            currentCapH = newH
            cachedCropRect = null
            cropFrameCounter = 0
            imageReader = newReader
            vd.setSurface(newReader.surface)
            vd.resize(newW, newH, dpi)
            try { oldReader?.close() } catch (_: Exception) {}
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun startInternalAudioCapture(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3528)

            val recorder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return
            }

            audioRecord = recorder
            audioRunning = true
            ScreenCastHolder.isAudioActive = true
            recorder.startRecording()

            if (mutePhoneSpeaker) {
                mutePhoneMusicStream()
            }

            audioThread = Thread {
                val buf = ByteArray(3528)
                while (audioRunning && ScreenCastHolder.isCasting) {
                    val read = try {
                        recorder.read(buf, 0, buf.size)
                    } catch (_: Exception) {
                        -1
                    }
                    if (read > 0) {
                        ScreenCastHolder.pushAudio(buf.copyOf(read))
                    } else if (read < 0) {
                        break
                    }
                }
            }.apply {
                name = "PhoneToTVAudioCast"
                start()
            }
        } catch (_: Exception) {
            ScreenCastHolder.isAudioActive = false
        }
    }

    private fun mutePhoneMusicStream() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (cur > 0) {
                savedMusicVolume = cur
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            }
        } catch (_: Exception) {
        }
    }

    private fun restorePhoneMusicStream() {
        try {
            if (savedMusicVolume > 0) {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0)
                savedMusicVolume = -1
            }
        } catch (_: Exception) {
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (ScreenCastHolder.isCasting && virtualDisplay != null) {
            captureHandler?.post { resizeVirtualDisplayIfNeeded() }
        }
    }

    private fun stopCastAndSelf() {
        releaseCaptureResources()
        ScreenCastHolder.clear()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    private fun releaseCaptureResources() {
        audioRunning = false
        restorePhoneMusicStream()
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioThread?.interrupt() } catch (_: Exception) {}
        audioThread = null

        try { displayManager?.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        displayManager = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
        try { captureThread?.quitSafely() } catch (_: Exception) {}
        captureThread = null
        captureHandler = null
        try { reusableRawBitmap?.recycle() } catch (_: Exception) {}
        reusableRawBitmap = null
        try { reusableCropBitmap?.recycle() } catch (_: Exception) {}
        reusableCropBitmap = null
        reusableCropCanvas = null
        cachedCropRect = null
        currentCapW = 0
        currentCapH = 0
        lastRotation = -1
    }

    override fun onDestroy() {
        releaseCaptureResources()
        ScreenCastHolder.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Phone Screen Cast to TV",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Casting Screen & TV-Only Audio")
            .setContentText(if (hdQuality) "Original HD Quality active" else "Fast Smooth mode active")
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "phone_to_tv_cast_channel"
        const val NOTIF_ID = 1002
        const val AUDIO_SAMPLE_RATE = 44100
        const val ACTION_STOP = "com.phonetotv.phone.STOP_CAST"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_MUTE_PHONE = "mute_phone"
        const val EXTRA_HD_QUALITY = "hd_quality"
    }
}
