package com.example.geminineonoverlay

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.io.File
import kotlin.math.abs

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var neonButton: View
    private lateinit var neonDrawable: GradientDrawable
    private var mediaRecorder: MediaRecorder? = null
    private val handler = Handler(Looper.getMainLooper())
    private var isListening = false

    private val voiceRunnable = object : Runnable {
        override fun run() {
            if (isListening) {
                val amp = try {
                    mediaRecorder?.maxAmplitude ?: 0
                } catch (_: Exception) {
                    0
                }
                // Normalise l'amplitude (0.0 à 1.0)
                val level = (amp / 12000f).coerceIn(0f, 1f)
                val targetScale = 1.0f + (level * 0.45f)

                neonButton.animate()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .setDuration(70)
                    .start()

                // Intensifie le contour néon quand il y a du son
                val strokeWidth = (6 + (level * 12)).toInt()
                neonDrawable.setStroke(strokeWidth, Color.parseColor("#00F5FF"))

                handler.postDelayed(this, 80)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        neonDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#121826"))
            setStroke(8, Color.parseColor("#00F5FF"))
        }

        neonButton = View(this).apply {
            background = neonDrawable
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val sizePx = (72 * resources.displayMetrics.density).toInt()
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 120
            y = 300
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        neonButton.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(neonButton, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val moved = abs(event.rawX - initialTouchX) > 10 || abs(event.rawY - initialTouchY) > 10
                    if (!moved) {
                        toggleVoicePulse()
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(neonButton, params)
        startVoicePulse()
    }

    private fun toggleVoicePulse() {
        if (isListening) {
            stopVoicePulse()
        } else {
            startVoicePulse()
        }
    }

    private fun startVoicePulse() {
        if (isListening) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        try {
            val tempFile = File.createTempFile("neon_voice_amp", ".3gp", cacheDir)
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                setOutputFile(tempFile.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder
            isListening = true
            handler.post(voiceRunnable)
        } catch (_: Exception) {
            stopVoicePulse()
        }
    }

    private fun stopVoicePulse() {
        isListening = false
        handler.removeCallbacks(voiceRunnable)
        try {
            mediaRecorder?.stop()
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null
        neonButton.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        neonDrawable.setStroke(8, Color.parseColor("#00F5FF"))
    }

    override fun onDestroy() {
        stopVoicePulse()
        if (::windowManager.isInitialized && ::neonButton.isInitialized) {
            try {
                windowManager.removeView(neonButton)
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }
}
