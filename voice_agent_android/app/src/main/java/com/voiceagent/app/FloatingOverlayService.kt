package com.voiceagent.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class FloatingOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: PrefsManager
    private var rootContainer: LinearLayout? = null
    private var micButton: FrameLayout? = null
    private var micIconView: ImageView? = null
    private var statusPill: TextView? = null

    private var audioRecorder: AudioVoiceRecorder? = null
    private var speechManager: SpeechManager? = null
    private var wakeWordManager: WakeWordManager? = null
    private var agentBrain: AgentBrain? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var hidePillRunnable: Runnable? = null
    private var currentState: MicState = MicState.IDLE

    companion object {
        private const val TAG = "FloatingOverlayService"
        private const val CHANNEL_ID = "VoiceAgentOverlayChannel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_RUN_TEXT_COMMAND = "com.voiceagent.app.RUN_TEXT_COMMAND"
        const val ACTION_TRIGGER_LISTEN = "com.voiceagent.app.TRIGGER_LISTEN"
        const val ACTION_REFRESH_WAKE_WORD = "com.voiceagent.app.REFRESH_WAKE_WORD"
        const val EXTRA_COMMAND_TEXT = "command_text"

        @Volatile
        var isRunning = false
            private set
    }

    private enum class MicState { IDLE, LISTENING, WORKING, ERROR }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsManager(this)
        isRunning = true
        startForegroundNotification()
        initTts()
        setupBrainAndVoice()
        createFloatingWidget()
        resumeWakeWordIfEnabled()
        AgentLogStore.add("Floating assistant started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RUN_TEXT_COMMAND -> {
                val cmd = intent.getStringExtra(EXTRA_COMMAND_TEXT)?.trim().orEmpty()
                if (cmd.isNotEmpty()) {
                    wakeWordManager?.pause()
                    setMicVisualState(MicState.WORKING)
                    showStatusPill("Running: $cmd", autoHideMs = 0)
                    agentBrain?.executeGoal(cmd)
                }
            }
            ACTION_TRIGGER_LISTEN -> {
                // Delay briefly so the overlay view & foreground mic type are fully attached on cold start
                mainHandler.postDelayed({
                    if (isRunning &&
                        agentBrain?.isRunning() != true &&
                        audioRecorder?.isActive() != true &&
                        speechManager?.isActive() != true
                    ) {
                        onMicClicked()
                    }
                }, 180L)
            }
            ACTION_REFRESH_WAKE_WORD -> {
                if (prefs.wakeWordEnabled && WakeWordModelStore.isModelReady(this)) {
                    wakeWordManager?.pause()
                    resumeWakeWordIfEnabled()
                    showStatusPill("Wake word ON: \"${prefs.wakeWordPhrase}\"", autoHideMs = 3000)
                } else {
                    wakeWordManager?.release()
                    showStatusPill("Wake word OFF", autoHideMs = 2000)
                }
            }
        }
        return START_STICKY
    }

    private fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            resources.displayMetrics
        ).toInt()
    }

    private fun initTts() {
        try {
            tts = TextToSpeech(this) { status ->
                ttsReady = (status == TextToSpeech.SUCCESS)
                if (ttsReady) {
                    tts?.language = Locale.getDefault()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "TTS init failed", e)
        }
    }

    private fun speakIfEnabled(text: String) {
        if (!prefs.ttsEnabled || !ttsReady || text.isBlank()) return
        try {
            val hasPersian = text.any { it in '\u0600'..'\u06FF' }
            if (hasPersian) {
                val res = tts?.setLanguage(Locale("fa", "IR"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.language = Locale.US
                }
            } else {
                tts?.language = Locale.US
            }
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "voice_agent_reply")
        } catch (e: Exception) {
            Log.w(TAG, "TTS speak failed", e)
        }
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Aura VoiceAgent Floating Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val contentIntent = PendingIntent.getActivity(this, 0, openAppIntent, piFlags)

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Aura VoiceAgent Active")
            .setContentText("Tap the floating mic to give a voice command")
            .setSmallIcon(R.drawable.ic_mic)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun setupBrainAndVoice() {
        agentBrain = AgentBrain(
            context = this,
            onStatusUpdate = { statusText ->
                when {
                    statusText.startsWith("Error:") -> {
                        setMicVisualState(MicState.ERROR)
                        showStatusPill(statusText, autoHideMs = 6000)
                        mainHandler.postDelayed({
                            setMicVisualState(MicState.IDLE)
                            resumeWakeWordIfEnabled()
                        }, 3000)
                    }
                    statusText.startsWith("Done:") || statusText == "Stopped" -> {
                        showStatusPill(statusText, autoHideMs = 4500)
                        mainHandler.postDelayed({
                            setMicVisualState(MicState.IDLE)
                            resumeWakeWordIfEnabled()
                        }, 1200)
                    }
                    else -> {
                        setMicVisualState(MicState.WORKING)
                        showStatusPill(statusText, autoHideMs = 0)
                    }
                }
            },
            onSpeak = { reply ->
                speakIfEnabled(reply)
            }
        )

        audioRecorder = AudioVoiceRecorder(
            onReady = {
                mainHandler.post {
                    setMicVisualState(MicState.LISTENING)
                    showStatusPill("Listening... (tap again to send)", autoHideMs = 0)
                }
            },
            onAmplitude = { level ->
                mainHandler.post {
                    if (currentState == MicState.LISTENING) {
                        val scale = 1.08f + (level * 0.18f)
                        micButton?.scaleX = scale
                        micButton?.scaleY = scale
                    }
                }
            },
            onAudioReady = { wavBytes ->
                mainHandler.post {
                    setMicVisualState(MicState.WORKING)
                    showStatusPill("Thinking...", autoHideMs = 0)
                    // Single-shot: sends audio + screen together in 1 request (2x faster!)
                    agentBrain?.executeAudioGoal(wavBytes)
                }
            },
            onError = { errMsg ->
                AgentLogStore.add("Mic: $errMsg")
                mainHandler.post {
                    setMicVisualState(MicState.ERROR)
                    showStatusPill(errMsg, autoHideMs = 4500)
                    mainHandler.postDelayed({
                        setMicVisualState(MicState.IDLE)
                        resumeWakeWordIfEnabled()
                    }, 2200)
                }
            }
        )

        speechManager = SpeechManager(
            context = this,
            onResult = { voiceText ->
                AgentLogStore.add("Heard: $voiceText")
                setMicVisualState(MicState.WORKING)
                showStatusPill("Heard: $voiceText", autoHideMs = 0)
                agentBrain?.executeGoal(voiceText)
            },
            onPartial = { partial ->
                showStatusPill(partial, autoHideMs = 0)
            },
            onError = { errMsg ->
                AgentLogStore.add("Speech: $errMsg")
                setMicVisualState(MicState.ERROR)
                showStatusPill(errMsg, autoHideMs = 4500)
                mainHandler.postDelayed({
                    setMicVisualState(MicState.IDLE)
                    resumeWakeWordIfEnabled()
                }, 2200)
            },
            onReady = {
                setMicVisualState(MicState.LISTENING)
                showStatusPill("Listening...", autoHideMs = 0)
            }
        )

        wakeWordManager = WakeWordManager(
            context = this,
            onWakeDetected = {
                mainHandler.post {
                    AgentLogStore.add("Wake word heard! Listening for command...")
                    micButton?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onMicClicked()
                }
            },
            onError = { msg ->
                AgentLogStore.add("Wake word: $msg")
                mainHandler.post {
                    showStatusPill(msg, autoHideMs = 4000)
                }
            }
        )
    }

    private fun resumeWakeWordIfEnabled() {
        if (!isRunning || !prefs.wakeWordEnabled) return
        if (!WakeWordModelStore.isModelReady(this)) return
        if (agentBrain?.isRunning() == true ||
            audioRecorder?.isActive() == true ||
            speechManager?.isActive() == true
        ) return
        wakeWordManager?.start(prefs.wakeWordPhrase)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createFloatingWidget() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val btnSize = dpToPx(46f)
        val iconSize = dpToPx(30f)
        val closeSize = dpToPx(18f)
        val badgeOffset = dpToPx(7f)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dpToPx(14f)
            y = dpToPx(240f)
        }

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dpToPx(2f), dpToPx(2f), dpToPx(4f), dpToPx(2f))
        }

        // Holder for compact rounded-square robot button + tiny top-left X close badge
        val robotHolder = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(btnSize + badgeOffset, btnSize + badgeOffset)
            clipChildren = false
            clipToPadding = false
        }

        micButton = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(btnSize, btnSize).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(13f).toFloat()
                setColor(Color.parseColor("#374151"))
                setStroke(dpToPx(2.2f), Color.parseColor("#9CA3AF"))
            }
            elevation = dpToPx(8f).toFloat()
        }

        micIconView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize).apply {
                gravity = Gravity.CENTER
            }
            setImageDrawable(RobotFaceDrawable())
        }
        micButton?.addView(micIconView)

        // Small "×" button at top-left corner to completely close the floating assistant
        val closeButton = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(closeSize, closeSize).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            text = "×"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            includeFontPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#DC2626"))
                setStroke(dpToPx(1.2f), Color.WHITE)
            }
            elevation = dpToPx(12f).toFloat()
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                AgentLogStore.add("Closed via overlay X button")
                stopSelf()
            }
        }

        robotHolder.addView(micButton)
        robotHolder.addView(closeButton)

        // Cloud-shaped speech bubble next to the robot for status/thinking/listening text
        statusPill = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(6f)
            }
            maxWidth = dpToPx(215f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dpToPx(24f), dpToPx(11f), dpToPx(16f), dpToPx(11f))
            background = CloudBubbleDrawable()
            elevation = dpToPx(6f).toFloat()
            visibility = View.GONE
        }

        rootContainer?.addView(robotHolder)
        rootContainer?.addView(statusPill)

        // Drag, Tap, and Long-Press (opens MainActivity) on the robot square
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isClick = true
        var longPressTriggered = false
        val touchSlop = dpToPx(6f)
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong().coerceAtLeast(450L)

        val longPressRunnable = Runnable {
            if (isClick) {
                longPressTriggered = true
                micButton?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                micButton?.animate()?.scaleX(1.0f)?.scaleY(1.0f)?.setDuration(120)?.start()
                val openIntent = Intent(this@FloatingOverlayService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                try {
                    startActivity(openIntent)
                } catch (e: Exception) {
                    AgentLogStore.add("Could not open app: ${e.message}")
                }
            }
        }

        micButton?.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isClick = true
                    longPressTriggered = false
                    mainHandler.postDelayed(longPressRunnable, longPressTimeout)
                    v.animate().scaleX(0.90f).scaleY(0.90f).setDuration(90).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
                        if (isClick) {
                            isClick = false
                            mainHandler.removeCallbacks(longPressRunnable)
                        }
                    }
                    if (!longPressTriggered) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        try {
                            windowManager.updateViewLayout(rootContainer, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(140)
                        .setInterpolator(OvershootInterpolator()).start()
                    if (isClick && !longPressTriggered) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onMicClicked()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(100).start()
                    true
                }
                else -> false
            }
        }

        windowManager.addView(rootContainer, params)
    }

    private fun onMicClicked() {
        // 1. If currently executing an agent task -> tap cancels it immediately
        if (agentBrain?.isRunning() == true) {
            agentBrain?.cancelCurrentTask()
            setMicVisualState(MicState.IDLE)
            showStatusPill("Stopped", autoHideMs = 2000)
            return
        }

        // 2. If currently recording -> tap submits immediately
        if (audioRecorder?.isActive() == true) {
            audioRecorder?.stopAndSubmit()
            return
        }
        if (speechManager?.isActive() == true) {
            speechManager?.stopListening()
            setMicVisualState(MicState.IDLE)
            showStatusPill("Cancelled", autoHideMs = 1500)
            return
        }

        // 3. Validate API Key & Accessibility Service upfront with clear message
        if (prefs.apiKey.isBlank()) {
            setMicVisualState(MicState.ERROR)
            showStatusPill("Set Gemini API Key in app first!", autoHideMs = 4500)
            mainHandler.postDelayed({ setMicVisualState(MicState.IDLE) }, 2500)
            return
        }
        if (VoiceAgentAccessibilityService.instance == null) {
            setMicVisualState(MicState.ERROR)
            showStatusPill("Accessibility Service is OFF!", autoHideMs = 4500)
            mainHandler.postDelayed({ setMicVisualState(MicState.IDLE) }, 2500)
            return
        }

        // 4. Pause wake word so command recorder has exclusive mic access, then listen
        wakeWordManager?.pause()
        setMicVisualState(MicState.LISTENING)
        if (prefs.voiceMode == PrefsManager.VOICE_MODE_ANDROID_SPEECH) {
            mainHandler.post {
                speechManager?.startListening(prefs.speechLanguage)
            }
        } else {
            audioRecorder?.startRecording()
        }
    }

    private fun showStatusPill(text: String, autoHideMs: Long) {
        mainHandler.post {
            hidePillRunnable?.let { mainHandler.removeCallbacks(it) }
            statusPill?.text = text
            statusPill?.visibility = View.VISIBLE
            if (autoHideMs > 0) {
                val r = Runnable { statusPill?.visibility = View.GONE }
                hidePillRunnable = r
                mainHandler.postDelayed(r, autoHideMs)
            }
        }
    }

    private fun setMicVisualState(state: MicState) {
        currentState = state
        mainHandler.post {
            val bg = micButton?.background as? GradientDrawable ?: return@post
            when (state) {
                MicState.IDLE -> {
                    bg.setColor(Color.parseColor("#374151"))
                    bg.setStroke(dpToPx(2.2f), Color.parseColor("#9CA3AF"))
                    micButton?.animate()?.scaleX(1.0f)?.scaleY(1.0f)?.setDuration(180)?.start()
                }
                MicState.LISTENING -> {
                    bg.setColor(Color.parseColor("#10B981"))
                    bg.setStroke(dpToPx(2.6f), Color.parseColor("#6EE7B7"))
                    micButton?.animate()?.scaleX(1.10f)?.scaleY(1.10f)?.setDuration(200)?.start()
                }
                MicState.WORKING -> {
                    bg.setColor(Color.parseColor("#EF4444"))
                    bg.setStroke(dpToPx(2.6f), Color.parseColor("#FCA5A5"))
                    micButton?.animate()?.scaleX(1.05f)?.scaleY(1.05f)?.setDuration(180)?.start()
                }
                MicState.ERROR -> {
                    bg.setColor(Color.parseColor("#D97706"))
                    bg.setStroke(dpToPx(2.6f), Color.parseColor("#FDE68A"))
                    micButton?.animate()?.scaleX(1.0f)?.scaleY(1.0f)?.setDuration(180)?.start()
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        hidePillRunnable?.let { mainHandler.removeCallbacks(it) }
        audioRecorder?.cancel()
        speechManager?.stopListening()
        wakeWordManager?.release()
        agentBrain?.cancelCurrentTask()
        serviceScope.cancel()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        if (rootContainer != null) {
            try {
                windowManager.removeView(rootContainer)
            } catch (_: Exception) {
            }
            rootContainer = null
        }
        AgentLogStore.add("Floating assistant stopped")
    }

    /**
     * Crisp vector robot face icon for the floating square button.
     */
    private inner class RobotFaceDrawable : android.graphics.drawable.Drawable() {
        private val whiteFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val darkFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0 || h <= 0) return

            val cx = b.left + w / 2f
            val cy = b.top + h / 2f
            strokePaint.strokeWidth = w * 0.08f

            // Antenna stem & tip
            canvas.drawLine(cx, cy - h * 0.28f, cx, cy - h * 0.40f, strokePaint)
            canvas.drawCircle(cx, cy - h * 0.43f, w * 0.075f, whiteFill)

            // Side ears
            val earW = w * 0.08f
            val earH = h * 0.20f
            canvas.drawRoundRect(
                RectF(cx - w * 0.44f, cy - earH / 2f + h * 0.04f, cx - w * 0.44f + earW, cy + earH / 2f + h * 0.04f),
                earW / 2f, earW / 2f, whiteFill
            )
            canvas.drawRoundRect(
                RectF(cx + w * 0.36f, cy - earH / 2f + h * 0.04f, cx + w * 0.36f + earW, cy + earH / 2f + h * 0.04f),
                earW / 2f, earW / 2f, whiteFill
            )

            // Robot head (rounded rectangle)
            val headW = w * 0.72f
            val headH = h * 0.56f
            val headRect = RectF(
                cx - headW / 2f,
                cy - h * 0.26f,
                cx + headW / 2f,
                cy - h * 0.26f + headH
            )
            canvas.drawRoundRect(headRect, w * 0.16f, w * 0.16f, whiteFill)

            // Dark inner visor strip for cute contrast
            val visorRect = RectF(
                headRect.left + w * 0.08f,
                headRect.top + h * 0.12f,
                headRect.right - w * 0.08f,
                headRect.top + h * 0.32f
            )
            canvas.drawRoundRect(visorRect, w * 0.09f, w * 0.09f, darkFill)

            // Bright glowing eyes
            val eyeY = visorRect.centerY()
            val eyeR = w * 0.058f
            canvas.drawCircle(cx - w * 0.13f, eyeY, eyeR, whiteFill)
            canvas.drawCircle(cx + w * 0.13f, eyeY, eyeR, whiteFill)

            // Friendly mouth bar
            val mouthY = headRect.bottom - h * 0.11f
            val mouthHalf = w * 0.11f
            val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#0F172A")
                style = Paint.Style.STROKE
                strokeWidth = w * 0.055f
                strokeCap = Paint.Cap.ROUND
            }
            canvas.drawLine(cx - mouthHalf, mouthY, cx + mouthHalf, mouthY, mouthPaint)
        }

        override fun setAlpha(alpha: Int) {
            whiteFill.alpha = alpha
            darkFill.alpha = alpha
            strokePaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            whiteFill.colorFilter = colorFilter
            darkFill.colorFilter = colorFilter
            strokePaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * Fluffy thought/speech cloud bubble pointing left toward the robot.
     */
    private inner class CloudBubbleDrawable : android.graphics.drawable.Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F5FFFFFF")
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1")
            style = Paint.Style.STROKE
            strokeWidth = dpToPx(1.2f).toFloat()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0 || h <= 0) return

            val pad = dpToPx(1.5f).toFloat()
            val left = b.left + dpToPx(12f).toFloat()
            val right = b.right - pad
            val top = b.top + pad
            val bottom = b.bottom - pad
            val bw = (right - left).coerceAtLeast(1f)
            val bh = (bottom - top).coerceAtLeast(1f)
            val r = (bh * 0.44f).coerceAtMost(bw * 0.35f)

            val cloudPath = Path()
            // Main pill body of the cloud
            cloudPath.addRoundRect(RectF(left, top + bh * 0.14f, right, bottom), r, r, Path.Direction.CW)
            // Soft fluffy cloud puffs along the top
            cloudPath.addCircle(left + bw * 0.25f, top + bh * 0.36f, bh * 0.32f, Path.Direction.CW)
            cloudPath.addCircle(left + bw * 0.52f, top + bh * 0.28f, bh * 0.35f, Path.Direction.CW)
            cloudPath.addCircle(left + bw * 0.77f, top + bh * 0.38f, bh * 0.29f, Path.Direction.CW)

            // Draw subtle border behind and crisp fill on top
            canvas.drawPath(cloudPath, borderPaint)
            canvas.drawPath(cloudPath, fillPaint)

            // Two cute tiny floating thought-cloud dots toward the robot on the left
            val cy = b.top + h * 0.56f
            val bigDotX = b.left + dpToPx(8f).toFloat()
            val bigDotR = dpToPx(3.6f).toFloat()
            val smallDotX = b.left + dpToPx(2.8f).toFloat()
            val smallDotR = dpToPx(2.2f).toFloat()

            canvas.drawCircle(bigDotX, cy, bigDotR, borderPaint)
            canvas.drawCircle(bigDotX, cy, bigDotR, fillPaint)
            canvas.drawCircle(smallDotX, cy + dpToPx(2.5f), smallDotR, borderPaint)
            canvas.drawCircle(smallDotX, cy + dpToPx(2.5f), smallDotR, fillPaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            borderPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            borderPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
