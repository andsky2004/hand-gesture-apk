package com.termux.handgesture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Size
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
    private var cameraProvider: ProcessCameraProvider? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var debugBadge: TextView? = null

    private var okStartTime = 0L
    private var hasTriggeredOk = false

    private var thumbStartTime = 0L
    private var hasTriggeredThumb = false

    private var navGestureBuffer = ""
    private var navGestureFrames = 0
    private var lastActionTime = 0L

    // Variabel Optimasi Hemat Daya (Adaptive FPS & Screen State)
    private var lastProcessTime = 0L
    private var lastHandSeenTime = 0L
    private var isScreenLocked = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenLocked = true
                    stopCamera()
                }
                Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON -> {
                    if (isScreenLocked) {
                        isScreenLocked = false
                        startCamera()
                    }
                }
            }
        }
    }

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        lifecycleRegistry = LifecycleRegistry(this)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, filter)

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
            if (debugBadge?.text != msg) {
                debugBadge?.text = msg
            }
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
            .setContentTitle("Pemindai Tangan AI (Hemat Daya)")
            .setContentText("1-5 Jari | OK 👌: Pause | Jempol 👍: Like")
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
                    val now = System.currentTimeMillis()

                    if (result.landmarks().isEmpty()) {
                        updateBadge("AI: Siaga (Hemat Daya)")
                        okStartTime = 0L
                        hasTriggeredOk = false
                        thumbStartTime = 0L
                        hasTriggeredThumb = false
                        navGestureFrames = 0
                        return@setResultListener
                    }

                    // Tandai tangan aktif agar masuk mode responsif
                    lastHandSeenTime = now

                    val lm = result.landmarks()[0]
                    val wrist = lm[0]
                    val palmSize = dist(wrist, lm[9]).coerceAtLeast(0.05f)

                    val indexOpen = isFingerExtended(wrist, lm[5], lm[6], lm[8])
                    val middleOpen = isFingerExtended(wrist, lm[9], lm[10], lm[12])
                    val ringOpen = isFingerExtended(wrist, lm[13], lm[14], lm[16])
                    val pinkyOpen = isFingerExtended(wrist, lm[17], lm[18], lm[20])

                    val thumbOpen = dist(lm[4], lm[13]) / palmSize > 0.72f
                    val thumbExtendedOut = dist(lm[4], lm[5]) / palmSize > 0.62f && dist(lm[4], wrist) > dist(lm[2], wrist) * 1.15f

                    val okCircleRatio = dist(lm[4], lm[8]) / palmSize
                    val isOkGesture = okCircleRatio < 0.36f && middleOpen && ringOpen && pinkyOpen
                    val isThumbsUp = !indexOpen && !middleOpen && !ringOpen && !pinkyOpen && thumbExtendedOut

                    val acc = GestureAccessibilityService.instance

                    // 1. GESTUR JARI OK 👌 (Tahan 0,5 detik -> Klik / Pause 1x)
                    if (isOkGesture) {
                        navGestureFrames = 0
                        thumbStartTime = 0L
                        hasTriggeredThumb = false
                        if (okStartTime == 0L) {
                            okStartTime = now
                            hasTriggeredOk = false
                        }
                        val holdDuration = now - okStartTime
                        if (holdDuration >= 500L && !hasTriggeredOk && now - lastActionTime > 600L) {
                            hasTriggeredOk = true
                            lastActionTime = now
                            updateBadge("AI: OK 👌 -> KLIK / PAUSE")
                            acc?.tapCenter()
                        } else if (!hasTriggeredOk) {
                            updateBadge("AI: Tahan OK 👌...")
                        }
                        return@setResultListener
                    } else {
                        okStartTime = 0L
                        hasTriggeredOk = false
                    }

                    // 2. GESTUR JEMPOL SAJA 👍 (Tahan 0,4 detik -> Double Tap / Like ❤️)
                    if (isThumbsUp) {
                        navGestureFrames = 0
                        if (thumbStartTime == 0L) {
                            thumbStartTime = now
                            hasTriggeredThumb = false
                        }
                        val holdDuration = now - thumbStartTime
                        if (holdDuration >= 400L && !hasTriggeredThumb && now - lastActionTime > 700L) {
                            hasTriggeredThumb = true
                            lastActionTime = now
                            updateBadge("AI: Jempol 👍 -> LIKE ❤️")
                            acc?.doubleTapCenter()
                        } else if (!hasTriggeredThumb) {
                            updateBadge("AI: Tahan Jempol 👍...")
                        }
                        return@setResultListener
                    } else {
                        thumbStartTime = 0L
                        hasTriggeredThumb = false
                    }

                    // 3. GESTUR NAVIGASI 1 - 5 JARI
                    val detectedGesture = when {
                        indexOpen && middleOpen && ringOpen && pinkyOpen && thumbOpen -> "SWIPE_RIGHT"
                        indexOpen && middleOpen && ringOpen && pinkyOpen && !thumbOpen -> "SWIPE_LEFT"
                        indexOpen && middleOpen && ringOpen && !pinkyOpen -> "BACK"
                        indexOpen && middleOpen && !ringOpen && !pinkyOpen -> "SCROLL_UP"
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
                cameraProvider = cameraProviderFuture.get()
                @Suppress("DEPRECATION")
                val imageAnalysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(320, 240)) // Resolusi ringan = hemat baterai 75%
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    processImage(imageProxy)
                }

                val cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(this, cameraSelector, imageAnalysis)
                updateBadge("AI: Kamera aktif (Hemat Daya)")
            } catch (e: Exception) {
                updateBadge("Kamera Error: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        mainHandler.post {
            try {
                cameraProvider?.unbindAll()
            } catch (_: Exception) {}
        }
    }

    private fun processImage(imageProxy: ImageProxy) {
        try {
            val now = SystemClock.uptimeMillis()
            val wallNow = System.currentTimeMillis()

            // Adaptive FPS:
            // - Mode Aktif (tangan terlihat < 2 detik lalu): ~18 FPS (jeda 55ms)
            // - Mode Siaga (tidak ada tangan): ~5 FPS (jeda 190ms) untuk hemat baterai
            val isHandActive = (wallNow - lastHandSeenTime) < 2000L
            val minInterval = if (isHandActive) 55L else 190L

            if (now - lastProcessTime < minInterval) {
                return
            }
            lastProcessTime = now

            val rawBitmap = imageProxy.toBitmap()
            val rotation = getDeviceRotationDegrees()
            val finalBitmap = if (rotation != 0) {
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, false)
            } else {
                rawBitmap
            }
            val mpImage = BitmapImageBuilder(finalBitmap).build()
            handLandmarker?.detectAsync(mpImage, now)
        } catch (_: Exception) {
        } finally {
            imageProxy.close()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {}
        stopCamera()
        try {
            if (debugBadge != null) windowManager?.removeView(debugBadge)
        } catch (_: Exception) {}
        handLandmarker?.close()
        cameraExecutor.shutdown()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
