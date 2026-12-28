package com.jonas.x24.services

import kotlinx.coroutines.launch
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.jonas.x24.MainActivity
import com.jonas.x24.R
import com.jonas.x24.agent.AgentListener
import com.jonas.x24.agent.ConfirmationRequest
import com.jonas.x24.agent.DiagnosticLog
import com.jonas.x24.agent.FeedbackCue
import com.jonas.x24.agent.JarvisSession
import com.jonas.x24.agent.ShakeDetector
import com.jonas.x24.agent.SmartSpeechListener
import com.jonas.x24.agent.TimelineItem
import kotlin.math.abs

/**
 * Bubble-only floating Jarvis orb overlay.
 *
 * No small text chat card pops up over apps (keeps the screen unobstructed and prevents
 * confusing the Accessibility tree). Voice replies play instantly via Phone Voice.
 * - Tap bubble: speak / finish speaking / stop active task
 * - Long-press bubble: open full Jarvis app (logs, chat, config)
 * - Tiny floating Approve / Deny pill appears ONLY when SafetyGate needs confirmation
 */
class JarvisOverlayService : Service(), AgentListener {

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var confirmPill: LinearLayout? = null
    private var tvConfirmInfo: TextView? = null
    private var currentConfirmId: String? = null

    private var speech: SmartSpeechListener? = null
    private var shakeDetector: ShakeDetector? = null
    private var pendingNudgeText: String? = null
    private var accessWarnedOnce: Boolean = false

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            try {
                // 1. HyperOS / OEM Accessibility Watchdog (alerts once until reconnected)
                val accessOn = x24AccessibilityService.instance != null
                if (!accessOn) {
                    if (!accessWarnedOnce) {
                        accessWarnedOnce = true
                        setOrbState("!", "#EF4444")
                        DiagnosticLog.log("WATCH", "Accessibility disconnected while bubble active (HyperOS watchdog)")
                        Toast.makeText(this@JarvisOverlayService, "Jarvis: Accessibility turned OFF — tap Perms to re-enable", Toast.LENGTH_LONG).show()
                        if (JarvisSession.memory.loadConfig().voiceOut && !JarvisSession.isRunning) {
                            JarvisSession.voice.speak("Heads up, Accessibility got turned off. Re-enable it in Jarvis Permissions.", JarvisSession.memory.loadConfig())
                        }
                    }
                } else if (accessWarnedOnce) {
                    accessWarnedOnce = false
                    if (!JarvisSession.isRunning && speech?.isListening() != true) {
                        setOrbState("J", "#22D3EE")
                        scheduleAutoDim()
                    }
                }

                // 2. Budget-aware Real-Time Mode auto-sleep after 5 minutes idle
                if (x24AccessibilityService.isRealtimeMode() && !JarvisSession.isRunning) {
                    val idleMs = System.currentTimeMillis() - x24AccessibilityService.lastActivityMs
                    if (idleMs > 5 * 60 * 1000L) {
                        JarvisSession.memory.saveConfig(JarvisSession.memory.loadConfig().copy(realtimeMode = false))
                        x24AccessibilityService.setRealtimeMode(false)
                        DiagnosticLog.log("ACCESS", "Real-Time auto-slept after 5 min idle (battery/budget saver)")
                    }
                }

                // 3. Persistent Deferred Task Queue ("when Wi-Fi / battery > 50%, run X")
                if (!JarvisSession.isRunning) {
                    val readyTasks = com.jonas.x24.agent.TaskQueueStore.popReadyTasks(this@JarvisOverlayService)
                    if (readyTasks.isNotEmpty()) {
                        val next = readyTasks.first()
                        DiagnosticLog.log("QUEUE", "Triggering queued task [${next.id}]: ${next.prompt.take(80)}")
                        JarvisSession.postLocalAssistantMessage("Running queued task: ${next.prompt}", speakIfEnabled = true)
                        JarvisSession.submitUserPrompt(next.prompt)
                    }
                }

                // 4. Companion Engine heartbeat (only if AccessibilityService isn't already running it 24/7!)
                if (x24AccessibilityService.instance == null) {
                    val compHint = com.jonas.x24.agent.CompanionEngine.tick(this@JarvisOverlayService)
                    if (!compHint.isNullOrBlank()) {
                        pendingNudgeText = compHint
                        setOrbState("!", "#F59E0B")
                        DiagnosticLog.log("COMPANION", "Hint: $compHint")
                        val cfgNow = JarvisSession.memory.loadConfig()
                        if (cfgNow.voiceOut && !JarvisSession.isRunning && speech?.isListening() != true) {
                            JarvisSession.voice.speak(compHint, cfgNow)
                            if (compHint.trimEnd().endsWith("?")) {
                                val estMs = (compHint.length * 52L).coerceIn(2200L, 6500L)
                                handler.postDelayed({
                                    if (!JarvisSession.isRunning && speech?.isListening() != true && !com.jonas.x24.agent.CallAssistant.isInCall) {
                                        startListening()
                                    }
                                }, estMs)
                            }
                        }
                    }
                    if (com.jonas.x24.agent.CalendarWeatherHelper.shouldRefreshWeather(this@JarvisOverlayService)) {
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                            com.jonas.x24.agent.CalendarWeatherHelper.fetchWeather(this@JarvisOverlayService)
                        }
                    }
                }
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 30_000L)
        }
    }

    private val autoDimRunnable = Runnable {
        if (!JarvisSession.isRunning && speech?.isListening() != true && currentConfirmId == null) {
            bubbleView?.animate()?.alpha(0.42f)?.setDuration(350L)?.start()
        }
    }

    private val nudgeCheckRunnable = object : Runnable {
        override fun run() {
            try {
                if (x24AccessibilityService.instance == null && !JarvisSession.isRunning && speech?.isListening() != true) {
                    val nudge = JarvisSession.proactive.checkBackgroundNudge()
                    if (!nudge.isNullOrBlank()) {
                        pendingNudgeText = nudge
                        setOrbState("!", "#F59E0B")
                        DiagnosticLog.log("OVERLAY", "Proactive nudge queued: $nudge")
                        Toast.makeText(this@JarvisOverlayService, "Jarvis: $nudge", Toast.LENGTH_LONG).show()
                        if (JarvisSession.memory.loadConfig().voiceOut) {
                            JarvisSession.voice.speak(nudge, JarvisSession.memory.loadConfig())
                        }
                    }
                }
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 5 * 60 * 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        JarvisSession.ensureInit(this)
        JarvisSession.addUiListener(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        speech = SmartSpeechListener(
            context = this,
            pauseTimeoutMs = JarvisSession.memory.loadConfig().pauseTimeoutMs,
            onPartial = { _ ->
                handler.post { setOrbState("…", "#F59E0B") }
            },
            onFinal = { text ->
                handler.post {
                    setOrbState("•", "#10B981")
                    JarvisSession.submitUserPrompt(text)
                }
            },
            onState = { listening, _ ->
                handler.post {
                    when {
                        listening -> setOrbState("…", "#F59E0B")
                        currentConfirmId != null -> setOrbState("?", "#F59E0B")
                        JarvisSession.isRunning -> setOrbState("•", "#10B981")
                        else -> {
                            setOrbState("J", "#22D3EE")
                            scheduleAutoDim()
                        }
                    }
                }
            }
        )

        ensureChannel()
        startForeground(NOTIF_ID, buildNotification("Floating bubble active (tap to speak)"))

        if (!Settings.canDrawOverlays(this)) {
            DiagnosticLog.log("OVERLAY", "Missing SYSTEM_ALERT_WINDOW permission")
            Toast.makeText(this, "Grant 'Display over other apps' in Jarvis → Perms", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }

        createBubble()
        scheduleAutoDim()
        if (JarvisSession.memory.loadConfig().shakeEnabled) {
            shakeDetector = ShakeDetector(this) {
                handler.post {
                    // NEVER trigger shake-to-talk when the floating Bubble is hidden/OFF!
                    if (!stealthMode && JarvisSession.memory.loadConfig().overlayEnabled && bubbleView?.visibility == View.VISIBLE) {
                        startListening()
                    }
                }
            }.also { it.start() }
        }
        JarvisSession.onOverlayAutoListenRequested = { forConfirm ->
            handler.post {
                if (forConfirm) syncConfirmPill()
                startListening(singleShot = true)
            }
        }
        handler.postDelayed(nudgeCheckRunnable, 2 * 60 * 1000L)
        handler.postDelayed(watchdogRunnable, 30_000L)
        com.jonas.x24.agent.CompanionEngine.startWatchers(this) { hint ->
            handler.post {
                pendingNudgeText = hint
                setOrbState("!", "#F59E0B")
                if (JarvisSession.memory.loadConfig().voiceOut && !JarvisSession.isRunning && speech?.isListening() != true) {
                    val expectsReply = hint.trimEnd().endsWith("?")
                    JarvisSession.voice.speak(
                        hint,
                        JarvisSession.memory.loadConfig(),
                        onFinished = if (expectsReply) {
                            {
                                if (!JarvisSession.isRunning && speech?.isListening() != true && !com.jonas.x24.agent.CallAssistant.isInCall) {
                                    startListening(singleShot = true)
                                }
                            }
                        } else null
                    )
                }
            }
        }
        DiagnosticLog.log("OVERLAY", "Floating bubble started (bubble-only mode)")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val keepHidden = intent?.getBooleanExtra(EXTRA_KEEP_HIDDEN, false) == true
        when (intent?.action) {
            ACTION_HIDE -> {
                // Persist user turning the bubble OFF so Volume-Up double-tap never pops it back alive!
                JarvisSession.memory.saveConfig(JarvisSession.memory.loadConfig().copy(overlayEnabled = false))
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OPEN_AND_LISTEN -> {
                val showBubble = !keepHidden && JarvisSession.memory.loadConfig().overlayEnabled
                val singleShot = intent.getBooleanExtra(EXTRA_SINGLE_SHOT, false)
                stealthMode = !showBubble
                bubbleView?.visibility = if (showBubble) View.VISIBLE else View.GONE
                if (bubbleView != null) startListening(singleShot = singleShot)
            }
            else -> {
                // Normal Bubble ON start
                stealthMode = false
                bubbleView?.visibility = View.VISIBLE
            }
        }
        return if (JarvisSession.memory.loadConfig().overlayEnabled) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(nudgeCheckRunnable)
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(autoDimRunnable)
        com.jonas.x24.agent.CompanionEngine.stopWatchers(this)
        shakeDetector?.stop()
        JarvisSession.onOverlayAutoListenRequested = null
        JarvisSession.removeUiListener(this)
        speech?.destroy()
        removeViews()
        isActive = false
        activeInstance = null
        DiagnosticLog.log("OVERLAY", "Floating bubble stopped")
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()

    private fun overlayType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    private fun createBubble() {
        isActive = true
        activeInstance = this
        val orb = TextView(this).apply {
            text = "J"
            gravity = Gravity.CENTER
            textSize = 20f
            setTextColor(Color.parseColor("#0B101B"))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#22D3EE"))
                setStroke(dp(2), Color.parseColor("#E2E8F0"))
            }
            elevation = dp(8).toFloat()
        }

        val params = WindowManager.LayoutParams(
            dp(54),
            dp(54),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - dp(68)
            y = resources.displayMetrics.heightPixels / 3
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        val longPress = Runnable {
            if (!moved) {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }

        orb.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    wakeOrb()
                    handler.postDelayed(longPress, 600L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (abs(dx) > dp(8) || abs(dy) > dp(8)) {
                        moved = true
                        handler.removeCallbacks(longPress)
                        params.x = (startX + dx.toInt()).coerceIn(0, resources.displayMetrics.widthPixels - dp(54))
                        params.y = (startY + dy.toInt()).coerceIn(dp(24), resources.displayMetrics.heightPixels - dp(80))
                        try { wm.updateViewLayout(orb, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    if (!moved) {
                        handleBubbleTap()
                    } else {
                        val screenW = resources.displayMetrics.widthPixels
                        params.x = if (params.x + dp(27) < screenW / 2) dp(8) else screenW - dp(62)
                        try { wm.updateViewLayout(orb, params) } catch (_: Exception) {}
                        scheduleAutoDim()
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = orb
        bubbleParams = params
        try {
            wm.addView(orb, params)
        } catch (e: Exception) {
            DiagnosticLog.err("OVERLAY", "Failed to add bubble view", e)
            stopSelf()
        }
    }

    private fun handleBubbleTap() {
        when {
            speech?.isListening() == true -> {
                speech?.finishNow()
            }
            JarvisSession.isRunning -> {
                JarvisSession.cancelRun()
                setOrbState("J", "#22D3EE")
                scheduleAutoDim()
            }
            else -> {
                val nudge = pendingNudgeText
                if (!nudge.isNullOrBlank()) {
                    pendingNudgeText = null
                    JarvisSession.postLocalAssistantMessage(nudge, speakIfEnabled = true, expectReply = true)
                } else {
                    startListening()
                }
            }
        }
    }

    private fun wakeOrb() {
        handler.removeCallbacks(autoDimRunnable)
        bubbleView?.animate()?.alpha(1.0f)?.setDuration(150L)?.start()
    }

    private fun scheduleAutoDim() {
        handler.removeCallbacks(autoDimRunnable)
        handler.postDelayed(autoDimRunnable, 6000L)
    }

    private fun setOrbState(glyph: String, hex: String) {
        wakeOrb()
        bubbleView?.text = glyph
        val bg = bubbleView?.background as? GradientDrawable ?: return
        bg.setColor(Color.parseColor(hex))
    }

    private fun syncConfirmPill() {
        val pending = JarvisSession.getPendingConfirmation()
        if (pending == null || pending.resolved) {
            hideConfirmPill()
            return
        }
        currentConfirmId = pending.id
        setOrbState("?", "#F59E0B")
        val label = "${pending.request.title}: ${pending.request.summary}".take(90)
        if (confirmPill == null) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(8), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.parseColor("#EE0B101B"))
                    setStroke(dp(1), Color.parseColor("#F59E0B"))
                }
            }
            val tv = TextView(this).apply {
                text = label
                textSize = 11f
                maxLines = 2
                setTextColor(Color.parseColor("#F59E0B"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnDeny = pillButton("No", "#EF4444") {
                JarvisSession.resolveConfirmation(currentConfirmId, false)
                hideConfirmPill()
            }
            val btnOk = pillButton("Yes", "#10B981") {
                JarvisSession.resolveConfirmation(currentConfirmId, true)
                hideConfirmPill()
            }
            row.addView(tv)
            row.addView(btnDeny)
            row.addView(btnOk)

            val lp = WindowManager.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.86).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(76)
            }
            tvConfirmInfo = tv
            confirmPill = row
            try {
                wm.addView(row, lp)
            } catch (e: Exception) {
                DiagnosticLog.err("OVERLAY", "Failed to add confirm pill", e)
            }
        } else {
            tvConfirmInfo?.text = label
            confirmPill?.visibility = View.VISIBLE
        }
    }

    private fun hideConfirmPill() {
        currentConfirmId = null
        confirmPill?.visibility = View.GONE
        if (!JarvisSession.isRunning && speech?.isListening() != true) {
            setOrbState("J", "#22D3EE")
            scheduleAutoDim()
        }
    }

    private fun pillButton(label: String, bgHex: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 11f
        isAllCaps = false
        setTextColor(Color.parseColor("#0B101B"))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor(bgHex))
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(30)
        ).apply { leftMargin = dp(6) }
        layoutParams = lp
        setPadding(dp(10), 0, dp(10), 0)
        minimumWidth = 0
        minWidth = 0
        setOnClickListener { onClick() }
    }

    private fun startListening(singleShot: Boolean = false) {
        wakeOrb()
        JarvisSession.voice.stop()
        FeedbackCue.playListenStart(this)
        setOrbState("…", "#F59E0B")
        speech?.start(singleShot = singleShot)
    }

    private fun removeViews() {
        try { confirmPill?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { bubbleView?.let { wm.removeView(it) } } catch (_: Exception) {}
        confirmPill = null
        bubbleView = null
    }

    // --- AgentListener ---

    override fun onStatus(status: String, running: Boolean) {
        handler.post {
            when {
                currentConfirmId != null -> setOrbState("?", "#F59E0B")
                running -> setOrbState("•", "#10B981")
                speech?.isListening() == true -> setOrbState("…", "#F59E0B")
                else -> {
                    setOrbState("J", "#22D3EE")
                    scheduleAutoDim()
                }
            }
        }
    }

    override fun onAddItem(item: TimelineItem) {
        handler.post {
            if (item is TimelineItem.ConfirmCard) {
                syncConfirmPill()
            }
        }
    }

    override fun onUpdateItem(item: TimelineItem) {
        handler.post {
            if (item is TimelineItem.ConfirmCard && item.resolved) {
                hideConfirmPill()
            }
        }
    }

    override suspend fun onRequestConfirmation(cardId: String, request: ConfirmationRequest): Boolean = false
    override fun onSpeak(text: String, expectReply: Boolean) {}

    // --- Foreground Notification ---

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Jarvis Floating Bubble", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val speakPi = PendingIntent.getService(
            this, 2, Intent(this, JarvisOverlayService::class.java).setAction(ACTION_OPEN_AND_LISTEN),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val hidePi = PendingIntent.getService(
            this, 1, Intent(this, JarvisOverlayService::class.java).setAction(ACTION_HIDE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud)
            .setContentTitle("Jarvis Bubble")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_btn_speak_now, "Speak", speakPi)
            .addAction(R.drawable.ic_close, "Hide", hidePi)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "jarvis_overlay_bubble"
        const val NOTIF_ID = 2402
        const val ACTION_HIDE = "com.jonas.x24.OVERLAY_HIDE"
        const val ACTION_OPEN_AND_LISTEN = "com.jonas.x24.OVERLAY_LISTEN"
        const val EXTRA_KEEP_HIDDEN = "keep_hidden"
        const val EXTRA_SINGLE_SHOT = "single_shot"

        @Volatile
        var isActive: Boolean = false

        @Volatile
        var stealthMode: Boolean = false

        @Volatile
        private var activeInstance: JarvisOverlayService? = null

        fun setTempHidden(hidden: Boolean) {
            val inst = activeInstance ?: return
            inst.handler.post {
                val vis = if (hidden || stealthMode) View.INVISIBLE else View.VISIBLE
                inst.bubbleView?.visibility = if (stealthMode) View.GONE else vis
                if (inst.currentConfirmId != null) inst.confirmPill?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            }
        }

        fun start(context: Context, openAndListen: Boolean = false, keepHidden: Boolean = false) {
            val intent = Intent(context, JarvisOverlayService::class.java).apply {
                if (openAndListen) action = ACTION_OPEN_AND_LISTEN
                if (keepHidden) putExtra(EXTRA_KEEP_HIDDEN, true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, JarvisOverlayService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
