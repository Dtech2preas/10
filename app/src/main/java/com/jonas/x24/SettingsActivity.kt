package com.jonas.x24

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.TextView
import android.widget.Toast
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
import com.jonas.x24.agent.LocalMemoryStore
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var memory: LocalMemoryStore
    private lateinit var tvMemoryList: TextView
    private var selectedProvider: AiProvider = AiProvider.GEMINI

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        memory = LocalMemoryStore(this)
        val cfg = memory.loadConfig()
        selectedProvider = cfg.provider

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
        val swConfirm = findViewById<MaterialSwitch>(R.id.swConfirmSensitive)
        val swAutoScreen = findViewById<MaterialSwitch>(R.id.swAutoReadScreen)
        val swVoice = findViewById<MaterialSwitch>(R.id.swVoiceOut)
        val btnSave = findViewById<Button>(R.id.btnSaveSettings)

        tvMemoryList = findViewById(R.id.tvMemoryList)
        val etNewNote = findViewById<EditText>(R.id.etNewNote)
        val btnAddNote = findViewById<Button>(R.id.btnAddNote)
        val btnClearMemory = findViewById<Button>(R.id.btnClearMemory)

        etWorkerUrl.setText(cfg.workerUrl)
        etApiKey.setText(cfg.apiKey)
        etModel.setText(cfg.model)
        etVisionModel.setText(cfg.visionModel)
        etMaxSteps.setText(cfg.maxSteps.toString())
        swConfirm.isChecked = cfg.confirmSensitive
        swAutoScreen.isChecked = cfg.autoReadScreen
        swVoice.isChecked = cfg.voiceOut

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
                    tilEndpoint.hint = "Azure Endpoint URL (resource or full chat/completions)"
                    tilApiKey.hint = "Azure API Key"
                    tilModel.hint = "Deployment / Model Name"
                    tvProviderHint.text = "Calls your Azure OpenAI / AI Foundry deployment directly with api-key header."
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
        findViewById<Chip>(R.id.chipModelLite).setOnClickListener { etModel.setText("gemini-2.5-flash-lite") }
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
            val updated = AgentConfig(
                provider = selectedProvider,
                workerUrl = etWorkerUrl.text?.toString().orEmpty(),
                apiKey = etApiKey.text?.toString().orEmpty(),
                model = etModel.text?.toString().orEmpty(),
                visionModel = etVisionModel.text?.toString().orEmpty(),
                maxSteps = etMaxSteps.text?.toString()?.toIntOrNull() ?: 8,
                confirmSensitive = swConfirm.isChecked,
                voiceOut = swVoice.isChecked,
                autoReadScreen = swAutoScreen.isChecked
            )
            memory.saveConfig(updated)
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

        renderNotes()
    }

    private fun renderNotes() {
        val formatted = memory.formatMemoryForPrompt()
        tvMemoryList.text = formatted.ifEmpty { "(No notes saved yet.)" }
    }
}
