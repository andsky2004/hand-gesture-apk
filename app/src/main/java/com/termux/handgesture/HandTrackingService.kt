package com.termux.handgesture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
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

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var cursorX = 540f
    private var cursorY = 1200f

    private var wasPinchOpen = false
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

        setupCursorOverlay()
        startForegroundNotification()
        setupHandLandmarker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        startCamera()
        return START_STICKY
    }

    private fun setupCursorOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val size = 44

        cursorView = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#CC38BDF8"))
                setStroke(4, Color.WHITE)
            }
            visibility = View.GONE
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        cursorParams = WindowManager.LayoutParams(
            size,
            size,
            type,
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

    private fun startForegroundNotification() {
        val channelId = "hand_gesture_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Pemindai Tangan AI",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Pemindai Tangan AI Aktif")
            .setContentText("Cubit: Kursor/Klik | 1 Jari: Bawah | 2 Jari: Atas | 3 Jari: Back")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        startForeground(1, notification)
    }

    private fun setupHandLandmarker() {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath("hand_landmarker.task")
            .build()
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setResultListener { result, _ ->
                if (result.landmarks().isEmpty()) {
                    hideCursor()
                    wasPinchOpen = false
                    return@setResultListener
                }

                val lm = result.landmarks()[0]
                val indexOpen = lm[8].y() < lm[6].y()
                val middleOpen = lm[12].y() < lm[10].y()
                val ringOpen = lm[16].y() < lm[14].y()
                val pinkyOpen = lm[20].y() < lm[18].y()

                // Jarak ujung jempol (4) ke ujung telunjuk (8)
                val pinchDist = hypot(
                    (lm[4].x() - lm[8].x()).toDouble(),
                    (lm[4].y() - lm[8].y()).toDouble()
                ).toFloat()

                val now = System.currentTimeMillis()
                val acc = GestureAccessibilityService.instance

                // Mode Kursor & Klik: Jari manis & kelingking terlipat, jari tengah terlipat, telunjuk aktif
                val isPinchPose = indexOpen && !middleOpen && !ringOpen && !pinkyOpen

                if (isPinchPose && pinchDist > 0.085f) {
                    // Cubit Terbuka -> Tampilkan & Gerakkan Kursor (mirror X untuk kamera depan)
                    val targetX = ((1f - lm[8].x()) * screenWidth).coerceIn(0f, screenWidth.toFloat())
                    val targetY = (lm[8].y() * screenHeight).coerceIn(0f, screenHeight.toFloat())
                    cursorX = cursorX * 0.65f + targetX * 0.35f
                    cursorY = cursorY * 0.65f + targetY * 0.35f
                    showAndMoveCursor(cursorX, cursorY, isClicking = false)
                    wasPinchOpen = true
                    return@setResultListener
                } else if (wasPinchOpen && !middleOpen && !ringOpen && !pinkyOpen && pinchDist <= 0.065f) {
                    // Transisi dari Cubit Terbuka -> Cubit Tertutup => KLIK!
                    wasPinchOpen = false
                    showAndMoveCursor(cursorX, cursorY, isClicking = true)
                    if (now - lastActionTime > 500L) {
                        lastActionTime = now
                        acc?.tapAt(cursorX, cursorY)
                    }
                    return@setResultListener
                } else if (!isPinchPose) {
                    wasPinchOpen = false
                    hideCursor()
                }

                // Gestur Navigasi (Cooldown 900ms agar tidak terpencet beruntun)
                if (now - lastActionTime < 900L) return@setResultListener

                when {
                    // 3 Jari (Telunjuk + Tengah + Manis) -> Back 1 kali
                    indexOpen && middleOpen && ringOpen && !pinkyOpen -> {
                        lastActionTime = now
                        acc?.performBack()
                    }
                    // 2 Jari (Telunjuk + Tengah) -> Scroll Atas
                    indexOpen && middleOpen && !ringOpen && !pinkyOpen -> {
                        lastActionTime = now
                        acc?.scrollUp()
                    }
                    // 1 Jari (Telunjuk saja, saat tidak dalam mode cubit lebar) -> Scroll Bawah
                    indexOpen && !middleOpen && !ringOpen && !pinkyOpen && pinchDist <= 0.085f -> {
                        lastActionTime = now
                        acc?.scrollDown()
                    }
                }
            }
            .build()
        handLandmarker = HandLandmarker.createFromOptions(this, options)
    }

    private fun showAndMoveCursor(x: Float, y: Float, isClicking: Boolean) {
        mainHandler.post {
            val view = cursorView ?: return@post
            val params = cursorParams ?: return@post
            view.visibility = View.VISIBLE
            (view.background as? GradientDrawable)?.setColor(
                if (isClicking) Color.parseColor("#EE22C55E") else Color.parseColor("#CC38BDF8")
            )
            params.x = (x - 22).toInt()
            params.y = (y - 22).toInt()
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
            val cameraProvider = cameraProviderFuture.get()
            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                processImage(imageProxy)
            }

            val cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, cameraSelector, imageAnalysis)
            } catch (_: Exception) {}
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processImage(imageProxy: ImageProxy) {
        val bitmap = imageProxy.toBitmap()
        val mpImage = BitmapImageBuilder(bitmap).build()
        handLandmarker?.detectAsync(mpImage, SystemClock.uptimeMillis())
        imageProxy.close()
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        try {
            if (cursorView != null) windowManager?.removeView(cursorView)
        } catch (_: Exception) {}
        handLandmarker?.close()
        cameraExecutor.shutdown()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
