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
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.Executors
import kotlin.math.hypot

class HandTrackingService : Service(), LifecycleOwner {

    companion object {
        var isRunning = false
    }

    private lateinit var lifecycleRegistry: LifecycleRegistry
    private var handLandmarker: HandLandmarker? = null
    private var faceLandmarker: FaceLandmarker? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var gazeDotView: View? = null
    private var gazeDotParams: WindowManager.LayoutParams? = null
    private var debugBadge: TextView? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var gazeX = 540f
    private var gazeY = 1200f
    private var hasInitializedGaze = false

    // State pelacakan kedipan mata untuk klik
    private var blinkStartTime = 0L
    private var hasClickedThisBlink = false

    // State navigasi tangan (1, 2, 3 jari)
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

        updateScreenMetrics()
        gazeX = screenWidth / 2f
        gazeY = screenHeight / 2f

        setupOverlays()
        startForegroundNotification()
        setupLandmarkers()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        startCamera()
        return START_STICKY
    }

    private fun updateScreenMetrics() {
        val metrics = resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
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

        // Titik bidik mata (Eye-Gaze Target Ring)
        val size = 36
        gazeDotView = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#5538BDF8"))
                setStroke(4, Color.parseColor("#38BDF8"))
            }
            visibility = View.GONE
        }
        gazeDotParams = WindowManager.LayoutParams(
            size,
            size,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = gazeX.toInt()
            y = gazeY.toInt()
        }
        windowManager?.addView(gazeDotView, gazeDotParams)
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
                "Pemindai Tangan & Mata AI",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Pemindai Tangan & Mata Aktif")
            .setContentText("Mata: Pilih & Kedip Klik | 1-3 Jari: Scroll & Back")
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

    private fun setupLandmarkers() {
        try {
            // 1. Setup Hand Landmarker (Hanya untuk 1, 2, 3 Jari Navigasi)
            val handOptions = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build())
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.55f)
                .setMinHandPresenceConfidence(0.55f)
                .setMinTrackingConfidence(0.55f)
                .setResultListener { result, _ ->
                    if (result.landmarks().isEmpty()) {
                        navGestureFrames = 0
                        return@setResultListener
                    }

                    val lm = result.landmarks()[0]
                    val wrist = lm[0]

                    val indexOpen = isFingerExtended(wrist, lm[5], lm[6], lm[8])
                    val middleOpen = isFingerExtended(wrist, lm[9], lm[10], lm[12])
                    val ringOpen = isFingerExtended(wrist, lm[13], lm[14], lm[16])
                    val pinkyOpen = isFingerExtended(wrist, lm[17], lm[18], lm[20])

                    val now = System.currentTimeMillis()
                    val acc = GestureAccessibilityService.instance

                    val detectedGesture = when {
                        indexOpen && middleOpen && ringOpen && !pinkyOpen -> "BACK"
                        indexOpen && middleOpen && !ringOpen && !pinkyOpen -> "UP"
                        indexOpen && !middleOpen && !ringOpen && !pinkyOpen -> "DOWN"
                        else -> ""
                    }

                    if (detectedGesture.isEmpty()) {
                        navGestureBuffer = ""
                        navGestureFrames = 0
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
                                updateBadge("Tangan: 3 Jari -> BACK")
                                acc?.performBack()
                            }
                            "UP" -> {
                                updateBadge("Tangan: 2 Jari -> SCROLL ATAS")
                                acc?.scrollUp()
                            }
                            "DOWN" -> {
                                updateBadge("Tangan: 1 Jari -> SCROLL BAWAH")
                                acc?.scrollDown()
                            }
                        }
                    }
                }
                .build()
            handLandmarker = HandLandmarker.createFromOptions(this, handOptions)

            // 2. Setup Face Landmarker (Pelacakan Mata & Wajah + Kedipan Klik)
            val faceOptions = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("face_landmarker.task").build())
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumFaces(1)
                .setMinFaceDetectionConfidence(0.55f)
                .setMinFacePresenceConfidence(0.55f)
                .setMinTrackingConfidence(0.55f)
                .setResultListener { result, _ ->
                    updateScreenMetrics()

                    if (result.faceLandmarks().isEmpty()) {
                        hideGazeDot()
                        hasInitializedGaze = false
                        blinkStartTime = 0L
                        updateBadge("AI: Wajah belum terlihat")
                        return@setResultListener
                    }

                    val flm = result.faceLandmarks()[0]

                    // Titik tengah antara kedua mata (glabella / batang hidung atas [168]) & ujung hidung [1]
                    // Kombinasi arah kepala + posisi relatif mata memberikan gerakan halus & stabil ke seluruh layar
                    val eyeCenterX = (flm[33].x() + flm[263].x()) * 0.5f
                    val eyeCenterY = (flm[33].y() + flm[263].y()) * 0.5f
                    val noseTip = flm[1]

                    // Hitung arah lirikan/kemiringan kepala relatif terhadap pusat wajah
                    val faceWidth = dist(flm[234], flm[454]).coerceAtLeast(0.05f)
                    val yawOffset = (noseTip.x() - eyeCenterX) / faceWidth
                    val pitchOffset = (noseTip.y() - eyeCenterY) / faceWidth

                    // Gabungkan posisi wajah di kamera + arah lirikan kepala (Mirror X untuk kamera depan)
                    val rawNormX = (1f - eyeCenterX) - (yawOffset * 1.4f)
                    val rawNormY = eyeCenterY + ((pitchOffset - 0.28f) * 1.8f)

                    val targetX = (((rawNormX - 0.25f) / 0.50f).coerceIn(0f, 1f)) * screenWidth
                    val targetY = (((rawNormY - 0.22f) / 0.52f).coerceIn(0f, 1f)) * screenHeight

                    // Deteksi Rasio Buka Kelopak Mata (Eye Aspect Ratio - EAR)
                    // Mata kiri: atas [159], bawah [145], sudut [33]-[133]
                    // Mata kanan: atas [386], bawah [374], sudut [362]-[263]
                    val leftEAR = dist(flm[159], flm[145]) / dist(flm[33], flm[133]).coerceAtLeast(0.01f)
                    val rightEAR = dist(flm[386], flm[374]) / dist(flm[362], flm[263]).coerceAtLeast(0.01f)
                    val avgEAR = (leftEAR + rightEAR) * 0.5f

                    val isEyesClosed = avgEAR < 0.175f
                    val now = System.currentTimeMillis()
                    val acc = GestureAccessibilityService.instance

                    if (!hasInitializedGaze) {
                        gazeX = targetX
                        gazeY = targetY
                        hasInitializedGaze = true
                    } else if (!isEyesClosed) {
                        // Kunci posisi bidikan saat mata mulai menutup untuk klik agar tidak meleset
                        val delta = hypot((targetX - gazeX).toDouble(), (targetY - gazeY).toDouble()).toFloat()
                        val alpha = (delta / 150f).coerceIn(0.22f, 0.70f)
                        gazeX += (targetX - gazeX) * alpha
                        gazeY += (targetY - gazeY) * alpha
                    }

                    if (isEyesClosed) {
                        if (blinkStartTime == 0L) {
                            blinkStartTime = now
                            hasClickedThisBlink = false
                        }
                        val closedDuration = now - blinkStartTime
                        updateGazeDot(gazeX, gazeY, isClicking = closedDuration >= 550L)

                        // Tahan kedipan >= 550ms untuk Klik (menghindari klik tak sengaja saat kedip normal)
                        if (closedDuration >= 550L && !hasClickedThisBlink && now - lastActionTime > 600L) {
                            hasClickedThisBlink = true
                            lastActionTime = now
                            updateBadge("Mata: KLIK!")
                            acc?.tapAt(gazeX, gazeY)
                        }
                    } else {
                        blinkStartTime = 0L
                        hasClickedThisBlink = false
                        updateGazeDot(gazeX, gazeY, isClicking = false)
                        updateBadge("Mata: Aktif | Tangan: Siap")
                    }
                }
                .build()
            faceLandmarker = FaceLandmarker.createFromOptions(this, faceOptions)
        } catch (e: Exception) {
            updateBadge("Model Error: ${e.message}")
        }
    }

    private fun updateGazeDot(x: Float, y: Float, isClicking: Boolean) {
        mainHandler.post {
            val view = gazeDotView ?: return@post
            val params = gazeDotParams ?: return@post
            view.visibility = View.VISIBLE
            (view.background as? GradientDrawable)?.apply {
                setColor(if (isClicking) Color.parseColor("#CC22C55E") else Color.parseColor("#4438BDF8"))
                setStroke(4, if (isClicking) Color.parseColor("#22C55E") else Color.parseColor("#38BDF8"))
            }
            params.x = (x - 18).toInt()
            params.y = (y - 18).toInt()
            try {
                windowManager?.updateViewLayout(view, params)
            } catch (_: Exception) {}
        }
    }

    private fun hideGazeDot() {
        mainHandler.post {
            gazeDotView?.visibility = View.GONE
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
            val timestamp = SystemClock.uptimeMillis()
            val mpImage = BitmapImageBuilder(finalBitmap).build()

            // Jalankan deteksi wajah/mata dan deteksi 1-3 jari secara bersamaan
            faceLandmarker?.detectAsync(mpImage, timestamp)
            handLandmarker?.detectAsync(mpImage, timestamp)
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
            if (gazeDotView != null) windowManager?.removeView(gazeDotView)
            if (debugBadge != null) windowManager?.removeView(debugBadge)
        } catch (_: Exception) {}
        handLandmarker?.close()
        faceLandmarker?.close()
        cameraExecutor.shutdown()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
