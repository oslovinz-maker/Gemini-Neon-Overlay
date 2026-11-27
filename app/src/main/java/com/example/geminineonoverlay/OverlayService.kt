package com.example.geminineonoverlay

import android.Manifest
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class OverlayService : Service() {

    companion object {
        const val ACTION_HANDLE_USER_TEXT = "com.example.geminineonoverlay.ACTION_HANDLE_USER_TEXT"
        private const val CHANNEL_ID = "gemini_neon_overlay_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private val geminiApiKey = "AQ.Ab8RN6JBFwFQnpGxq9kHye4mFvaeQULBiUsS3e_B9wDqsqsSkw"

    private lateinit var windowManager: WindowManager
    private lateinit var neonButton: NeonVoiceView
    private lateinit var buttonParams: WindowManager.LayoutParams

    private var captionView: TextView? = null
    private var captionParams: WindowManager.LayoutParams? = null
    private var isCaptionAttached = false
    private var isButtonAttached = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private var shouldListen = true
    private var isInteracting = false
    private var isSpeaking = false
    private var lastTapTime = 0L

    private var audioRecord: AudioRecord? = null
    private var readerThread: Thread? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var smoothedLevel = 0f
    private var peakLevel = 0f

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_ON) {
                mainHandler.postDelayed({
                    ensureOverlayAttached()
                    if (!isInteracting && !isSpeaking && shouldListen) {
                        startVoicePulse()
                    }
                }, 300L)
            }
        }
    }

    private val hideCaptionRunnable = Runnable {
        hideCaptionBubble()
    }

    private val resumeAfterSpeechRunnable = Runnable {
        isSpeaking = false
        finishInteractionAndResumePulse()
    }

    private val singleTapRunnable = Runnable {
        if (!isInteracting) {
            toggleVoicePulse()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        ensureOverlayAttached()

        if (intent?.action == ACTION_HANDLE_USER_TEXT) {
            val userText = intent.getStringExtra(VoicePromptActivity.EXTRA_RECOGNIZED_TEXT)?.trim().orEmpty()
            if (userText.isEmpty()) {
                isSpeaking = false
                neonButton.setThinkingState(false)
                isInteracting = false
                showCaptionBubble("Aucune parole détectée.", 2500L)
                startVoicePulse()
            } else {
                showCaptionBubble("Toi : $userText\n✨ Réflexion en cours...")
                askGeminiAndSpeak(userText)
            }
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        neonButton = NeonVoiceView(this)

        promoteToForeground()

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.FRENCH
                ttsReady = true
            }
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val sizePx = (112 * resources.displayMetrics.density).toInt()
        buttonParams = WindowManager.LayoutParams(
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

        initCaptionBubble(layoutType)

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var longPressTriggered = false

        val longPressRunnable = Runnable {
            longPressTriggered = true
            mainHandler.removeCallbacks(singleTapRunnable)
            startVoiceConversation()
        }

        neonButton.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    longPressTriggered = false
                    initialX = buttonParams.x
                    initialY = buttonParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    mainHandler.postDelayed(longPressRunnable, 550L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    buttonParams.x = initialX + dx
                    buttonParams.y = initialY + dy
                    try {
                        windowManager.updateViewLayout(neonButton, buttonParams)
                    } catch (_: Exception) {
                    }
                    syncCaptionPosition()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!longPressTriggered) {
                        val moved = abs(event.rawX - initialTouchX) > 12 || abs(event.rawY - initialTouchY) > 12
                        if (!moved) {
                            handleShortTap()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }

        val filter = IntentFilter(Intent.ACTION_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenReceiver, filter)
        }

        ensureOverlayAttached()
        startVoicePulse()
    }

    private fun promoteToForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Assistant flottant Gemini",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Gemini Overlay actif")
            .setContentText("Appui long pour parler • Double appui pour fermer")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) {
            }
        }
    }

    private fun ensureOverlayAttached() {
        if (!::windowManager.isInitialized || !::neonButton.isInitialized) return
        try {
            if (!isButtonAttached) {
                windowManager.addView(neonButton, buttonParams)
                isButtonAttached = true
            } else {
                windowManager.updateViewLayout(neonButton, buttonParams)
            }
        } catch (_: IllegalStateException) {
            try {
                windowManager.updateViewLayout(neonButton, buttonParams)
                isButtonAttached = true
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }

    private fun handleShortTap() {
        val now = System.currentTimeMillis()
        val isDoubleTap = (now - lastTapTime) in 1L..320L
        lastTapTime = now

        if (isDoubleTap) {
            mainHandler.removeCallbacks(singleTapRunnable)
            stopSpeakingNow()
            showCaptionBubble("Arrêt de l'overlay...", 900L)
            mainHandler.postDelayed({
                stopSelf()
            }, 500L)
            return
        }

        if (isSpeaking) {
            stopSpeakingNow()
            showCaptionBubble("Lecture coupée", 1400L)
            finishInteractionAndResumePulse()
            return
        }

        if (!isInteracting) {
            mainHandler.removeCallbacks(singleTapRunnable)
            mainHandler.postDelayed(singleTapRunnable, 320L)
        }
    }

    private fun stopSpeakingNow() {
        mainHandler.removeCallbacks(resumeAfterSpeechRunnable)
        isSpeaking = false
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    private fun initCaptionBubble(layoutType: Int) {
        val d = resources.displayMetrics.density
        val bg = GradientDrawable().apply {
            cornerRadius = 16f * d
            setColor(Color.parseColor("#E60B1220"))
            setStroke((1.5f * d).toInt(), Color.parseColor("#8800F5FF"))
        }

        val tv = TextView(this).apply {
            background = bg
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            maxWidth = (260 * d).toInt()
            setPadding(
                (14 * d).toInt(),
                (10 * d).toInt(),
                (14 * d).toInt(),
                (10 * d).toInt()
            )
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = buttonParams.x
            y = buttonParams.y + buttonParams.height + (8 * d).toInt()
        }

        captionView = tv
        captionParams = params
    }

    private fun syncCaptionPosition() {
        val tv = captionView ?: return
        val params = captionParams ?: return
        if (!isCaptionAttached) return

        val d = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val maxBubbleX = max(16, screenW - (276 * d).toInt())
        params.x = buttonParams.x.coerceIn(16, maxBubbleX)
        params.y = buttonParams.y + buttonParams.height + (8 * d).toInt()

        try {
            windowManager.updateViewLayout(tv, params)
        } catch (_: Exception) {
        }
    }

    private fun showCaptionBubble(message: String, autoHideMs: Long? = null) {
        ensureOverlayAttached()
        val tv = captionView ?: return
        val params = captionParams ?: return

        mainHandler.removeCallbacks(hideCaptionRunnable)
        tv.text = message

        val d = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val maxBubbleX = max(16, screenW - (276 * d).toInt())
        params.x = buttonParams.x.coerceIn(16, maxBubbleX)
        params.y = buttonParams.y + buttonParams.height + (8 * d).toInt()

        try {
            if (!isCaptionAttached) {
                windowManager.addView(tv, params)
                isCaptionAttached = true
            } else {
                windowManager.updateViewLayout(tv, params)
            }
        } catch (_: Exception) {
        }

        if (autoHideMs != null && autoHideMs > 0L) {
            mainHandler.postDelayed(hideCaptionRunnable, autoHideMs)
        }
    }

    private fun hideCaptionBubble() {
        mainHandler.removeCallbacks(hideCaptionRunnable)
        val tv = captionView ?: return
        if (isCaptionAttached) {
            try {
                windowManager.removeView(tv)
            } catch (_: Exception) {
            }
            isCaptionAttached = false
        }
    }

    private fun startVoiceConversation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            neonButton.setActiveState(false, micMissing = true)
            showCaptionBubble("Permission micro manquante.", 3000L)
            return
        }

        stopSpeakingNow()
        stopAudioReaderOnly()
        isInteracting = true
        neonButton.setThinkingState(true)
        showCaptionBubble("🎙️ Parle maintenant...")

        val promptIntent = Intent(this, VoicePromptActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        try {
            startActivity(promptIntent)
        } catch (_: Exception) {
            finishInteractionAndResumePulse()
        }
    }

    private fun askGeminiAndSpeak(prompt: String) {
        if (geminiApiKey.isBlank() || geminiApiKey == "COLLE_TA_CLE_API_GEMINI_ICI") {
            speakResponse("Ajoute ta clé API Gemini pour activer la réponse.")
            return
        }

        thread(start = true, isDaemon = true, name = "GeminiRequestThread") {
            val models = listOf("gemini-3.8-flash", "gemini-2.5-flash")
            val systemHint = "Réponds en français de façon concise et naturelle pour une lecture à voix haute."
            val payload = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", "$systemHint\n\nUtilisateur : $prompt"))
                        )
                    )
                )
            }

            var reply = "Erreur inconnue."
            var succeeded = false

            for (model in models) {
                if (succeeded) break

                for (attempt in 1..2) {
                    try {
                        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                        val conn = (url.openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 15000
                            readTimeout = 20000
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                            setRequestProperty("x-goog-api-key", geminiApiKey.trim())
                        }

                        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                            writer.write(payload.toString())
                            writer.flush()
                        }

                        val code = conn.responseCode
                        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                        val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                        conn.disconnect()

                        if (code in 200..299) {
                            reply = extractGeminiText(body)
                            succeeded = true
                            break
                        } else if (code == 503 || code == 429) {
                            val errMsg = try {
                                JSONObject(body).optJSONObject("error")?.optString("message")
                            } catch (_: Exception) {
                                null
                            }
                            reply = "Erreur Gemini ($code) : ${errMsg ?: "serveur occupé"}"
                            if (attempt < 2) {
                                Thread.sleep(1500L)
                            }
                        } else {
                            val errMsg = try {
                                JSONObject(body).optJSONObject("error")?.optString("message")
                            } catch (_: Exception) {
                                null
                            }
                            reply = "Erreur Gemini ($code) : ${errMsg ?: body.take(140)}"
                            break
                        }
                    } catch (e: Exception) {
                        reply = "Erreur réseau : ${e.localizedMessage ?: "inconnue"}"
                        if (attempt < 2) {
                            Thread.sleep(1200L)
                        }
                    }
                }
            }

            mainHandler.post {
                speakResponse(reply)
            }
        }
    }

    private fun extractGeminiText(jsonBody: String): String {
        return try {
            val root = JSONObject(jsonBody)
            val candidates = root.optJSONArray("candidates") ?: return "Pas de réponse."
            val first = candidates.optJSONObject(0) ?: return "Pas de réponse."
            val content = first.optJSONObject("content") ?: return "Pas de réponse."
            val parts = content.optJSONArray("parts") ?: return "Pas de réponse."
            val text = parts.optJSONObject(0)?.optString("text")?.trim()
            if (text.isNullOrEmpty()) "Pas de réponse." else text
        } catch (_: Exception) {
            "Réponse illisible."
        }
    }

    private fun speakResponse(text: String) {
        mainHandler.removeCallbacks(resumeAfterSpeechRunnable)
        val estimatedMs = (text.length * 65L).coerceIn(2200L, 12000L)
        showCaptionBubble("Gemini : $text", estimatedMs + 1500L)

        val engine = tts
        if (engine != null && ttsReady) {
            isSpeaking = true
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "gemini_reply_id")
            mainHandler.postDelayed(resumeAfterSpeechRunnable, estimatedMs)
        } else {
            isSpeaking = false
            mainHandler.postDelayed(resumeAfterSpeechRunnable, 2000L)
        }
    }

    private fun finishInteractionAndResumePulse() {
        mainHandler.removeCallbacks(resumeAfterSpeechRunnable)
        isSpeaking = false
        neonButton.setThinkingState(false)
        isInteracting = false
        startVoicePulse()
    }

    private fun toggleVoicePulse() {
        if (shouldListen) {
            stopVoicePulse()
            showCaptionBubble("Écoute en pause", 1500L)
        } else {
            startVoicePulse()
            showCaptionBubble("Écoute active", 1500L)
        }
    }

    private fun startVoicePulse() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            shouldListen = false
            neonButton.setActiveState(false, micMissing = true)
            return
        }

        stopAudioReaderOnly()
        shouldListen = true
        smoothedLevel = 0f
        peakLevel = 0f
        neonButton.setActiveState(true, micMissing = false)

        val sampleRate = 16000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        if (minBuffer <= 0) return

        val bufferSize = max(minBuffer, 2048)

        val recorder = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(audioFormat)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelConfig)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    channelConfig,
                    audioFormat,
                    bufferSize
                )
            }
        } catch (_: SecurityException) {
            shouldListen = false
            neonButton.setActiveState(false, micMissing = true)
            return
        } catch (_: Exception) {
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        audioRecord = recorder

        try {
            recorder.startRecording()
        } catch (_: Exception) {
            stopAudioReaderOnly()
            return
        }

        readerThread = thread(start = true, isDaemon = true, name = "NeonAudioLevelThread") {
            val pcmBuffer = ShortArray(bufferSize / 2)
            while (shouldListen && !isInteracting) {
                val readCount = try {
                    recorder.read(pcmBuffer, 0, pcmBuffer.size)
                } catch (_: Exception) {
                    -1
                }

                if (readCount > 0) {
                    var sumSquares = 0.0
                    for (i in 0 until readCount) {
                        val s = pcmBuffer[i].toDouble()
                        sumSquares += s * s
                    }
                    val rms = sqrt(sumSquares / readCount).toFloat()
                    val normalized = ((rms - 120f) / 2400f).coerceIn(0f, 1f)

                    mainHandler.post {
                        if (!shouldListen || isInteracting) return@post
                        smoothedLevel = if (normalized > smoothedLevel) {
                            smoothedLevel + (normalized - smoothedLevel) * 0.65f
                        } else {
                            smoothedLevel + (normalized - smoothedLevel) * 0.22f
                        }
                        peakLevel = max(peakLevel * 0.92f, smoothedLevel)
                        neonButton.updateVoiceLevel(smoothedLevel, peakLevel)
                    }
                } else if (readCount < 0) {
                    break
                }
            }
        }
    }

    private fun stopAudioReaderOnly() {
        shouldListen = false
        try {
            readerThread?.interrupt()
        } catch (_: Exception) {
        }
        readerThread = null

        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            try {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            } catch (_: Exception) {
            }
            try {
                rec.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun stopVoicePulse() {
        stopAudioReaderOnly()
        smoothedLevel = 0f
        peakLevel = 0f
        neonButton.setActiveState(false, micMissing = false)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopSpeakingNow()
        stopVoicePulse()
        hideCaptionBubble()
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        if (::windowManager.isInitialized && ::neonButton.isInitialized && isButtonAttached) {
            try {
                windowManager.removeView(neonButton)
            } catch (_: Exception) {
            }
            isButtonAttached = false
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
        private var isThinking = false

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
            duration = 2200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                idlePhase = anim.animatedValue as Float
                if (isActive || isThinking) {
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

        fun setThinkingState(thinking: Boolean) {
            isThinking = thinking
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

            val primaryColor = when {
                isMicMissing -> Color.parseColor("#FF9E2C")
                isThinking -> Color.parseColor("#38BDF8")
                isActive -> Color.parseColor("#00F5FF")
                else -> Color.parseColor("#64748B")
            }
            val secondaryColor = when {
                isMicMissing -> Color.parseColor("#FF4D6D")
                isThinking -> Color.parseColor("#C084FC")
                isActive -> Color.parseColor("#8B5CF6")
                else -> Color.parseColor("#475569")
            }

            val breath = if (isActive || isThinking) {
                ((kotlin.math.sin(idlePhase.toDouble()) + 1.0) * 0.5).toFloat() * 0.08f
            } else {
                0f
            }

            val dynamicBoost = max(voiceLevel, breath)
            val maxRadius = min(cx, cy) - (2f * d)
            val buttonRadius = min(baseRadius * (1f + voiceLevel * 0.34f + breath), maxRadius * 0.72f)

            val glowRadius = min(buttonRadius + (18f * d) + (voiceLevel * 22f * d), maxRadius)
            val glowAlpha = if (isActive || isThinking) {
                (75 + (dynamicBoost * 150)).toInt().coerceIn(0, 225)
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

            if ((isActive || isThinking) && peak > 0.03f) {
                val waveRadius = min(buttonRadius + (6f * d) + (peak * 20f * d), maxRadius)
                pulseRingPaint.color = Color.argb(
                    (peak * 195).toInt().coerceIn(0, 200),
                    Color.red(secondaryColor),
                    Color.green(secondaryColor),
                    Color.blue(secondaryColor)
                )
                pulseRingPaint.strokeWidth = (1.6f + peak * 2.5f) * d
                canvas.drawCircle(cx, cy, waveRadius, pulseRingPaint)
            }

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

            outerRingPaint.color = primaryColor
            outerRingPaint.strokeWidth = (2.2f + voiceLevel * 3.2f) * d
            canvas.drawCircle(cx, cy, buttonRadius - outerRingPaint.strokeWidth / 2f, outerRingPaint)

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
