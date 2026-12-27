package com.jonas.x24

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.jonas.x24.agent.AgentListener
import com.jonas.x24.agent.ConfirmationRequest
import com.jonas.x24.agent.FeedbackCue
import com.jonas.x24.agent.GeminiLiveClient
import com.jonas.x24.agent.JarvisSession
import com.jonas.x24.agent.SmartSpeechListener
import com.jonas.x24.agent.TimelineItem
import com.jonas.x24.services.JarvisOverlayService
import com.jonas.x24.ui.JarvisWidgetProvider
import com.jonas.x24.ui.TimelineAdapter
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity(), AgentListener {

    private lateinit var adapter: TimelineAdapter
    private lateinit var rvTimeline: RecyclerView
    private lateinit var tvStatus: TextView
    private lateinit var etPrompt: EditText
    private lateinit var btnSend: MaterialButton
    private lateinit var btnMic: MaterialButton
    private lateinit var chipScreen: Chip
    private lateinit var chipRealtime: Chip
    private lateinit var chipGoal: Chip
    private lateinit var chipScreenshot: Chip
    private lateinit var chipVoice: Chip
    private lateinit var chipBubble: Chip
    private lateinit var chipLive: Chip

    private var speech: SmartSpeechListener? = null
    private var liveClient: GeminiLiveClient? = null
    private var isRunning = false
    private var syncingChips = false
    private var pendingSharedImageB64: String? = null

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startVoiceInput()
        else {
            chipLive.isChecked = false
            Toast.makeText(this, "Microphone permission is required for voice.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        JarvisSession.ensureInit(this)

        rvTimeline = findViewById(R.id.rvTimeline)
        tvStatus = findViewById(R.id.tvStatus)
        etPrompt = findViewById(R.id.etPrompt)
        btnSend = findViewById(R.id.btnSend)
        btnMic = findViewById(R.id.btnMic)
        chipScreen = findViewById(R.id.chipScreen)
        chipRealtime = findViewById(R.id.chipRealtime)
        chipGoal = findViewById(R.id.chipGoal)
        chipScreenshot = findViewById(R.id.chipScreenshot)
        chipVoice = findViewById(R.id.chipVoice)
        chipBubble = findViewById(R.id.chipBubble)
        chipLive = findViewById(R.id.chipLive)

        adapter = TimelineAdapter { cardId, approved ->
            JarvisSession.resolveConfirmation(cardId, approved)
        }
        rvTimeline.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvTimeline.adapter = adapter

        liveClient = GeminiLiveClient(
            onStatus = { status, live ->
                runOnUiThread {
                    tvStatus.text = status
                    syncingChips = true
                    chipLive.isChecked = live
                    syncingChips = false
                }
            },
            onTranscript = { chunk ->
                runOnUiThread {
                    if (chunk.isNotBlank()) {
                        tvStatus.text = "Live: ${chunk.take(36)}"
                    }
                }
            }
        )

        speech = SmartSpeechListener(
            context = this,
            pauseTimeoutMs = JarvisSession.memory.loadConfig().pauseTimeoutMs,
            onPartial = { partial ->
                runOnUiThread {
                    etPrompt.setText(partial)
                    etPrompt.setSelection(partial.length)
                }
            },
            onFinal = { text ->
                runOnUiThread {
                    btnMic.text = "Mic"
                    etPrompt.setText("")
                    submitPrompt(text)
                }
            },
            onState = { listening, msg ->
                runOnUiThread {
                    btnMic.text = if (listening) "Done" else "Mic"
                    if (!isRunning) tvStatus.text = msg
                }
            }
        )

        findViewById<MaterialButton>(R.id.btnLogs).setOnClickListener {
            startActivity(Intent(this, LogsActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btnPermissions).setOnClickListener {
            startActivity(Intent(this, PermissionsActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<ImageButton>(R.id.btnClear).setOnClickListener {
            speech?.cancel()
            liveClient?.stop()
            JarvisSession.clearAll()
        }
        btnMic.setOnClickListener {
            liveClient?.stop()
            if (speech?.isListening() == true) {
                speech?.finishNow()
                return@setOnClickListener
            }
            JarvisSession.voice.stop()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startVoiceInput()
            } else {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        btnSend.setOnClickListener {
            speech?.cancel()
            JarvisSession.voice.stop()
            if (isRunning) {
                JarvisSession.cancelRun()
            } else {
                val text = etPrompt.text.toString().trim()
                if (text.isNotEmpty() || pendingSharedImageB64 != null) {
                    submitPrompt(text.ifEmpty { "What is in this image?" })
                }
            }
        }

        chipScreen.setOnCheckedChangeListener { _, checked ->
            if (syncingChips) return@setOnCheckedChangeListener
            JarvisSession.memory.saveConfig(JarvisSession.memory.loadConfig().copy(autoReadScreen = checked))
        }
        chipRealtime.setOnCheckedChangeListener { _, checked ->
            if (syncingChips) return@setOnCheckedChangeListener
            JarvisSession.memory.saveConfig(JarvisSession.memory.loadConfig().copy(realtimeMode = checked))
            com.jonas.x24.services.x24AccessibilityService.setRealtimeMode(checked)
            Toast.makeText(
                this,
                if (checked) "Real-Time screen watch ON (fast 250ms scan, higher battery)" else "Real-Time screen watch OFF (battery-saving)",
                Toast.LENGTH_SHORT
            ).show()
        }
        chipGoal.setOnClickListener {
            val active = com.jonas.x24.agent.GoalManager.load(this)
            if (active.active) {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Active Goal")
                    .setMessage(com.jonas.x24.agent.GoalManager.formatStatus(this))
                    .setPositiveButton("Continue Now") { _, _ ->
                        JarvisSession.submitUserPrompt(active.nudgeText)
                        syncChips()
                    }
                    .setNeutralButton("Mark Finished") { _, _ ->
                        JarvisSession.cancelRun()
                        val msg = com.jonas.x24.agent.GoalManager.completeGoal(this)
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        syncChips()
                    }
                    .setNegativeButton("Cancel Goal") { _, _ ->
                        JarvisSession.cancelRun()
                        val msg = com.jonas.x24.agent.GoalManager.cancelGoal(this)
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        syncChips()
                    }
                    .setOnDismissListener { syncChips() }
                    .show()
            } else {
                val layout = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding(48, 24, 48, 8)
                }
                val etTitle = EditText(this).apply {
                    hint = "Goal (e.g. Win this Chess game)"
                    setText("")
                }
                val etIdle = EditText(this).apply {
                    hint = "Auto-continue after idle seconds (default 30)"
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    setText("30")
                }
                layout.addView(etTitle)
                layout.addView(etIdle)
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Start Continuous Goal")
                    .setMessage("Jarvis will stay on this task and automatically send \"continue\" whenever idle until marked finished.")
                    .setView(layout)
                    .setPositiveButton("Start") { _, _ ->
                        val title = etTitle.text.toString().trim().ifEmpty { "Keep going until finished" }
                        val secs = etIdle.text.toString().trim().toIntOrNull() ?: 30
                        com.jonas.x24.agent.GoalManager.startGoal(this, title, secs, "continue")
                        JarvisSession.submitUserPrompt("goal: $title")
                        syncChips()
                    }
                    .setNegativeButton("Cancel") { _, _ -> syncChips() }
                    .setOnCancelListener { syncChips() }
                    .show()
            }
        }
        chipVoice.setOnCheckedChangeListener { _, checked ->
            if (syncingChips) return@setOnCheckedChangeListener
            JarvisSession.memory.saveConfig(JarvisSession.memory.loadConfig().copy(voiceOut = checked))
        }
        chipBubble.setOnCheckedChangeListener { _, checked ->
            if (syncingChips) return@setOnCheckedChangeListener
            if (checked) {
                if (Settings.canDrawOverlays(this)) {
                    JarvisOverlayService.start(this)
                    JarvisSession.memory.saveConfig(JarvisSession.memory.loadConfig().copy(overlayEnabled = true))
                } else {
                    syncingChips = true
                    chipBubble.isChecked = false
                    syncingChips = false
                    Toast.makeText(this, "Allow 'Display over other apps' first.", Toast.LENGTH_LONG).show()
                    startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                            .setData(Uri.parse("package:$packageName"))
                    )
                }
            } else {
                JarvisOverlayService.stop(this)
                JarvisSession.memory.saveConfig(JarvisSession.memory.loadConfig().copy(overlayEnabled = false))
            }
        }
        chipLive.setOnCheckedChangeListener { _, checked ->
            if (syncingChips) return@setOnCheckedChangeListener
            if (checked) {
                speech?.cancel()
                JarvisSession.voice.stop()
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    FeedbackCue.playListenStart(this)
                    liveClient?.start(JarvisSession.memory.loadConfig())
                } else {
                    syncingChips = true; chipLive.isChecked = false; syncingChips = false
                    micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            } else {
                liveClient?.stop()
                tvStatus.text = "Ready"
            }
        }

        syncChips()
        if (JarvisSession.items.isEmpty()) {
            showWelcomeOrGreeting()
        } else {
            adapter.setItems(JarvisSession.items.toList())
            scrollToBottom()
        }

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(JarvisWidgetProvider.EXTRA_AUTO_LISTEN, false)) {
            intent.removeExtra(JarvisWidgetProvider.EXTRA_AUTO_LISTEN)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startVoiceInput()
            } else {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            return
        }
        if (intent.action == Intent.ACTION_SEND) {
            val type = intent.type.orEmpty()
            if (type.startsWith("text/")) {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
                if (sharedText.isNotEmpty()) {
                    etPrompt.setText("Help me with this:\n$sharedText")
                    Toast.makeText(this, "Shared text ready — tap Run.", Toast.LENGTH_SHORT).show()
                }
            } else if (type.startsWith("image/")) {
                val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) {
                    pendingSharedImageB64 = encodeUriToJpegB64(uri)
                    if (pendingSharedImageB64 != null) {
                        etPrompt.setText("Analyze this shared image.")
                        Toast.makeText(this, "Shared image attached — tap Run.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            intent.action = Intent.ACTION_MAIN
        }
    }

    private fun encodeUriToJpegB64(uri: Uri, maxWidth: Int = 768): String? {
        return try {
            val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return null
            val scaled = if (raw.width > maxWidth) {
                val ratio = maxWidth.toFloat() / raw.width.toFloat()
                val h = (raw.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(raw, maxWidth, h, true).also { raw.recycle() }
            } else raw
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 72, out)
            scaled.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    override fun onResume() {
        super.onResume()
        JarvisSession.addUiListener(this)
        JarvisSession.onAutoListenRequested = { forConfirm ->
            runOnUiThread {
                if (!isFinishing && hasWindowFocus() && liveClient?.isActive() != true &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                ) {
                    tvStatus.text = if (forConfirm) "Say yes or no..." else "Listening for follow-up..."
                    startVoiceInput()
                }
            }
        }
        syncChips()
        adapter.setItems(JarvisSession.items.toList())
        tvStatus.text = JarvisSession.currentStatus
        isRunning = JarvisSession.isRunning
        btnSend.text = if (isRunning) "Stop" else "Run"
        scrollToBottom()
    }

    override fun onPause() {
        super.onPause()
        JarvisSession.onAutoListenRequested = null
        JarvisSession.removeUiListener(this)
        speech?.cancel()
    }

    override fun onDestroy() {
        super.onDestroy()
        liveClient?.shutdown()
        speech?.destroy()
    }

    private fun syncChips() {
        val cfg = JarvisSession.memory.loadConfig()
        com.jonas.x24.services.x24AccessibilityService.setRealtimeMode(cfg.realtimeMode)
        syncingChips = true
        chipScreen.isChecked = cfg.autoReadScreen
        chipRealtime.isChecked = cfg.realtimeMode
        chipGoal.isChecked = com.jonas.x24.agent.GoalManager.load(this).active
        chipVoice.isChecked = cfg.voiceOut
        chipBubble.isChecked = JarvisOverlayService.isActive && !JarvisOverlayService.stealthMode && JarvisSession.memory.loadConfig().overlayEnabled
        chipLive.isChecked = liveClient?.isActive() == true
        syncingChips = false
    }

    private fun showWelcomeOrGreeting() {
        val cfg = JarvisSession.memory.loadConfig()
        if (!cfg.isConfigured()) {
            JarvisSession.postLocalAssistantMessage(
                "Jarvis v2.2 ready. Tap Config to add your Google AI Studio API key, and Perms to enable Accessibility, Battery Unrestricted, or the Floating Bubble."
            )
            return
        }
        lifecycleScope.launch {
            val greeting = JarvisSession.proactive.maybeGenerateGreeting(force = false)
            if (!greeting.isNullOrBlank()) {
                JarvisSession.postLocalAssistantMessage(
                    greeting,
                    speakIfEnabled = cfg.voiceOut,
                    expectReply = greeting.trimEnd().endsWith("?")
                )
            }
        }
    }

    private fun startVoiceInput() {
        FeedbackCue.playListenStart(this)
        speech?.start()
    }

    private fun submitPrompt(text: String) {
        val attachShot = chipScreenshot.isChecked
        val sharedImg = pendingSharedImageB64
        pendingSharedImageB64 = null
        chipScreenshot.isChecked = false
        etPrompt.setText("")
        JarvisSession.submitUserPrompt(
            text,
            attachScreenshot = attachShot,
            preloadedScreenshotBase64 = sharedImg
        )
    }

    private fun scrollToBottom() {
        if (adapter.itemCount > 0) {
            rvTimeline.smoothScrollToPosition(adapter.itemCount - 1)
        }
    }

    // --- AgentListener ---

    override fun onStatus(status: String, running: Boolean) {
        runOnUiThread {
            isRunning = running
            tvStatus.text = status
            btnSend.text = if (running) "Stop" else "Run"
        }
    }

    override fun onAddItem(item: TimelineItem) {
        runOnUiThread {
            adapter.addItem(item)
            scrollToBottom()
        }
    }

    override fun onUpdateItem(item: TimelineItem) {
        runOnUiThread {
            adapter.updateItem(item)
        }
    }

    override suspend fun onRequestConfirmation(cardId: String, request: ConfirmationRequest): Boolean = false
    override fun onSpeak(text: String, expectReply: Boolean) {}
}
