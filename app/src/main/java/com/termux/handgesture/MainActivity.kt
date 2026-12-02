package com.termux.handgesture

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var toggleBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        val title = TextView(this).apply {
            text = "Pemindai Tangan AI"
            textSize = 24f
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
        }

        statusText = TextView(this).apply {
            text = "Status: NONAKTIF"
            textSize = 16f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 32)
        }

        val guideText = TextView(this).apply {
            text = "1 Jari: Scroll Bawah\n2 Jari: Scroll Atas\n5 Jari: Klik Layar"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(24, 24, 24, 40)
            setBackgroundColor(Color.parseColor("#1E293B"))
        }

        val accBtn = Button(this).apply {
            text = "1. Aktifkan Izin Aksesibilitas"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        toggleBtn = Button(this).apply {
            text = "2. AKTIFKAN PEMINDAI"
            setBackgroundColor(Color.parseColor("#16A34A"))
            setTextColor(Color.WHITE)
            setOnClickListener { toggleScanner() }
        }

        layout.addView(title)
        layout.addView(statusText)
        layout.addView(guideText)
        layout.addView(accBtn)
        layout.addView(toggleBtn)
        setContentView(layout)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 100)
        }
    }

    override fun onResume() {
        super.onResume()
        updateUI()
    }

    private fun toggleScanner() {
        if (HandTrackingService.isRunning) {
            stopService(Intent(this, HandTrackingService::class.java))
            Toast.makeText(this, "Pemindai Dinonaktifkan", Toast.LENGTH_SHORT).show()
        } else {
            if (GestureAccessibilityService.instance == null) {
                Toast.makeText(this, "Aktifkan dulu Izin Aksesibilitas!", Toast.LENGTH_LONG).show()
                return
            }
            ContextCompat.startForegroundService(this, Intent(this, HandTrackingService::class.java))
            Toast.makeText(this, "Pemindai Aktif! Buka TikTok.", Toast.LENGTH_SHORT).show()
        }
        toggleBtn.postDelayed({ updateUI() }, 300)
    }

    private fun updateUI() {
        if (HandTrackingService.isRunning) {
            statusText.text = "Status: AKTIF"
            statusText.setTextColor(Color.parseColor("#4ADE80"))
            toggleBtn.text = "NONAKTIFKAN PEMINDAI"
            toggleBtn.setBackgroundColor(Color.parseColor("#DC2626"))
        } else {
            statusText.text = "Status: NONAKTIF"
            statusText.setTextColor(Color.parseColor("#94A3B8"))
            toggleBtn.text = "2. AKTIFKAN PEMINDAI"
            toggleBtn.setBackgroundColor(Color.parseColor("#16A34A"))
        }
    }
}
