package com.termux.handgesture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.IBinder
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

class HandTrackingService : Service(), LifecycleOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private var handLandmarker: HandLandmarker? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var lastActionTime = 0L

    companion object {
        var isRunning = false
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        startForegroundNotification()
        setupMediaPipe()
        startCamera()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        return START_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "hand_scanner_channel"
        val channel = NotificationChannel(
            channelId, "Pemindai Tangan Aktif", NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Pemindai Tangan AI Aktif")
            .setContentText("1 Jari: Scroll Bawah | 2 Jari: Scroll Atas | 5 Jari: Tap")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

        startForeground(1, notification)
    }

    private fun setupMediaPipe() {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath("hand_landmarker.task")
            .build()

        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.6f)
            .setMinTrackingConfidence(0.6f)
            .setRunningMode(RunningMode.IMAGE)
            .build()

        handLandmarker = HandLandmarker.createFromOptions(this, options)
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy ->
                        processImage(imageProxy)
                    }
                }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_FRONT_CAMERA, imageAnalyzer
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processImage(imageProxy: ImageProxy) {
        val bitmap = imageProxy.toBitmap()
        val matrix = Matrix().apply {
            postRotate(imageProxy.imageInfo.rotationDegrees.toFloat())
            postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f)
        }
        val rotatedBitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        val mpImage = BitmapImageBuilder(rotatedBitmap).build()

        val result = handLandmarker?.detect(mpImage)
        if (result != null && result.landmarks().isNotEmpty()) {
            val landmarks = result.landmarks()[0]
            var fingersUp = 0

            val tips = listOf(8, 12, 16, 20)
            val pips = listOf(6, 10, 14, 18)
            for (i in 0..3) {
                if (landmarks[tips[i]].y() < landmarks[pips[i]].y()) fingersUp++
            }
            if (landmarks[4].x() < landmarks[3].x()) fingersUp++

            val now = System.currentTimeMillis()
            if (now - lastActionTime > 1200) { // Jeda 1.2 detik antar aksi agar tidak double-scroll
                val service = GestureAccessibilityService.instance
                when (fingersUp) {
                    1 -> {
                        service?.swipeUp() // Scroll TikTok ke bawah
                        lastActionTime = now
                    }
                    2 -> {
                        service?.swipeDown() // Scroll ke atas
                        lastActionTime = now
                    }
                    5 -> {
                        service?.tapCenter() // Klik tengah layar
                        lastActionTime = now
                    }
                }
            }
        }
        imageProxy.close()
    }

    override fun onDestroy() {
        isRunning = false
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        cameraExecutor.shutdown()
        handLandmarker?.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
