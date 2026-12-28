package com.jonas.x24

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.jonas.x24.agent.AgentClient
import com.jonas.x24.agent.AgentConfig
import com.jonas.x24.agent.AiProvider
import com.jonas.x24.agent.AppMemoryStore
import com.jonas.x24.agent.BrainBackupManager
import com.jonas.x24.agent.LocalMemoryStore
import com.jonas.x24.agent.RoutinesManager
import com.jonas.x24.agent.TokenTracker
import com.jonas.x24.agent.TtsEngine
import com.jonas.x24.agent.VoiceEngine
import java.util.Locale
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var memory: LocalMemoryStore
    private lateinit var appMemory: AppMemoryStore
    private lateinit var tvMemoryList: TextView
    private lateinit var tvAppLayoutsHeader: TextView
    private lateinit var tvAppLayoutsList: TextView
    private lateinit var tvTokenMeter: TextView
    private lateinit var voiceEngine: VoiceEngine
    private var selectedProvider: AiProvider = AiProvider.GEMINI
    private var selectedTtsEngine: TtsEngine = TtsEngine.ANDROID_TTS
    private var selectedGeminiVoice: String = LocalMemoryStore.DEFAULT_GEMINI_VOICE
    private var selectedAzureVoice: String = "en-GB-RyanNeural"
    private var selectedAndroidVoice: String = ""
    private var selectedThinkingLevel: String = "minimal"
    private var selectedPersonality: String = "witty"
    private var selectedCopilotMode: String = "subtle"

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val (_, msg) = BrainBackupManager.importFromUri(this, uri, memory, appMemory)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            renderNotes()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        memory = LocalMemoryStore(this)
        appMemory = AppMemoryStore(this)
        voiceEngine = VoiceEngine(this)
        val cfg = memory.loadConfig()
        selectedProvider = cfg.provider
        selectedTtsEngine = cfg.ttsEngine
        selectedGeminiVoice = cfg.ttsVoice
        selectedAzureVoice = cfg.azureSpeechVoice
        selectedAndroidVoice = cfg.androidVoiceName
        selectedThinkingLevel = cfg.thinkingLevel
        selectedPersonality = cfg.personalityTone
        selectedCopilotMode = cfg.copilotMode

        val cgProvider = findViewById<ChipGroup>(R.id.cgProvider)
        val chipGemini = findViewById<Chip>(R.id.chipGemini)
        val chipAzure = findViewById<Chip>(R.id.chipAzure)
        val chipWorker = findViewById<Chip>(R.id.chipWorker)
        val tvProviderHint = findViewById<TextView>(R.id.tvProviderHint)

        val tilEndpoint = findViewById<TextInputLayout>(R.id.tilEndpoint)
        val tilApiKey = findViewById<TextInputLayout>(R.id.tilApiKey)
        val tilModel = findViewById<TextInputLayout>(R.id.tilModel)
        val tilVisionModel = findViewById<TextInputLayout>(R.id.tilVisionModel)
        val hsvGeminiPresets = findViewById<HorizontalScrollView>(R.id.hsvGeminiPresets)

        val etWorkerUrl = findViewById<TextInputEditText>(R.id.etWorkerUrl)
        val etApiKey = findViewById<TextInputEditText>(R.id.etApiKey)
        val etModel = findViewById<TextInputEditText>(R.id.etModel)
        val btnFetchModels = findViewById<Button>(R.id.btnFetchModels)
        val etVisionModel = findViewById<TextInputEditText>(R.id.etVisionModel)
        val etMaxSteps = findViewById<TextInputEditText>(R.id.etMaxSteps)
        val cgThinkingLevel = findViewById<ChipGroup>(R.id.cgThinkingLevel)
        when (selectedThinkingLevel.lowercase()) {
            "low" -> findViewById<Chip>(R.id.chipThinkLow).isChecked = true
            "medium" -> findViewById<Chip>(R.id.chipThinkMedium).isChecked = true
            "high" -> findViewById<Chip>(R.id.chipThinkHigh).isChecked = true
            else -> findViewById<Chip>(R.id.chipThinkMinimal).isChecked = true
        }
        cgThinkingLevel.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedThinkingLevel = when (checkedIds.firstOrNull()) {
                R.id.chipThinkLow -> "low"
                R.id.chipThinkMedium -> "medium"
                R.id.chipThinkHigh -> "high"
                else -> "minimal"
            }
        }
        val swConfirm = findViewById<MaterialSwitch>(R.id.swConfirmSensitive)
        val swAutoScreen = findViewById<MaterialSwitch>(R.id.swAutoReadScreen)
        val swVoice = findViewById<MaterialSwitch>(R.id.swVoiceOut)
        val swProactive = findViewById<MaterialSwitch>(R.id.swProactive)
        val swShake = findViewById<MaterialSwitch>(R.id.swShake)
        val swWakeWord = findViewById<MaterialSwitch>(R.id.swWakeWord)
        val etPicovoiceKey = findViewById<TextInputEditText>(R.id.etPicovoiceKey)
        val swReadNotifsAloud = findViewById<MaterialSwitch>(R.id.swReadNotifsAloud)
        val cgPersonality = findViewById<ChipGroup>(R.id.cgPersonality)
        val chipToneWitty = findViewById<Chip>(R.id.chipToneWitty)
        val chipToneWarm = findViewById<Chip>(R.id.chipToneWarm)
        val chipToneTactical = findViewById<Chip>(R.id.chipToneTactical)
        val chipToneShort = findViewById<Chip>(R.id.chipToneShort)
        val cgCopilot = findViewById<ChipGroup>(R.id.cgCopilot)
        val chipCopilotOff = findViewById<Chip>(R.id.chipCopilotOff)
        val chipCopilotSubtle = findViewById<Chip>(R.id.chipCopilotSubtle)
        val chipCopilotActive = findViewById<Chip>(R.id.chipCopilotActive)
        val chipCopilotChatty = findViewById<Chip>(R.id.chipCopilotChatty)
        val swCallAnnounce = findViewById<MaterialSwitch>(R.id.swCallAnnounce)
        val swClipboardWatch = findViewById<MaterialSwitch>(R.id.swClipboardWatch)
        val swBreakGuardian = findViewById<MaterialSwitch>(R.id.swBreakGuardian)
        val etAlarmBackup = findViewById<TextInputEditText>(R.id.etAlarmBackup)
        val etIgnoredNotifs = findViewById<TextInputEditText>(R.id.etIgnoredNotifs)
        val tvPauseLabel = findViewById<TextView>(R.id.tvPauseLabel)
        val sbPauseTimeout = findViewById<SeekBar>(R.id.sbPauseTimeout)
        val cgTtsEngine = findViewById<ChipGroup>(R.id.cgTtsEngine)
        val chipTtsAzure = findViewById<Chip>(R.id.chipTtsAzure)
        val chipTtsHybrid = findViewById<Chip>(R.id.chipTtsHybrid)
        val chipTtsGemini = findViewById<Chip>(R.id.chipTtsGemini)
        val chipTtsAndroid = findViewById<Chip>(R.id.chipTtsAndroid)
        val layoutAzureSpeechOpts = findViewById<LinearLayout>(R.id.layoutAzureSpeechOpts)
        val etAzureSpeechRegion = findViewById<TextInputEditText>(R.id.etAzureSpeechRegion)
        val etAzureSpeechKey = findViewById<TextInputEditText>(R.id.etAzureSpeechKey)
        val btnPickVoice = findViewById<Button>(R.id.btnPickVoice)
        val btnTestVoice = findViewById<Button>(R.id.btnTestVoice)
        val tilTtsModel = findViewById<TextInputLayout>(R.id.tilTtsModel)
        val etTtsModel = findViewById<TextInputEditText>(R.id.etTtsModel)
        val layoutAndroidVoiceTune = findViewById<LinearLayout>(R.id.layoutAndroidVoiceTune)
        val tvRateLabel = findViewById<TextView>(R.id.tvRateLabel)
        val sbSpeechRate = findViewById<SeekBar>(R.id.sbSpeechRate)
        val tvPitchLabel = findViewById<TextView>(R.id.tvPitchLabel)
        val sbSpeechPitch = findViewById<SeekBar>(R.id.sbSpeechPitch)
        val btnSave = findViewById<Button>(R.id.btnSaveSettings)

        tvMemoryList = findViewById(R.id.tvMemoryList)
        val etNewNote = findViewById<EditText>(R.id.etNewNote)
        val btnAddNote = findViewById<Button>(R.id.btnAddNote)
        val btnClearMemory = findViewById<Button>(R.id.btnClearMemory)
        tvAppLayoutsHeader = findViewById(R.id.tvAppLayoutsHeader)
        tvAppLayoutsList = findViewById(R.id.tvAppLayoutsList)
        tvTokenMeter = findViewById(R.id.tvTokenMeter)
        findViewById<Button>(R.id.btnResetMeter).setOnClickListener {
            TokenTracker.reset(this)
            renderNotes()
            Toast.makeText(this, "Token meter reset.", Toast.LENGTH_SHORT).show()
        }
        val btnClearAppLayouts = findViewById<Button>(R.id.btnClearAppLayouts)

        etWorkerUrl.setText(cfg.workerUrl)
        etApiKey.setText(cfg.apiKey)
        etModel.setText(cfg.model)
        etVisionModel.setText(cfg.visionModel)
        etMaxSteps.setText(cfg.maxSteps.toString())
        swConfirm.isChecked = cfg.confirmSensitive
        swAutoScreen.isChecked = cfg.autoReadScreen
        swVoice.isChecked = cfg.voiceOut
        swProactive.isChecked = cfg.proactiveEnabled
        swShake.isChecked = cfg.shakeEnabled
        swWakeWord.isChecked = cfg.wakeWordEnabled
        etPicovoiceKey.setText(cfg.picovoiceAccessKey)
        swReadNotifsAloud.isChecked = cfg.readNotifsAloud
        swCallAnnounce.isChecked = cfg.callAnnounceEnabled
        swClipboardWatch.isChecked = cfg.clipboardWatchEnabled
        swBreakGuardian.isChecked = cfg.breakGuardianEnabled
        etAlarmBackup.setText(cfg.alarmBackupNumber)
        when (selectedPersonality.lowercase()) {
            "warm" -> chipToneWarm.isChecked = true
            "tactical" -> chipToneTactical.isChecked = true
            "short" -> chipToneShort.isChecked = true
            else -> chipToneWitty.isChecked = true
        }
        cgPersonality.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedPersonality = when (checkedIds.firstOrNull()) {
                R.id.chipToneWarm -> "warm"
                R.id.chipToneTactical -> "tactical"
                R.id.chipToneShort -> "short"
                else -> "witty"
            }
        }
        when (selectedCopilotMode.lowercase()) {
            "off" -> chipCopilotOff.isChecked = true
            "active" -> chipCopilotActive.isChecked = true
            "chatty" -> chipCopilotChatty.isChecked = true
            else -> chipCopilotSubtle.isChecked = true
        }
        cgCopilot.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCopilotMode = when (checkedIds.firstOrNull()) {
                R.id.chipCopilotOff -> "off"
                R.id.chipCopilotActive -> "active"
                R.id.chipCopilotChatty -> "chatty"
                else -> "subtle"
            }
        }
        etIgnoredNotifs.setText(cfg.ignoredNotifPackages)
        etTtsModel.setText(cfg.ttsModel)
        etAzureSpeechRegion.setText(cfg.azureSpeechRegion)
        etAzureSpeechKey.setText(cfg.azureSpeechKey)

        // Pause timeout range: 1.2s .. 5.2s (progress 0..40 => 100ms per step)
        sbPauseTimeout.progress = (((cfg.pauseTimeoutMs - 1200L) / 100L).toInt()).coerceIn(0, 40)
        fun currentPauseMs(): Long = 1200L + (sbPauseTimeout.progress * 100L)

        sbSpeechRate.progress = (((cfg.speechRate - 0.6f) / 1.4f) * 80f).toInt().coerceIn(0, 80)
        sbSpeechPitch.progress = (((cfg.speechPitch - 0.7f) / 0.6f) * 60f).toInt().coerceIn(0, 60)

        fun currentRate(): Float = 0.6f + (sbSpeechRate.progress / 80f) * 1.4f
        fun currentPitch(): Float = 0.7f + (sbSpeechPitch.progress / 60f) * 0.6f

        fun updateVoiceUi() {
            val isAzureTts = selectedTtsEngine == TtsEngine.AZURE_TTS
            val isGeminiOnly = selectedTtsEngine == TtsEngine.GEMINI_TTS
            val isHybrid = selectedTtsEngine == TtsEngine.HYBRID
            val showAzureOpts = isAzureTts || (isHybrid && selectedProvider == AiProvider.AZURE)
            layoutAzureSpeechOpts.visibility = if (showAzureOpts) View.VISIBLE else View.GONE
            tilTtsModel.visibility = if (isGeminiOnly || (isHybrid && selectedProvider == AiProvider.GEMINI)) View.VISIBLE else View.GONE
            layoutAndroidVoiceTune.visibility = if (isGeminiOnly) View.GONE else View.VISIBLE
            btnPickVoice.text = when {
                isAzureTts || (isHybrid && selectedProvider == AiProvider.AZURE) ->
                    "Voice: ${selectedAzureVoice.removePrefix("en-").replace("Neural", "")}"
                isGeminiOnly || (isHybrid && selectedProvider == AiProvider.GEMINI) ->
                    "Voice: $selectedGeminiVoice"
                else -> if (selectedAndroidVoice.isBlank()) "Voice: Auto (offline)" else "Voice: ${selectedAndroidVoice.take(22)}"
            }
            tvRateLabel.text = String.format(Locale.US, "Speed: %.2fx", currentRate())
            tvPitchLabel.text = String.format(Locale.US, "Pitch: %.2fx", currentPitch())
            tvPauseLabel.text = String.format(Locale.US, "Mic wait after pause: %.1fs", currentPauseMs() / 1000f)
        }

        when (selectedTtsEngine) {
            TtsEngine.AZURE_TTS -> chipTtsAzure.isChecked = true
            TtsEngine.HYBRID -> chipTtsHybrid.isChecked = true
            TtsEngine.GEMINI_TTS -> chipTtsGemini.isChecked = true
            TtsEngine.ANDROID_TTS -> chipTtsAndroid.isChecked = true
        }
        updateVoiceUi()

        cgTtsEngine.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedTtsEngine = when (checkedIds.firstOrNull()) {
                R.id.chipTtsAzure -> TtsEngine.AZURE_TTS
                R.id.chipTtsHybrid -> TtsEngine.HYBRID
                R.id.chipTtsGemini -> TtsEngine.GEMINI_TTS
                else -> TtsEngine.ANDROID_TTS
            }
            updateVoiceUi()
        }

        val seekListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) = updateVoiceUi()
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }
        sbSpeechRate.setOnSeekBarChangeListener(seekListener)
        sbSpeechPitch.setOnSeekBarChangeListener(seekListener)
        sbPauseTimeout.setOnSeekBarChangeListener(seekListener)

        btnPickVoice.setOnClickListener {
            if (selectedTtsEngine == TtsEngine.AZURE_TTS || (selectedTtsEngine == TtsEngine.HYBRID && selectedProvider == AiProvider.AZURE)) {
                val labels = VoiceEngine.AZURE_VOICES.map { it.second }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Choose Azure Neural Voice")
                    .setItems(labels) { _, idx ->
                        selectedAzureVoice = VoiceEngine.AZURE_VOICES[idx].first
                        updateVoiceUi()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else if (selectedTtsEngine == TtsEngine.GEMINI_TTS) {
                val labels = VoiceEngine.GEMINI_VOICES.map { it.second }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Choose Gemini Voice")
                    .setItems(labels) { _, idx ->
                        selectedGeminiVoice = VoiceEngine.GEMINI_VOICES[idx].first
                        updateVoiceUi()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                val voices = voiceEngine.getAvailableAndroidVoices()
                if (voices.isEmpty()) {
                    Toast.makeText(this, "No extra system voices found yet; Auto will pick the best available.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val labels = (listOf("Auto (best local)") + voices.map { "${it.name} (${it.locale.displayLanguage})" }).toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Choose Phone Voice")
                    .setItems(labels) { _, idx ->
                        selectedAndroidVoice = if (idx == 0) "" else voices[idx - 1].name
                        updateVoiceUi()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        fun buildCurrentConfig(): AgentConfig = AgentConfig(
            provider = selectedProvider,
            workerUrl = etWorkerUrl.text?.toString().orEmpty(),
            apiKey = etApiKey.text?.toString().orEmpty(),
            model = etModel.text?.toString().orEmpty(),
            visionModel = etVisionModel.text?.toString().orEmpty(),
            maxSteps = etMaxSteps.text?.toString()?.toIntOrNull() ?: 25,
            confirmSensitive = swConfirm.isChecked,
            voiceOut = swVoice.isChecked,
            autoReadScreen = swAutoScreen.isChecked,
            proactiveEnabled = swProactive.isChecked,
            overlayEnabled = cfg.overlayEnabled,
            ttsEngine = selectedTtsEngine,
            ttsVoice = selectedGeminiVoice,
            ttsModel = etTtsModel.text?.toString().orEmpty(),
            androidVoiceName = selectedAndroidVoice,
            speechRate = currentRate(),
            speechPitch = currentPitch(),
            pauseTimeoutMs = currentPauseMs(),
            shakeEnabled = swShake.isChecked,
            ignoredNotifPackages = etIgnoredNotifs.text?.toString().orEmpty(),
            realtimeMode = cfg.realtimeMode,
            readNotifsAloud = swReadNotifsAloud.isChecked,
            thinkingLevel = selectedThinkingLevel,
            copilotMode = selectedCopilotMode,
            personalityTone = selectedPersonality,
            alarmBackupNumber = etAlarmBackup.text?.toString().orEmpty(),
            clipboardWatchEnabled = swClipboardWatch.isChecked,
            callAnnounceEnabled = swCallAnnounce.isChecked,
            breakGuardianEnabled = swBreakGuardian.isChecked,
            azureSpeechRegion = etAzureSpeechRegion.text?.toString().orEmpty(),
            azureSpeechVoice = selectedAzureVoice,
            azureSpeechKey = etAzureSpeechKey.text?.toString().orEmpty(),
            wakeWordEnabled = swWakeWord.isChecked,
            picovoiceAccessKey = etPicovoiceKey.text?.toString().orEmpty()
        )

        btnTestVoice.setOnClickListener {
            voiceEngine.speak(
                "Systems online. Jarvis is ready whenever you need me.",
                buildCurrentConfig(),
                forcePreview = true
            )
        }

        fun applyProviderUi(provider: AiProvider, swapDefaultModel: Boolean) {
            selectedProvider = provider
            when (provider) {
                AiProvider.GEMINI -> {
                    tilEndpoint.visibility = View.GONE
                    tilVisionModel.visibility = View.GONE
                    btnFetchModels.visibility = View.VISIBLE
                    hsvGeminiPresets.visibility = View.VISIBLE
                    tilApiKey.hint = "Google AI Studio API Key (AIza...)"
                    tilModel.hint = "Gemini Model ID (supports vision natively)"
                    tvProviderHint.text = "Direct Gemini API — tap Fetch to load every model available on your API key."
                }
                AiProvider.AZURE -> {
                    tilEndpoint.visibility = View.VISIBLE
                    tilVisionModel.visibility = View.GONE
                    btnFetchModels.visibility = View.GONE
                    hsvGeminiPresets.visibility = View.GONE
                    tilEndpoint.hint = "Microsoft Foundry / Azure OpenAI Endpoint URL"
                    tilApiKey.hint = "Azure / Foundry API Key"
                    tilModel.hint = "Deployment Name (e.g. gpt-5.4-mini)"
                    tvProviderHint.text = "Paste your .../openai/v1 endpoint (not /api/projects/...), API key, and deployment name."
                }
                AiProvider.WORKER -> {
                    tilEndpoint.visibility = View.VISIBLE
                    tilVisionModel.visibility = View.VISIBLE
                    btnFetchModels.visibility = View.GONE
                    hsvGeminiPresets.visibility = View.GONE
                    tilEndpoint.hint = "Cloudflare Worker URL (https://...)"
                    tilApiKey.hint = "Worker API Token (optional)"
                    tilModel.hint = "Workers AI Text Model"
                    tvProviderHint.text = "Uses your deployed worker.js proxy with Cloudflare Workers AI."
                }
            }
            if (swapDefaultModel) {
                etModel.setText(LocalMemoryStore.defaultModelFor(provider))
            }
        }

        when (cfg.provider) {
            AiProvider.GEMINI -> chipGemini.isChecked = true
            AiProvider.AZURE -> chipAzure.isChecked = true
            AiProvider.WORKER -> chipWorker.isChecked = true
        }
        applyProviderUi(cfg.provider, swapDefaultModel = false)

        cgProvider.setOnCheckedStateChangeListener { _, checkedIds ->
            val next = when (checkedIds.firstOrNull()) {
                R.id.chipAzure -> AiProvider.AZURE
                R.id.chipWorker -> AiProvider.WORKER
                else -> AiProvider.GEMINI
            }
            if (next != selectedProvider) {
                applyProviderUi(next, swapDefaultModel = true)
            }
        }

        findViewById<Chip>(R.id.chipModelFlash).setOnClickListener { etModel.setText("gemini-2.5-flash") }
        findViewById<Chip>(R.id.chipModelLite).setOnClickListener { etModel.setText("gemini-3.5-flash-lite") }
        findViewById<Chip>(R.id.chipModelPro).setOnClickListener { etModel.setText("gemini-2.5-pro") }

        val agentClient = AgentClient()
        btnFetchModels.setOnClickListener {
            val key = etApiKey.text?.toString().orEmpty().trim()
            if (key.isEmpty()) {
                Toast.makeText(this, "Paste your Google AI Studio API key first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnFetchModels.isEnabled = false
            btnFetchModels.text = "..."
            lifecycleScope.launch {
                val (models, err) = agentClient.fetchGeminiModels(key)
                btnFetchModels.isEnabled = true
                btnFetchModels.text = "Fetch"
                if (err != null || models.isEmpty()) {
                    Toast.makeText(this@SettingsActivity, "Could not fetch models: ${err ?: "none found"}", Toast.LENGTH_LONG).show()
                    return@launch
                }
                val labels = models.map { (id, display) ->
                    if (display.equals(id, ignoreCase = true)) id else "$display\n($id)"
                }.toTypedArray()
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Available Models (${models.size})")
                    .setItems(labels) { _, idx ->
                        etModel.setText(models[idx].first)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        btnSave.setOnClickListener {
            val updated = buildCurrentConfig()
            memory.saveConfig(updated)
            if (updated.wakeWordEnabled && updated.picovoiceAccessKey.isNotBlank()) {
                com.jonas.x24.agent.WakeWordEngine.start(applicationContext, updated.picovoiceAccessKey) {
                    val intent = android.content.Intent(applicationContext, com.jonas.x24.services.JarvisOverlayService::class.java).apply {
                        action = com.jonas.x24.services.JarvisOverlayService.ACTION_OPEN_AND_LISTEN
                        putExtra(com.jonas.x24.services.JarvisOverlayService.EXTRA_KEEP_HIDDEN, !updated.overlayEnabled)
                        putExtra(com.jonas.x24.services.JarvisOverlayService.EXTRA_SINGLE_SHOT, true)
                    }
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        applicationContext.startForegroundService(intent)
                    } else {
                        applicationContext.startService(intent)
                    }
                }
            } else {
                com.jonas.x24.agent.WakeWordEngine.stop()
            }
            Toast.makeText(this, "Saved (${selectedProvider.label}).", Toast.LENGTH_SHORT).show()
            finish()
        }

        btnAddNote.setOnClickListener {
            val note = etNewNote.text.toString().trim()
            if (memory.addMemoryNote(note)) {
                etNewNote.setText("")
                renderNotes()
            }
        }

        btnClearMemory.setOnClickListener {
            memory.clearMemoryNotes()
            renderNotes()
            Toast.makeText(this, "Memory cleared.", Toast.LENGTH_SHORT).show()
        }

        btnClearAppLayouts.setOnClickListener {
            appMemory.clearAll()
            renderNotes()
            Toast.makeText(this, "Learned app layouts cleared.", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnOpenBrain).setOnClickListener {
            startActivity(android.content.Intent(this, BrainActivity::class.java))
        }

        findViewById<Button>(R.id.btnOpenAgySessions).setOnClickListener {
            startActivity(android.content.Intent(this, AgySessionsActivity::class.java))
        }

        findViewById<Button>(R.id.btnOpenHelp).setOnClickListener {
            startActivity(android.content.Intent(this, HelpActivity::class.java))
        }

        findViewById<Button>(R.id.btnExportBrain).setOnClickListener {
            val (_, msg) = BrainBackupManager.exportToPublicDocuments(this, memory, appMemory)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnImportBrain).setOnClickListener {
            importBackupLauncher.launch(arrayOf("application/json", "*/*"))
        }

        renderNotes()
    }

    override fun onDestroy() {
        super.onDestroy()
        voiceEngine.shutdown()
    }

    private fun renderNotes() {
        val formatted = memory.formatMemoryForPrompt()
        tvMemoryList.text = formatted.ifEmpty { "(No notes saved yet.)" }
        val (apps, controls) = appMemory.getStats()
        tvAppLayoutsHeader.text = "Learned App Layouts ($apps apps · $controls buttons)"
        val extra = buildString {
            append(appMemory.formatSummary())
            append("\n\nFlow Macros:\n").append(appMemory.formatFlowsList())
            append("\n\nRoutines:\n").append(RoutinesManager(this@SettingsActivity).formatList())
            append("\n\nTermux Workflows:\n").append(memory.formatTermuxWorkflows())
        }
        tvAppLayoutsList.text = extra
        val budget = if (selectedProvider == AiProvider.AZURE) 100.0 else 10.0
        tvTokenMeter.text = TokenTracker.formatSummary(this, budget)
    }
}
