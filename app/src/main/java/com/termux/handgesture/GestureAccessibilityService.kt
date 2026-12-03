package com.termux.handgesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class GestureAccessibilityService : AccessibilityService() {

    companion object {
        var instance: GestureAccessibilityService? = null
    }

    private var clickableNodes: List<AccessibilityNodeInfo> = emptyList()
    private var currentFocusIndex: Int = -1
    var onFocusBoxChanged: ((Rect?) -> Unit)? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Jika layar berubah/pindah halaman, reset kotak fokus agar tidak nyangkut di layar lama
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            clearFocusBox()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    fun clearFocusBox() {
        currentFocusIndex = -1
        clickableNodes = emptyList()
        onFocusBoxChanged?.invoke(null)
    }

    private fun refreshClickableNodes() {
        val root = rootInActiveWindow ?: return
        val list = mutableListOf<AccessibilityNodeInfo>()
        collectClickableNodes(root, list)
        // Urutkan dari atas ke bawah, lalu kiri ke kanan
        clickableNodes = list.sortedWith(compareBy({
            val r = Rect()
            it.getBoundsInScreen(r)
            r.top / 80
        }, {
            val r = Rect()
            it.getBoundsInScreen(r)
            r.left
        }))
    }

    private fun collectClickableNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null || !node.isVisibleToUser) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (node.isClickable && rect.width() > 30 && rect.height() > 30) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            collectClickableNodes(node.getChild(i), out)
        }
    }

    fun moveFocusNext() {
        refreshClickableNodes()
        if (clickableNodes.isEmpty()) return
        currentFocusIndex = (currentFocusIndex + 1) % clickableNodes.size
        notifyCurrentBounds()
    }

    fun moveFocusPrev() {
        refreshClickableNodes()
        if (clickableNodes.isEmpty()) return
        currentFocusIndex = if (currentFocusIndex <= 0) clickableNodes.size - 1 else currentFocusIndex - 1
        notifyCurrentBounds()
    }

    private fun notifyCurrentBounds() {
        if (currentFocusIndex in clickableNodes.indices) {
            val rect = Rect()
            clickableNodes[currentFocusIndex].getBoundsInScreen(rect)
            onFocusBoxChanged?.invoke(rect)
        } else {
            onFocusBoxChanged?.invoke(null)
        }
    }

    fun clickFocusedOrCenter() {
        if (currentFocusIndex in clickableNodes.indices) {
            val node = clickableNodes[currentFocusIndex]
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!clicked) {
                tapAt(rect.exactCenterX(), rect.exactCenterY())
            }
            clearFocusBox()
        } else {
            tapCenter()
        }
    }

    fun scrollDown() {
        clearFocusBox()
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels / 2f
        val startY = metrics.heightPixels * 0.75f
        val endY = metrics.heightPixels * 0.25f
        dispatchSwipe(x, startY, x, endY, 220L)
    }

    fun scrollUp() {
        clearFocusBox()
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels / 2f
        val startY = metrics.heightPixels * 0.25f
        val endY = metrics.heightPixels * 0.75f
        dispatchSwipe(x, startY, x, endY, 220L)
    }

    fun swipeLeft() {
        clearFocusBox()
        val metrics = resources.displayMetrics
        val y = metrics.heightPixels / 2f
        val startX = metrics.widthPixels * 0.80f
        val endX = metrics.widthPixels * 0.20f
        dispatchSwipe(startX, y, endX, y, 220L)
    }

    fun swipeRight() {
        clearFocusBox()
        val metrics = resources.displayMetrics
        val y = metrics.heightPixels / 2f
        val startX = metrics.widthPixels * 0.20f
        val endX = metrics.widthPixels * 0.80f
        dispatchSwipe(startX, y, endX, y, 220L)
    }

    fun tapCenter() {
        val metrics = resources.displayMetrics
        tapAt(metrics.widthPixels / 2f, metrics.heightPixels / 2f)
    }

    fun tapAt(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    fun performBack() {
        clearFocusBox()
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
