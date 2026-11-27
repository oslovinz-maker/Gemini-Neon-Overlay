package com.example.geminineonoverlay

import android.Manifest
import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.core.content.ContextCompat
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var neonButton: NeonVoiceView
    private var mediaRecorder: MediaRecorder? = null
    private val handler = Handler(Looper.getMainLooper())

    private var isListening = false
    private var smoothedLevel = 0f
    private var peakLevel = 0f

    private val voiceRunnable = object : Runnable {
        override fun run() {
            if (!isListening) return

            val rawAmp = try {
                mediaRecorder?.maxAmplitude ?: 0
            } catch (_: Exception) {
                0
            }

            // Sensibilité renforcée pour la voix parlée (souvent entre 800 et 8000)
            val normalized = ((rawAmp - 180f) / 3800f).coerceIn(0f, 1f)

            // Montée rapide, redescente fluide
            smoothedLevel = if (normalized > smoothedLevel) {
                smoothedLevel + (normalized - smoothedLevel) * 0.65f
            } else {
                smoothedLevel + (normalized - smoothedLevel) * 0.22f
            }

            peakLevel = max(peakLevel * 0.92f, smoothedLevel)
            neonButton.updateVoiceLevel(smoothedLevel, peakLevel)

            handler.postDelayed(this, 45)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        neonButton = NeonVoiceView(this)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Zone un peu plus large pour laisser respirer le halo néon
        val sizePx = (112 * resources.displayMetrics.density).toInt()
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 100
            y = 280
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
                    val moved = abs(event.rawX - initialTouchX) > 12 || abs(event.rawY - initialTouchY) > 12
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
            neonButton.setActiveState(false, micMissing = true)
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
                // Premier appel pour vider l'état initial
                maxAmplitude
            }

            mediaRecorder = recorder
            isListening = true
            neonButton.setActiveState(true, micMissing = false)
            handler.post(voiceRunnable)
        } catch (_: Exception) {
            stopVoicePulse()
        }
    }

    private fun stopVoicePulse() {
        isListening = false
        smoothedLevel = 0f
        peakLevel = 0f
        handler.removeCallbacks(voiceRunnable)

        try {
            mediaRecorder?.stop()
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null

        neonButton.setActiveState(false, micMissing = false)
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

    private class NeonVoiceView(context: Context) : View(context) {

        private val d = resources.displayMetrics.density

        private var voiceLevel = 0f
        private var peak = 0f
        private var idlePhase = 0f
        private var isActive = true
        private var isMicMissing = false

        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val pulseRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val innerHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        private val idleAnimator = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = 2400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                idlePhase = anim.animatedValue as Float
                if (!isActive || voiceLevel < 0.03f) {
                    invalidate()
                }
            }
        }

        init {
            idleAnimator.start()
        }

        fun setActiveState(active: Boolean, micMissing: Boolean) {
            isActive = active
            isMicMissing = micMissing
            if (!active) {
                voiceLevel = 0f
                peak = 0f
            }
            invalidate()
        }

        fun updateVoiceLevel(level: Float, peakLevel: Float) {
            voiceLevel = level
            peak = peakLevel
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)

            val cx = width / 2f
            val cy = height / 2f
            val baseRadius = 26f * d

            // Couleurs selon l'état : cyan/violet néon quand actif, gris-bleu en pause, ambre si micro non autorisé
            val primaryColor = when {
                isMicMissing -> Color.parseColor("#FF9E2C")
                isActive -> Color.parseColor("#00F5FF")
                else -> Color.parseColor("#64748B")
            }
            val secondaryColor = when {
                isMicMissing -> Color.parseColor("#FF4D6D")
                isActive -> Color.parseColor("#8B5CF6")
                else -> Color.parseColor("#475569")
            }

            val breath = if (isActive) {
                ((kotlin.math.sin(idlePhase.toDouble()) + 1.0) * 0.5).toFloat() * 0.08f
            } else {
                0f
            }

            val dynamicBoost = max(voiceLevel, breath)
            val maxRadius = min(cx, cy) - (2f * d)
            val buttonRadius = min(baseRadius * (1f + voiceLevel * 0.32f + breath), maxRadius * 0.72f)

            // 1. Halo néon diffus en arrière-plan
            val glowRadius = min(buttonRadius + (18f * d) + (voiceLevel * 22f * d), maxRadius)
            val glowAlpha = if (isActive) {
                (65 + (dynamicBoost * 150)).toInt().coerceIn(0, 220)
            } else {
                35
            }
            glowPaint.shader = RadialGradient(
                cx,
                cy,
                max(glowRadius, 1f),
                intArrayOf(
                    Color.argb(glowAlpha, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor)),
                    Color.argb(glowAlpha / 3, Color.red(secondaryColor), Color.green(secondaryColor), Color.blue(secondaryColor)),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0.25f, 0.7f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, glowRadius, glowPaint)

            // 2. Anneau d'onde réactif à la voix
            if (isActive && peak > 0.04f) {
                val waveRadius = min(buttonRadius + (6f * d) + (peak * 20f * d), maxRadius)
                pulseRingPaint.color = Color.argb(
                    (peak * 190).toInt().coerceIn(0, 200),
                    Color.red(secondaryColor),
                    Color.green(secondaryColor),
                    Color.blue(secondaryColor)
                )
                pulseRingPaint.strokeWidth = (1.5f + peak * 2.5f) * d
                canvas.drawCircle(cx, cy, waveRadius, pulseRingPaint)
            }

            // 3. Disque principal sombre profond
            corePaint.shader = RadialGradient(
                cx - buttonRadius * 0.25f,
                cy - buttonRadius * 0.25f,
                buttonRadius * 1.2f,
                intArrayOf(
                    Color.parseColor("#1E293B"),
                    Color.parseColor("#090D16")
                ),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, buttonRadius, corePaint)

            // 4. Bordure néon principale
            outerRingPaint.color = primaryColor
            outerRingPaint.strokeWidth = (2.2f + voiceLevel * 3.2f) * d
            canvas.drawCircle(cx, cy, buttonRadius - outerRingPaint.strokeWidth / 2f, outerRingPaint)

            // 5. Reflet supérieur discret pour le volume
            innerHighlightPaint.shader = RadialGradient(
                cx,
                cy - buttonRadius * 0.45f,
                buttonRadius * 0.75f,
                intArrayOf(
                    Color.argb(55, 255, 255, 255),
                    Color.TRANSPARENT
                ),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, buttonRadius * 0.88f, innerHighlightPaint)
        }
    }
}
