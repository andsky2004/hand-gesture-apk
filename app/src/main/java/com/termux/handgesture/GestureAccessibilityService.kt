package com.termux.handgesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

class GestureAccessibilityService : AccessibilityService() {

    companion object {
        var instance: GestureAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    fun scrollDown() {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels / 2f
        val startY = metrics.heightPixels * 0.75f
        val endY = metrics.heightPixels * 0.25f
        dispatchSwipe(x, startY, x, endY, 220L)
    }

    fun scrollUp() {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels / 2f
        val startY = metrics.heightPixels * 0.25f
        val endY = metrics.heightPixels * 0.75f
        dispatchSwipe(x, startY, x, endY, 220L)
    }

    fun swipeLeft() {
        val metrics = resources.displayMetrics
        val y = metrics.heightPixels / 2f
        val startX = metrics.widthPixels * 0.80f
        val endX = metrics.widthPixels * 0.20f
        dispatchSwipe(startX, y, endX, y, 220L)
    }

    fun swipeRight() {
        val metrics = resources.displayMetrics
        val y = metrics.heightPixels / 2f
        val startX = metrics.widthPixels * 0.20f
        val endX = metrics.widthPixels * 0.80f
        dispatchSwipe(startX, y, endX, y, 220L)
    }

    fun tapCenter() {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels / 2f
        val y = metrics.heightPixels / 2f
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    fun doubleTapCenter() {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels / 2f
        val y = metrics.heightPixels / 2f

        val path1 = Path().apply { moveTo(x, y) }
        val path2 = Path().apply { moveTo(x + 2f, y + 2f) }

        val stroke1 = GestureDescription.StrokeDescription(path1, 0L, 50L)
        val stroke2 = GestureDescription.StrokeDescription(path2, 110L, 50L)

        val gesture = GestureDescription.Builder()
            .addStroke(stroke1)
            .addStroke(stroke2)
            .build()
        dispatchGesture(gesture, null, null)
    }

    fun performBack() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    private fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }
}
