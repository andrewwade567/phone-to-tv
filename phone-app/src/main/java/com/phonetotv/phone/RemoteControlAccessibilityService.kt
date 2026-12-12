package com.phonetotv.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

class RemoteControlAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isEnabled = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No passive event inspection needed — only performs user-triggered TV remote gestures
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        isEnabled = false
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isEnabled = false
        instance = null
        super.onDestroy()
    }

    private fun getScreenSize(): Pair<Float, Float> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val b = wm.maximumWindowMetrics.bounds
            b.width().toFloat().coerceAtLeast(360f) to b.height().toFloat().coerceAtLeast(360f)
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels.toFloat().coerceAtLeast(360f) to dm.heightPixels.toFloat().coerceAtLeast(360f)
        }
    }

    fun performSwipe(next: Boolean): Boolean {
        val (w, h) = getScreenSize()
        val y = h * 0.50f
        val startX = if (next) w * 0.84f else w * 0.16f
        val endX = if (next) w * 0.16f else w * 0.84f
        val path = Path().apply {
            moveTo(startX, y)
            lineTo(endX, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 180L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performTapCenter(): Boolean {
        val (w, h) = getScreenSize()
        val path = Path().apply {
            moveTo(w * 0.50f, h * 0.50f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performBackAction(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    companion object {
        @Volatile
        var isEnabled: Boolean = false

        @Volatile
        private var instance: RemoteControlAccessibilityService? = null

        fun handleAction(action: String): Boolean {
            val svc = instance ?: return false
            return when (action) {
                "next" -> svc.performSwipe(next = true)
                "prev" -> svc.performSwipe(next = false)
                "tap" -> svc.performTapCenter()
                "back" -> svc.performBackAction()
                else -> false
            }
        }
    }
}
