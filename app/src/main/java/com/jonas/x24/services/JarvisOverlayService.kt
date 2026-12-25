package com.jonas.x24.services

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
import android.widget.EditText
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
 * Draggable Floating Jarvis Bubble overlay + expandable voice/text/approval card
 * that works over any app without leaving what you're doing.
 */
class JarvisOverlayService : Service(), AgentListener {

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var cardView: LinearLayout? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var tvCardStatus: TextView? = null
    private var tvCardReply: TextView? = null
    private var etCardInput: EditText? = null
    private var layoutConfirm: LinearLayout? = null
    private var tvConfirmInfo: TextView? = null
    private var currentConfirmId: String? = null

    private var speech: SmartSpeechListener? = null
    private var shakeDetector: ShakeDetector? = null
    private var isCardOpen = false
    private var pendingNudgeText: String? = null

    private val autoDimRunnable = Runnable {
        if (!isCardOpen && !JarvisSession.isRunning) {
            bubbleView?.animate()?.alpha(0.42f)?.setDuration(350L)?.start()
        }
    }

    private val nudgeCheckRunnable = object : Runnable {
        override fun run() {
            try {
                if (!JarvisSession.isRunning && !isCardOpen) {
                    val nudge = JarvisSession.proactive.checkBackgroundNudge()
                    if (!nudge.isNullOrBlank()) {
                        pendingNudgeText = nudge
                        setOrbColor("#F59E0B") // warm amber pulse
                        DiagnosticLog.log("OVERLAY", "Proactive nudge queued: $nudge")
                        Toast.makeText(this@JarvisOverlayService, "Jarvis: $nudge", Toast.LENGTH_LONG).show()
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
            onPartial = { partial ->
                handler.post {
                    tvCardStatus?.text = "Listening..."
                    etCardInput?.setText(partial)
                    setOrbColor("#F59E0B")
                }
            },
            onFinal = { text ->
                handler.post {
                    etCardInput?.setText("")
                    tvCardReply?.text = "You: $text"
                    JarvisSession.submitUserPrompt(text)
                }
            },
            onState = { listening, msg ->
                handler.post {
                    tvCardStatus?.text = msg
                    setOrbColor(if (listening) "#F59E0B" else if (JarvisSession.isRunning) "#10B981" else "#22D3EE")
                }
            }
        )

        ensureChannel()
        startForeground(NOTIF_ID, buildNotification("Floating bubble active"))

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
                    wakeOrb()
                    if (!isCardOpen) showCard()
                    startListening()
                }
            }.also { it.start() }
        }
        JarvisSession.onOverlayAutoListenRequested = { forConfirm ->
            handler.post {
                if (isCardOpen) {
                    tvCardStatus?.text = if (forConfirm) "Say yes or no..." else "Listening for follow-up..."
                    speech?.start()
                }
            }
        }
        handler.postDelayed(nudgeCheckRunnable, 2 * 60 * 1000L)
        DiagnosticLog.log("OVERLAY", "Floating bubble started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OPEN_AND_LISTEN -> {
                if (bubbleView != null) {
                    showCard()
                    startListening()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(nudgeCheckRunnable)
        handler.removeCallbacks(autoDimRunnable)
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
                        if (isCardOpen) {
                            hideCard()
                        } else {
                            showCard()
                            val nudge = pendingNudgeText
                            if (!nudge.isNullOrBlank()) {
                                pendingNudgeText = null
                                tvCardReply?.text = nudge
                                JarvisSession.postLocalAssistantMessage(nudge, speakIfEnabled = true, expectReply = true)
                            } else {
                                startListening()
                            }
                        }
                    } else {
                        // Snap to nearest horizontal edge
                        val screenW = resources.displayMetrics.widthPixels
                        params.x = if (params.x + dp(27) < screenW / 2) dp(8) else screenW - dp(62)
                        try { wm.updateViewLayout(orb, params) } catch (_: Exception) {}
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

    private fun wakeOrb() {
        handler.removeCallbacks(autoDimRunnable)
        bubbleView?.animate()?.alpha(1.0f)?.setDuration(150L)?.start()
    }

    private fun scheduleAutoDim() {
        handler.removeCallbacks(autoDimRunnable)
        handler.postDelayed(autoDimRunnable, 6000L)
    }

    private fun setOrbColor(hex: String) {
        wakeOrb()
        val bg = bubbleView?.background as? GradientDrawable ?: return
        bg.setColor(Color.parseColor(hex))
        if (hex == "#22D3EE" && !isCardOpen) scheduleAutoDim()
    }

    private fun showCard() {
        if (cardView != null) {
            isCardOpen = true
            cardView?.visibility = View.VISIBLE
            syncPendingConfirm()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#EE131B2E"))
                setStroke(dp(1), Color.parseColor("#22D3EE"))
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val status = TextView(this).apply {
            text = JarvisSession.currentStatus
            textSize = 12f
            setTextColor(Color.parseColor("#22D3EE"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnOpen = miniButton("App") {
            hideCard()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val btnClose = miniButton("X") { hideCard() }
        header.addView(status)
        header.addView(btnOpen)
        header.addView(btnClose)
        container.addView(header)

        val reply = TextView(this).apply {
            text = JarvisSession.lastAssistantReply.ifBlank { "Tap Mic or type below." }
            textSize = 13f
            setTextColor(Color.parseColor("#F1F5F9"))
            maxLines = 5
            setPadding(0, dp(6), 0, dp(8))
        }
        container.addView(reply)

        // Inline Approve / Deny row (hidden unless a confirmation is pending)
        val confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#0B101B"))
                setStroke(dp(1), Color.parseColor("#F59E0B"))
            }
        }
        val confirmText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#F59E0B"))
        }
        val confirmBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        confirmBtns.addView(miniButton("Deny") {
            JarvisSession.resolveConfirmation(currentConfirmId, false)
            confirmRow.visibility = View.GONE
        })
        confirmBtns.addView(miniButton("Approve") {
            JarvisSession.resolveConfirmation(currentConfirmId, true)
            confirmRow.visibility = View.GONE
        })
        confirmRow.addView(confirmText)
        confirmRow.addView(confirmBtns)
        container.addView(confirmRow)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val input = EditText(this).apply {
            hint = "Ask Jarvis..."
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 13f
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnMic = miniButton("Mic") {
            if (speech?.isListening() == true) speech?.finishNow() else startListening()
        }
        val btnSend = miniButton("Go") {
            if (JarvisSession.isRunning) {
                JarvisSession.cancelRun()
            } else {
                val txt = input.text.toString().trim()
                if (txt.isNotEmpty()) {
                    input.setText("")
                    JarvisSession.submitUserPrompt(txt)
                } else {
                    startListening()
                }
            }
        }
        inputRow.addView(input)
        inputRow.addView(btnMic)
        inputRow.addView(btnSend)
        container.addView(inputRow)

        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.90).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(90)
        }

        tvCardStatus = status
        tvCardReply = reply
        etCardInput = input
        layoutConfirm = confirmRow
        tvConfirmInfo = confirmText
        cardView = container
        cardParams = params
        isCardOpen = true

        try {
            wm.addView(container, params)
            syncPendingConfirm()
        } catch (e: Exception) {
            DiagnosticLog.err("OVERLAY", "Failed to add card view", e)
        }
    }

    private fun hideCard() {
        speech?.cancel()
        isCardOpen = false
        cardView?.visibility = View.GONE
        setOrbColor("#22D3EE")
        scheduleAutoDim()
    }

    private fun startListening() {
        wakeOrb()
        JarvisSession.voice.stop()
        FeedbackCue.playListenStart(this)
        speech?.start()
    }

    private fun syncPendingConfirm() {
        val pending = JarvisSession.getPendingConfirmation()
        if (pending != null && !pending.resolved) {
            currentConfirmId = pending.id
            tvConfirmInfo?.text = "${pending.request.title}\n${pending.request.summary}\n${pending.request.detail}"
            layoutConfirm?.visibility = View.VISIBLE
        } else {
            currentConfirmId = null
            layoutConfirm?.visibility = View.GONE
        }
    }

    private fun miniButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 11f
        isAllCaps = false
        setTextColor(Color.parseColor("#0B101B"))
        setBackgroundColor(Color.parseColor("#22D3EE"))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(32)
        ).apply { leftMargin = dp(4) }
        layoutParams = lp
        setPadding(dp(8), 0, dp(8), 0)
        minimumWidth = 0
        minWidth = 0
        setOnClickListener { onClick() }
    }

    private fun removeViews() {
        try { cardView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { bubbleView?.let { wm.removeView(it) } } catch (_: Exception) {}
        cardView = null
        bubbleView = null
    }

    // --- AgentListener ---

    override fun onStatus(status: String, running: Boolean) {
        handler.post {
            tvCardStatus?.text = status
            setOrbColor(if (running) "#10B981" else "#22D3EE")
        }
    }

    override fun onAddItem(item: TimelineItem) {
        handler.post {
            when (item) {
                is TimelineItem.AssistantMessage -> tvCardReply?.text = item.text
                is TimelineItem.ToolCard -> tvCardStatus?.text = "Tool: ${item.toolName}"
                is TimelineItem.ConfirmCard -> {
                    if (!isCardOpen) showCard()
                    syncPendingConfirm()
                }
                else -> {}
            }
        }
    }

    override fun onUpdateItem(item: TimelineItem) {
        handler.post {
            if (item is TimelineItem.ConfirmCard && item.resolved) {
                layoutConfirm?.visibility = View.GONE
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
            .addAction(R.drawable.ic_close, "Hide", hidePi)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "jarvis_overlay_bubble"
        const val NOTIF_ID = 2402
        const val ACTION_HIDE = "com.jonas.x24.OVERLAY_HIDE"
        const val ACTION_OPEN_AND_LISTEN = "com.jonas.x24.OVERLAY_LISTEN"

        @Volatile
        var isActive: Boolean = false

        @Volatile
        private var activeInstance: JarvisOverlayService? = null

        fun setTempHidden(hidden: Boolean) {
            val inst = activeInstance ?: return
            inst.handler.post {
                val vis = if (hidden) View.INVISIBLE else View.VISIBLE
                if (inst.isCardOpen) inst.cardView?.visibility = vis
                inst.bubbleView?.visibility = vis
            }
        }

        fun start(context: Context, openAndListen: Boolean = false) {
            val intent = Intent(context, JarvisOverlayService::class.java).apply {
                if (openAndListen) action = ACTION_OPEN_AND_LISTEN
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
