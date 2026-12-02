package com.termux.handgesture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.Executors
import kotlin.math.hypot

class HandTrackingService : Service(), LifecycleOwner {

    companion object {
        var isRunning = false
    }

    private lateinit var lifecycleRegistry: LifecycleRegistry
    private var handLandmarker: HandLandmarker? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var cursorView: View? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var debugBadge: TextView? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var cursorX = 540f
    private var cursorY = 1200f
    private var hasInitializedCursor = false

    // State stabilisasi gestur (debounce frame)
    private var wasPinchOpen = false
    private var pinchCloseFrames = 0
    private var navGestureBuffer = ""
    private var navGestureFrames = 0
    private var lastActionTime = 0L

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        lifecycleRegistry = LifecycleRegistry(this)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED

        val metrics = resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        cursorX = screenWidth / 2f
        cursorY = screenHeight / 2f

        setupOverlays()
        startForegroundNotification()
        setupHandLandmarker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        startCamera()
        return START_STICKY
    }

    private fun setupOverlays() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        debugBadge = TextView(this).apply {
            text = "AI: Menyiapkan..."
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#B30F172A"))
            setPadding(16, 8, 16, 8)
        }
        val badgeParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 100
        }
        windowManager?.addView(debugBadge, badgeParams)

        val size = 48
        cursorView = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#DD38BDF8"))
                setStroke(4, Color.WHITE)
            }
            visibility = View.GONE
        }
        cursorParams = WindowManager.LayoutParams(
            size,
            size,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cursorX.toInt()
            y = cursorY.toInt()
        }
        windowManager?.addView(cursorView, cursorParams)
    }

    private fun updateBadge(msg: String) {
        mainHandler.post {
            debugBadge?.text = msg
        }
    }

    private fun startForegroundNotification() {
        val channelId = "hand_gesture_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Pemindai Tangan AI",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Pemindai Tangan AI Aktif")
            .setContentText("Cubit: Kursor/Klik | 1 Jari: Bawah | 2 Jari: Atas | 3 Jari: Back")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        startForeground(1, notification)
    }

    private fun dist(a: NormalizedLandmark, b: NormalizedLandmark): Float {
        return hypot((a.x() - b.x()).toDouble(), (a.y() - b.y()).toDouble()).toFloat()
    }

    // Deteksi jari terbuka bebas rotasi (berdasarkan jarak radial dari pergelangan tangan)
    private fun isFingerExtended(
        wrist: NormalizedLandmark,
        mcp: NormalizedLandmark,
        pip: NormalizedLandmark,
        tip: NormalizedLandmark
    ): Boolean {
        val tipToWrist = dist(tip, wrist)
        val pipToWrist = dist(pip, wrist)
        val mcpToWrist = dist(mcp, wrist)
        return tipToWrist > pipToWrist * 1.12f && tipToWrist > mcpToWrist * 1.35f
    }

    // Memetakan zona nyaman kamera (15% - 85%) ke seluruh ujung layar (0% - 100%)
    private fun mapToScreen(normVal: Float, maxPixels: Int): Float {
        val minBound = 0.15f
        val maxBound = 0.85f
        val clamped = normVal.coerceIn(minBound, maxBound)
        val normalized = (clamped - minBound) / (maxBound - minBound)
        return normalized * maxPixels
    }

    private fun setupHandLandmarker() {
        try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath("hand_landmarker.task")
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.55f)
                .setMinHandPresenceConfidence(0.55f)
                .setMinTrackingConfidence(0.55f)
                .setResultListener { result, _ ->
                    if (result.landmarks().isEmpty()) {
                        updateBadge("AI: Arahkan tangan ke kamera")
                        hideCursor()
                        wasPinchOpen = false
                        hasInitializedCursor = false
                        pinchCloseFrames = 0
                        navGestureFrames = 0
                        return@setResultListener
                    }

                    val lm = result.landmarks()[0]
                    val wrist = lm[0]

                    // Ukuran referensi telapak tangan (pergelangan ke pangkal jari tengah)
                    val palmSize = dist(wrist, lm[9]).coerceAtLeast(0.05f)

                    val indexOpen = isFingerExtended(wrist, lm[5], lm[6], lm[8])
                    val middleOpen = isFingerExtended(wrist, lm[9], lm[10], lm[12])
                    val ringOpen = isFingerExtended(wrist, lm[13], lm[14], lm[16])
                    val pinkyOpen = isFingerExtended(wrist, lm[17], lm[18], lm[20])

                    // Rasio jarak cubit (ujung jempol [4] ke ujung telunjuk [8]) relatif terhadap telapak
                    val pinchRatio = dist(lm[4], lm[8]) / palmSize
                    val thumbExtended = dist(lm[4], lm[5]) / palmSize > 0.48f

                    val now = System.currentTimeMillis()
                    val acc = GestureAccessibilityService.instance

                    val threeFingersClosed = !middleOpen && !ringOpen && !pinkyOpen

                    // MODE KURSOR & KLIK (Cubit Jempol + Telunjuk)
                    if (threeFingersClosed && indexOpen && (thumbExtended || wasPinchOpen)) {
                        navGestureFrames = 0

                        // Titik tengah antara jempol dan telunjuk agar kursor tidak lompat saat mencubit
                        val anchorX = if (wasPinchOpen && pinchRatio < 0.42f) {
                            (lm[4].x() + lm[8].x()) * 0.5f
                        } else {
                            lm[8].x()
                        }
                        val anchorY = if (wasPinchOpen && pinchRatio < 0.42f) {
                            (lm[4].y() + lm[8].y()) * 0.5f
                        } else {
                            lm[8].y()
                        }

                        // Mirror X karena kamera depan
                        val targetX = mapToScreen(1f - anchorX, screenWidth)
                        val targetY = mapToScreen(anchorY, screenHeight)

                        if (!hasInitializedCursor) {
                            cursorX = targetX
                            cursorY = targetY
                            hasInitializedCursor = true
                        } else {
                            // Adaptive smoothing: lambat/stabil saat diam, cepat saat berpindah jauh
                            val moveDelta = hypot((targetX - cursorX).toDouble(), (targetY - cursorY).toDouble()).toFloat()
                            val alpha = (moveDelta / 220f).coerceIn(0.18f, 0.72f)
                            cursorX += (targetX - cursorX) * alpha
                            cursorY += (targetY - cursorY) * alpha
                        }

                        if (pinchRatio > 0.42f) {
                            wasPinchOpen = true
                            pinchCloseFrames = 0
                            showAndMoveCursor(cursorX, cursorY, isClicking = false)
                            updateBadge("AI: Kursor (${cursorX.toInt()}, ${cursorY.toInt()})")
                        } else if (wasPinchOpen && pinchRatio <= 0.34f) {
                            pinchCloseFrames++
                            showAndMoveCursor(cursorX, cursorY, isClicking = true)
                            if (pinchCloseFrames >= 2 && now - lastActionTime > 450L) {
                                wasPinchOpen = false
                                pinchCloseFrames = 0
                                lastActionTime = now
                                updateBadge("AI: KLIK!")
                                acc?.tapAt(cursorX, cursorY)
                            }
                        }
                        return@setResultListener
                    } else {
                        wasPinchOpen = false
                        hasInitializedCursor = false
                        pinchCloseFrames = 0
                        hideCursor()
                    }

                    // MODE NAVIGASI ( Butuh 3 frame konsisten agar 100% bebas salah deteksi )
                    val detectedGesture = when {
                        indexOpen && middleOpen && ringOpen && !pinkyOpen -> "BACK"
                        indexOpen && middleOpen && !ringOpen && !pinkyOpen -> "UP"
                        indexOpen && !middleOpen && !ringOpen && !pinkyOpen && !thumbExtended -> "DOWN"
                        else -> ""
                    }

                    if (detectedGesture.isEmpty()) {
                        navGestureBuffer = ""
                        navGestureFrames = 0
                        updateBadge("AI: Tangan siap")
                        return@setResultListener
                    }

                    if (detectedGesture == navGestureBuffer) {
                        navGestureFrames++
                    } else {
                        navGestureBuffer = detectedGesture
                        navGestureFrames = 1
                    }

                    if (navGestureFrames >= 3 && now - lastActionTime > 850L) {
                        lastActionTime = now
                        navGestureFrames = 0
                        when (detectedGesture) {
                            "BACK" -> {
                                updateBadge("AI: 3 Jari -> BACK")
                                acc?.performBack()
                            }
                            "UP" -> {
                                updateBadge("AI: 2 Jari -> SCROLL ATAS")
                                acc?.scrollUp()
                            }
                            "DOWN" -> {
                                updateBadge("AI: 1 Jari -> SCROLL BAWAH")
                                acc?.scrollDown()
                            }
                        }
                    }
                }
                .build()
            handLandmarker = HandLandmarker.createFromOptions(this, options)
        } catch (e: Exception) {
            updateBadge("Model Error: ${e.message}")
        }
    }

    private fun showAndMoveCursor(x: Float, y: Float, isClicking: Boolean) {
        mainHandler.post {
            val view = cursorView ?: return@post
            val params = cursorParams ?: return@post
            view.visibility = View.VISIBLE
            (view.background as? GradientDrawable)?.setColor(
                if (isClicking) Color.parseColor("#EE22C55E") else Color.parseColor("#DD38BDF8")
            )
            params.x = (x - 24).toInt()
            params.y = (y - 24).toInt()
            try {
                windowManager?.updateViewLayout(view, params)
            } catch (_: Exception) {}
        }
    }

    private fun hideCursor() {
        mainHandler.post {
            cursorView?.visibility = View.GONE
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()
                val imageAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    processImage(imageProxy)
                }

                val cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, cameraSelector, imageAnalysis)
                updateBadge("AI: Kamera aktif")
            } catch (e: Exception) {
                updateBadge("Kamera Error: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processImage(imageProxy: ImageProxy) {
        try {
            val rawBitmap = imageProxy.toBitmap()
            val rotation = imageProxy.imageInfo.rotationDegrees
            val finalBitmap = if (rotation != 0) {
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
            } else {
                rawBitmap
            }
            val mpImage = BitmapImageBuilder(finalBitmap).build()
            handLandmarker?.detectAsync(mpImage, SystemClock.uptimeMillis())
        } catch (e: Exception) {
            updateBadge("Frame Error: ${e.message}")
        } finally {
            imageProxy.close()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        try {
            if (cursorView != null) windowManager?.removeView(cursorView)
            if (debugBadge != null) windowManager?.removeView(debugBadge)
        } catch (_: Exception) {}
        handLandmarker?.close()
        cameraExecutor.shutdown()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
