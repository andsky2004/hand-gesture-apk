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
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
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
    private var debugBadge: TextView? = null
    private var focusBoxView: View? = null
    private var focusBoxParams: WindowManager.LayoutParams? = null

    private var okStartTime = 0L
    private var hasTriggeredOk = false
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

        setupOverlays()
        startForegroundNotification()
        setupHandLandmarker()

        GestureAccessibilityService.instance?.onFocusBoxChanged = { rect ->
            updateFocusBox(rect)
        }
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

    private fun setupOverlays() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // 1. Lencana Status Mini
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

        // 2. Kotak Fokus Aplikasi (seperti seleksi keyboard)
        focusBoxView = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24f
                setColor(Color.parseColor("#2238BDF8"))
                setStroke(6, Color.parseColor("#38BDF8"))
            }
            visibility = View.GONE
        }
        focusBoxParams = WindowManager.LayoutParams(
            100,
            100,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        windowManager?.addView(focusBoxView, focusBoxParams)
    }

    private fun updateFocusBox(rect: Rect?) {
        mainHandler.post {
            val view = focusBoxView ?: return@post
            val params = focusBoxParams ?: return@post
            if (rect == null || rect.width() <= 0 || rect.height() <= 0) {
                view.visibility = View.GONE
                return@post
            }
            view.visibility = View.VISIBLE
            params.x = rect.left
            params.y = rect.top
            params.width = rect.width()
            params.height = rect.height()
            try {
                windowManager?.updateViewLayout(view, params)
            } catch (_: Exception) {}
        }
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
            .setContentText("1-5 Jari: Navigasi | OK 👌: Klik / Buka Aplikasi")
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
                        okStartTime = 0L
                        hasTriggeredOk = false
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

                    val thumbOpen = dist(lm[4], lm[13]) / palmSize > 0.72f
                    val okCircleRatio = dist(lm[4], lm[8]) / palmSize

                    // Deteksi Jari OK 👌: Jempol & telunjuk membentuk lingkaran (menempel),
                    // sementara jari tengah, manis, dan kelingking terbuka tegak!
                    val isOkGesture = okCircleRatio < 0.36f && middleOpen && ringOpen && pinkyOpen

                    val now = System.currentTimeMillis()
                    val acc = GestureAccessibilityService.instance
                    if (acc != null && acc.onFocusBoxChanged == null) {
                        acc.onFocusBoxChanged = { rect -> updateFocusBox(rect) }
                    }

                    // 1. GESTUR JARI OK 👌 (Tahan 0,5 detik -> Klik Kotak Fokus / Pause)
                    if (isOkGesture) {
                        navGestureFrames = 0
                        if (okStartTime == 0L) {
                            okStartTime = now
                            hasTriggeredOk = false
                        }
                        val holdDuration = now - okStartTime
                        if (holdDuration >= 500L && !hasTriggeredOk && now - lastActionTime > 650L) {
                            hasTriggeredOk = true
                            lastActionTime = now
                            updateBadge("AI: OK 👌 -> KLIK / BUKA")
                            acc?.clickFocusedOrCenter()
                        } else if (!hasTriggeredOk) {
                            updateBadge("AI: Tahan OK 👌...")
                        }
                        return@setResultListener
                    } else {
                        okStartTime = 0L
                        hasTriggeredOk = false
                    }

                    // 2. GESTUR NAVIGASI 1 - 5 JARI
                    val detectedGesture = when {
                        // 5 Jari terbuka -> Geser Kotak Fokus Maju / Swipe Kanan
                        indexOpen && middleOpen && ringOpen && pinkyOpen && thumbOpen -> "FIVE"
                        // 4 Jari (jempol terlipat) -> Geser Kotak Fokus Mundur / Swipe Kiri
                        indexOpen && middleOpen && ringOpen && pinkyOpen && !thumbOpen -> "FOUR"
                        // 3 Jari -> Back
                        indexOpen && middleOpen && ringOpen && !pinkyOpen -> "THREE"
                        // 2 Jari -> Scroll Atas
                        indexOpen && middleOpen && !ringOpen && !pinkyOpen -> "TWO"
                        // 1 Jari -> Scroll Bawah
                        indexOpen && !middleOpen && !ringOpen && !pinkyOpen -> "ONE"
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

                    if (navGestureFrames >= 3 && now - lastActionTime > 750L) {
                        lastActionTime = now
                        navGestureFrames = 0
                        when (detectedGesture) {
                            "FIVE" -> {
                                // Jika sedang di layar beranda (Launcher), pindah kotak fokus ikon; selain itu swipe kanan
                                if (isOnHomeScreen(acc)) {
                                    updateBadge("AI: 5 Jari -> Pilih Berikutnya")
                                    acc?.moveFocusNext()
                                } else {
                                    updateBadge("AI: 5 Jari -> SWIPE KANAN")
                                    acc?.swipeRight()
                                }
                            }
                            "FOUR" -> {
                                if (isOnHomeScreen(acc)) {
                                    updateBadge("AI: 4 Jari -> Pilih Sebelumnya")
                                    acc?.moveFocusPrev()
                                } else {
                                    updateBadge("AI: 4 Jari -> SWIPE KIRI")
                                    acc?.swipeLeft()
                                }
                            }
                            "THREE" -> {
                                updateBadge("AI: 3 Jari -> BACK")
                                acc?.performBack()
                            }
                            "TWO" -> {
                                updateBadge("AI: 2 Jari -> SCROLL ATAS")
                                acc?.scrollUp()
                            }
                            "ONE" -> {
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

    private fun isOnHomeScreen(acc: GestureAccessibilityService?): Boolean {
        val pkg = acc?.rootInActiveWindow?.packageName?.toString() ?: return false
        return pkg.contains("launcher", ignoreCase = true) || pkg.contains("home", ignoreCase = true)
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
            if (focusBoxView != null) windowManager?.removeView(focusBoxView)
        } catch (_: Exception) {}
        handLandmarker?.close()
        cameraExecutor.shutdown()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
