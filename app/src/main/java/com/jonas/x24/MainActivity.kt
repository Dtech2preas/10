package com.jonas.x24

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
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
import com.jonas.x24.agent.JarvisSession
import com.jonas.x24.agent.SmartSpeechListener
import com.jonas.x24.agent.TimelineItem
import com.jonas.x24.services.JarvisOverlayService
import com.jonas.x24.ui.TimelineAdapter
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity(), AgentListener {

    private lateinit var adapter: TimelineAdapter
    private lateinit var rvTimeline: RecyclerView
    private lateinit var tvStatus: TextView
    private lateinit var etPrompt: EditText
    private lateinit var btnSend: MaterialButton
    private lateinit var btnMic: MaterialButton
    private lateinit var chipScreen: Chip
    private lateinit var chipScreenshot: Chip
    private lateinit var chipVoice: Chip
    private lateinit var chipBubble: Chip

    private var speech: SmartSpeechListener? = null
    private var isRunning = false
    private var syncingChips = false

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startVoiceInput()
        else Toast.makeText(this, "Microphone permission is required for voice input.", Toast.LENGTH_SHORT).show()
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
        chipScreenshot = findViewById(R.id.chipScreenshot)
        chipVoice = findViewById(R.id.chipVoice)
        chipBubble = findViewById(R.id.chipBubble)

        adapter = TimelineAdapter { cardId, approved ->
            JarvisSession.resolveConfirmation(cardId, approved)
        }
        rvTimeline.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvTimeline.adapter = adapter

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
            JarvisSession.clearAll()
        }
        btnMic.setOnClickListener {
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
                if (text.isNotEmpty()) submitPrompt(text)
            }
        }

        chipScreen.setOnCheckedChangeListener { _, checked ->
            if (syncingChips) return@setOnCheckedChangeListener
            JarvisSession.memory.saveConfig(JarvisSession.memory.loadConfig().copy(autoReadScreen = checked))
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

        syncChips()
        if (JarvisSession.items.isEmpty()) {
            showWelcomeOrGreeting()
        } else {
            adapter.setItems(JarvisSession.items.toList())
            scrollToBottom()
        }
    }

    override fun onResume() {
        super.onResume()
        JarvisSession.addUiListener(this)
        JarvisSession.onAutoListenRequested = { forConfirm ->
            runOnUiThread {
                if (!isFinishing && hasWindowFocus() &&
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
        speech?.destroy()
    }

    private fun syncChips() {
        val cfg = JarvisSession.memory.loadConfig()
        syncingChips = true
        chipScreen.isChecked = cfg.autoReadScreen
        chipVoice.isChecked = cfg.voiceOut
        chipBubble.isChecked = JarvisOverlayService.isActive
        syncingChips = false
    }

    private fun showWelcomeOrGreeting() {
        val cfg = JarvisSession.memory.loadConfig()
        if (!cfg.isConfigured()) {
            JarvisSession.postLocalAssistantMessage(
                "Jarvis v2 ready. Tap Config to paste your Google AI Studio API key, and Perms to turn on Accessibility, Battery Unrestricted, or the Floating Bubble."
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
        speech?.start()
    }

    private fun submitPrompt(text: String) {
        val attachShot = chipScreenshot.isChecked
        chipScreenshot.isChecked = false
        etPrompt.setText("")
        JarvisSession.submitUserPrompt(text, attachScreenshot = attachShot)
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
