package com.phonetotv.phone

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream

class LiveCameraActivity : AppCompatActivity() {

    private lateinit var previewView: TextureView
    private lateinit var camStatusText: TextView
    private lateinit var camUrlText: TextView
    private lateinit var switchCamBtn: AppCompatButton
    private lateinit var flashCamBtn: AppCompatButton
    private lateinit var stopCamBtn: AppCompatButton

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null

    private var useFrontCamera: Boolean = false
    private var flashOn: Boolean = false
    private var sensorOrientation: Int = 90
    private var lastEncodedMs: Long = 0L

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openCamera()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_live_camera)

        previewView = findViewById(R.id.cameraPreview)
        camStatusText = findViewById(R.id.camStatusText)
        camUrlText = findViewById(R.id.camUrlText)
        switchCamBtn = findViewById(R.id.switchCamBtn)
        flashCamBtn = findViewById(R.id.flashCamBtn)
        stopCamBtn = findViewById(R.id.stopCamBtn)

        if (!MediaServerService.isRunning) {
            ContextCompat.startForegroundService(this, Intent(this, MediaServerService::class.java))
            MediaServerService.isRunning = true
        }

        val ip = MainActivity.getLocalWifiIp()
        camUrlText.text = "TV URL: http://$ip:${LocalMediaServer.PORT}/camera  •  Auto-opens on TV"

        switchCamBtn.setOnClickListener {
            useFrontCamera = !useFrontCamera
            flashOn = false
            updateFlashButton()
            closeCamera()
            openCamera()
        }

        flashCamBtn.setOnClickListener {
            if (useFrontCamera) {
                Toast.makeText(this, "Flash is only available on Back Camera", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            flashOn = !flashOn
            updateFlashButton()
            applyTorchMode()
        }

        stopCamBtn.setOnClickListener {
            finish()
        }

        updateFlashButton()
    }

    private fun updateFlashButton() {
        flashCamBtn.text = if (flashOn) "Flash: ON" else "Flash: OFF"
        camStatusText.text = if (useFrontCamera) {
            "LIVE ON TV • Front Camera"
        } else {
            "LIVE ON TV • Back Camera"
        }
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        CameraStreamHolder.isCameraStreaming = true
        CameraStreamHolder.isFrontCamera = useFrontCamera
        if (previewView.isAvailable) {
            openCamera()
        } else {
            previewView.surfaceTextureListener = textureListener
        }
    }

    override fun onPause() {
        closeCamera()
        stopBackgroundThread()
        CameraStreamHolder.clear()
        super.onPause()
    }

    private fun startBackgroundThread() {
        cameraThread = HandlerThread("LiveCameraThread").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun stopBackgroundThread() {
        try {
            cameraThread?.quitSafely()
            cameraThread?.join(500)
        } catch (_: Exception) {
        }
        cameraThread = null
        cameraHandler = null
    }

    private fun chooseCameraId(mgr: CameraManager): String? {
        val targetLens = if (useFrontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        for (id in mgr.cameraIdList) {
            val chars = mgr.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == targetLens) {
                sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                return id
            }
        }
        return mgr.cameraIdList.firstOrNull()
    }

    private fun chooseStreamSize(mgr: CameraManager, cameraId: String): Size {
        return try {
            val chars = mgr.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: return Size(960, 540)
            // Prefer ~960x540 or 1280x720 for crisp HD & ultra-low latency over Wi-Fi
            sizes.filter { it.width in 640..1280 && it.height in 360..720 }
                .maxByOrNull { it.width * it.height }
                ?: sizes.minByOrNull { kotlin.math.abs(it.width - 960) }
                ?: Size(640, 480)
        } catch (_: Exception) {
            Size(640, 480)
        }
    }

    private fun openCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Camera permission required", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = chooseCameraId(mgr) ?: return
            val streamSize = chooseStreamSize(mgr, cameraId)
            CameraStreamHolder.isFrontCamera = useFrontCamera
            CameraStreamHolder.isCameraStreaming = true

            imageReader?.close()
            imageReader = ImageReader.newInstance(
                streamSize.width,
                streamSize.height,
                ImageFormat.YUV_420_888,
                2
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        if (now - lastEncodedMs >= 55L) {
                            lastEncodedMs = now
                            encodeImageToJpeg(img)?.let { CameraStreamHolder.updateFrame(it) }
                        }
                    } catch (_: Exception) {
                    } finally {
                        img.close()
                    }
                }, cameraHandler)
            }

            mgr.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createCaptureSession(streamSize)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, cameraHandler)
        } catch (e: Exception) {
            Toast.makeText(this, "Camera error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(streamSize: Size) {
        val cam = cameraDevice ?: return
        val tex = previewView.surfaceTexture ?: return
        val readerSurface = imageReader?.surface ?: return
        tex.setDefaultBufferSize(streamSize.width, streamSize.height)
        val previewSurface = Surface(tex)

        try {
            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                addTarget(readerSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (!useFrontCamera && flashOn) {
                    set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                }
            }
            previewRequestBuilder = req

            cam.createCaptureSession(
                listOf(previewSurface, readerSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        try {
                            session.setRepeatingRequest(req.build(), null, cameraHandler)
                        } catch (_: Exception) {
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                },
                cameraHandler
            )
        } catch (_: Exception) {
        }
    }

    private fun applyTorchMode() {
        val req = previewRequestBuilder ?: return
        val session = captureSession ?: return
        try {
            req.set(
                CaptureRequest.FLASH_MODE,
                if (flashOn) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
            )
            session.setRepeatingRequest(req.build(), null, cameraHandler)
        } catch (_: Exception) {
        }
    }

    private fun closeCamera() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
    }

    private fun getDeviceRotationDegrees(): Int {
        @Suppress("DEPRECATION")
        return when (windowManager.defaultDisplay?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun encodeImageToJpeg(image: Image): ByteArray? {
        val w = image.width
        val h = image.height
        val nv21 = yuv420ToNv21(image)
        val rawOut = ByteArrayOutputStream()
        val yuv = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        yuv.compressToJpeg(Rect(0, 0, w, h), 82, rawOut)
        val rawBytes = rawOut.toByteArray()

        val deviceRot = getDeviceRotationDegrees()
        val rotDeg = if (useFrontCamera) {
            (sensorOrientation + deviceRot) % 360
        } else {
            (sensorOrientation - deviceRot + 360) % 360
        }

        if (rotDeg == 0 && !useFrontCamera) return rawBytes

        val srcBmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return rawBytes
        return try {
            val matrix = Matrix()
            if (rotDeg != 0) matrix.postRotate(rotDeg.toFloat())
            if (useFrontCamera) matrix.postScale(-1f, 1f)
            val rotated = Bitmap.createBitmap(srcBmp, 0, 0, srcBmp.width, srcBmp.height, matrix, true)
            try {
                val out = ByteArrayOutputStream()
                rotated.compress(Bitmap.CompressFormat.JPEG, 78, out)
                out.toByteArray()
            } finally {
                if (rotated !== srcBmp) rotated.recycle()
            }
        } finally {
            srcBmp.recycle()
        }
    }

    private fun yuv420ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 4
        val nv21 = ByteArray(ySize + uvSize * 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        var pos = 0
        if (yRowStride == width) {
            yBuffer.get(nv21, 0, ySize)
            pos = ySize
        } else {
            val row = ByteArray(yRowStride)
            for (r in 0 until height) {
                yBuffer.position(r * yRowStride)
                val len = minOf(yRowStride, yBuffer.remaining())
                yBuffer.get(row, 0, len)
                System.arraycopy(row, 0, nv21, pos, width)
                pos += width
            }
        }

        val chromaH = height / 2
        val chromaW = width / 2
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride

        for (r in 0 until chromaH) {
            val vRowStart = r * vRowStride
            val uRowStart = r * uRowStride
            for (c in 0 until chromaW) {
                nv21[pos++] = vBuffer.get(vRowStart + c * vPixelStride)
                nv21[pos++] = uBuffer.get(uRowStart + c * uPixelStride)
            }
        }
        return nv21
    }
}
