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
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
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
    private var debugBadge: TextView? = null

    private var pinchStartTime = 0L
    private var hasTriggeredPinch = false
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

        setupBadgeOverlay()
        startForegroundNotification()
        setupHandLandmarker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        startCamera()
        return START_STICKY
    }

    private fun getDeviceRotationDegrees(): Int {
        @Suppress("DEPRECATION")
        val rotation = windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        return when (rotation) {
            Surface.ROTATION_0 -> 270
            Surface.ROTATION_90 -> 0
            Surface.ROTATION_180 -> 90
            Surface.ROTATION_270 -> 180
            else -> 270
        }
    }

    private fun setupBadgeOverlay() {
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
            y = 80
        }
        windowManager?.addView(debugBadge, badgeParams)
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
            .setContentText("1-5 Jari: Navigasi | Cubit 0,5 dtk: Klik/Pause")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        startForeground(1, notification)
    }

    private fun dist(a: NormalizedLandmark, b: NormalizedLandmark): Float {
        return hypot((a.x() - b.x()).toDouble(), (a.y() - b.y()).toDouble()).toFloat()
    }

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
                        pinchStartTime = 0L
                        hasTriggeredPinch = false
                        navGestureFrames = 0
                        return@setResultListener
                    }

                    val lm = result.landmarks()[0]
                    val wrist = lm[0]
                    val palmSize = dist(wrist, lm[9]).coerceAtLeast(0.05f)

                    val indexOpen = isFingerExtended(wrist, lm[5], lm[6], lm[8])
                    val middleOpen = isFingerExtended(wrist, lm[9], lm[10], lm[12])
                    val ringOpen = isFingerExtended(wrist, lm[13], lm[14], lm[16])
                    val pinkyOpen = isFingerExtended(wrist, lm[17], lm[18], lm[20])

                    // Deteksi jempol terbuka (untuk membedakan 4 jari vs 5 jari)
                    val thumbOpen = dist(lm[4], lm[13]) / palmSize > 0.72f

                    // Deteksi cubit: ujung jempol (4) menempel rapat ke ujung telunjuk (8), sementara 3 jari lain terlipat
                    val pinchRatio = dist(lm[4], lm[8]) / palmSize
                    val isPinching = !middleOpen && !ringOpen && !pinkyOpen && pinchRatio < 0.34f

                    val now = System.currentTimeMillis()
                    val acc = GestureAccessibilityService.instance

                    // 1. PRIORITAS CUBIT JEMPOL + TELUNJUK (Tahan 0.5 detik -> Klik / Pause)
                    if (isPinching) {
                        navGestureFrames = 0
                        if (pinchStartTime == 0L) {
                            pinchStartTime = now
                            hasTriggeredPinch = false
                        }
                        val holdDuration = now - pinchStartTime
                        if (holdDuration >= 500L && !hasTriggeredPinch && now - lastActionTime > 600L) {
                            hasTriggeredPinch = true
                            lastActionTime = now
                            updateBadge("AI: CUBIT -> KLIK / PAUSE")
                            acc?.tapCenter()
                        } else if (!hasTriggeredPinch) {
                            updateBadge("AI: Tahan cubit...")
                        }
                        return@setResultListener
                    } else {
                        pinchStartTime = 0L
                        hasTriggeredPinch = false
                    }

                    // 2. GESTUR 1, 2, 3, 4, 5 JARI (Debounce 3 frame agar akurat)
                    val detectedGesture = when {
                        // 5 Jari (Semua terbuka termasuk jempol) -> Swipe Kanan
                        indexOpen && middleOpen && ringOpen && pinkyOpen && thumbOpen -> "SWIPE_RIGHT"
                        // 4 Jari (Telunjuk s/d Kelingking terbuka, jempol terlipat) -> Swipe Kiri
                        indexOpen && middleOpen && ringOpen && pinkyOpen && !thumbOpen -> "SWIPE_LEFT"
                        // 3 Jari (Telunjuk + Tengah + Manis) -> Back
                        indexOpen && middleOpen && ringOpen && !pinkyOpen -> "BACK"
                        // 2 Jari (Telunjuk + Tengah) -> Scroll Atas
                        indexOpen && middleOpen && !ringOpen && !pinkyOpen -> "SCROLL_UP"
                        // 1 Jari (Telunjuk saja) -> Scroll Bawah
                        indexOpen && !middleOpen && !ringOpen && !pinkyOpen -> "SCROLL_DOWN"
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
                            "SWIPE_RIGHT" -> {
                                updateBadge("AI: 5 Jari -> SWIPE KANAN")
                                acc?.swipeRight()
                            }
                            "SWIPE_LEFT" -> {
                                updateBadge("AI: 4 Jari -> SWIPE KIRI")
                                acc?.swipeLeft()
                            }
                            "BACK" -> {
                                updateBadge("AI: 3 Jari -> BACK")
                                acc?.performBack()
                            }
                            "SCROLL_UP" -> {
                                updateBadge("AI: 2 Jari -> SCROLL ATAS")
                                acc?.scrollUp()
                            }
                            "SCROLL_DOWN" -> {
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
            val rotation = getDeviceRotationDegrees()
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
            if (debugBadge != null) windowManager?.removeView(debugBadge)
        } catch (_: Exception) {}
        handLandmarker?.close()
        cameraExecutor.shutdown()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
