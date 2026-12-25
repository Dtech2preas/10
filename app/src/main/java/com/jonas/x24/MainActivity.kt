package com.jonas.x24

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognizerIntent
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
import com.jonas.x24.agent.AgentClient
import com.jonas.x24.agent.AgentListener
import com.jonas.x24.agent.AgentOrchestrator
import com.jonas.x24.agent.AppMemoryStore
import com.jonas.x24.agent.ConfirmationRequest
import com.jonas.x24.agent.LocalMemoryStore
import com.jonas.x24.agent.TermuxBridge
import com.jonas.x24.agent.TimelineItem
import com.jonas.x24.agent.VoiceEngine
import com.jonas.x24.commands.CommandManager
import com.jonas.x24.ui.TimelineAdapter
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity(), AgentListener {

    private lateinit var memory: LocalMemoryStore
    private lateinit var orchestrator: AgentOrchestrator
    private lateinit var adapter: TimelineAdapter
    private lateinit var voiceEngine: VoiceEngine

    private lateinit var rvTimeline: RecyclerView
    private lateinit var tvStatus: TextView
    private lateinit var etPrompt: EditText
    private lateinit var btnSend: MaterialButton
    private lateinit var chipScreen: Chip
    private lateinit var chipScreenshot: Chip
    private lateinit var chipVoice: Chip

    private var isRunning = false
    private val pendingConfirmations = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val confirmItems = ConcurrentHashMap<String, TimelineItem.ConfirmCard>()

    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull().orEmpty()
            if (spoken.isNotBlank()) {
                etPrompt.setText(spoken)
                submitPrompt(spoken)
            }
        }
    }

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startVoiceInput()
        else Toast.makeText(this, "Microphone permission is required for voice input.", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        memory = LocalMemoryStore(this)
        val appMemory = AppMemoryStore(this)
        voiceEngine = VoiceEngine(this).apply {
            onStatusNote = { note ->
                runOnUiThread {
                    if (!isRunning) tvStatus.text = note
                }
            }
        }
        val commands = CommandManager(this)
        val termux = TermuxBridge(this)
        val client = AgentClient()
        orchestrator = AgentOrchestrator(this, memory, appMemory, client, commands, termux, this)

        rvTimeline = findViewById(R.id.rvTimeline)
        tvStatus = findViewById(R.id.tvStatus)
        etPrompt = findViewById(R.id.etPrompt)
        btnSend = findViewById(R.id.btnSend)
        chipScreen = findViewById(R.id.chipScreen)
        chipScreenshot = findViewById(R.id.chipScreenshot)
        chipVoice = findViewById(R.id.chipVoice)

        adapter = TimelineAdapter { cardId, approved ->
            resolveConfirmation(cardId, approved)
        }
        rvTimeline.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvTimeline.adapter = adapter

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
            voiceEngine.stop()
            orchestrator.cancelActiveRun()
            orchestrator.clearHistory()
            adapter.setItems(emptyList())
            showWelcomeMessage()
        }
        findViewById<MaterialButton>(R.id.btnMic).setOnClickListener {
            voiceEngine.stop()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startVoiceInput()
            } else {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        btnSend.setOnClickListener {
            voiceEngine.stop()
            if (isRunning) {
                orchestrator.cancelActiveRun()
            } else {
                val text = etPrompt.text.toString().trim()
                if (text.isNotEmpty()) submitPrompt(text)
            }
        }

        chipScreen.setOnCheckedChangeListener { _, checked ->
            memory.saveConfig(memory.loadConfig().copy(autoReadScreen = checked))
        }
        chipVoice.setOnCheckedChangeListener { _, checked ->
            memory.saveConfig(memory.loadConfig().copy(voiceOut = checked))
        }

        syncChips()
        showWelcomeMessage()
    }

    override fun onResume() {
        super.onResume()
        syncChips()
    }

    override fun onDestroy() {
        super.onDestroy()
        voiceEngine.shutdown()
        pendingConfirmations.values.forEach { it.complete(false) }
        pendingConfirmations.clear()
    }

    private fun syncChips() {
        val cfg = memory.loadConfig()
        chipScreen.isChecked = cfg.autoReadScreen
        chipVoice.isChecked = cfg.voiceOut
    }

    private fun showWelcomeMessage() {
        val cfg = memory.loadConfig()
        val hint = if (!cfg.isConfigured()) {
            "Jarvis v2 ready. Tap Config to paste your Google AI Studio API key (or switch to Azure / Worker), and Perms to enable Accessibility, Notifications, or Termux RUN_COMMAND."
        } else {
            "Jarvis v2 ready (${cfg.provider.label} · ${cfg.model}). Ask me to read/navigate your screen, open apps, check notifications, or run an approved Termux command."
        }
        adapter.addItem(TimelineItem.AssistantMessage("welcome", hint))
    }

    private fun startVoiceInput() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to Jarvis...")
        }
        try {
            speechLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Speech recognition unavailable on this device.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun submitPrompt(text: String) {
        val attachShot = chipScreenshot.isChecked
        chipScreenshot.isChecked = false
        etPrompt.setText("")

        lifecycleScope.launch(Dispatchers.Main) {
            orchestrator.runTurn(text, attachScreenshot = attachShot)
        }
    }

    private fun resolveConfirmation(cardId: String, approved: Boolean) {
        val existing = confirmItems.remove(cardId)
        if (existing != null) {
            adapter.updateItem(existing.copy(resolved = true, approved = approved))
        }
        pendingConfirmations.remove(cardId)?.complete(approved)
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

    override suspend fun onRequestConfirmation(cardId: String, request: ConfirmationRequest): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingConfirmations[cardId] = deferred
        val card = TimelineItem.ConfirmCard(cardId, request)
        confirmItems[cardId] = card
        runOnUiThread {
            adapter.addItem(card)
            scrollToBottom()
        }
        return try {
            deferred.await()
        } finally {
            pendingConfirmations.remove(cardId)
            confirmItems.remove(cardId)
        }
    }

    override fun onSpeak(text: String) {
        runOnUiThread {
            voiceEngine.speak(text, memory.loadConfig())
        }
    }
}
