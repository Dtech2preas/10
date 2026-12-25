package com.jonas.x24.agent

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class LocalMemoryStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    fun loadConfig(): AgentConfig {
        val provider = AiProvider.fromId(prefs.getString(KEY_PROVIDER, AiProvider.GEMINI.id))
        val defaultModel = defaultModelFor(provider)
        return AgentConfig(
            provider = provider,
            workerUrl = prefs.getString(KEY_WORKER_URL, "") ?: "",
            apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
            model = prefs.getString(KEY_MODEL, defaultModel)?.takeIf { it.isNotBlank() } ?: defaultModel,
            visionModel = prefs.getString(KEY_VISION_MODEL, DEFAULT_WORKER_VISION_MODEL) ?: DEFAULT_WORKER_VISION_MODEL,
            maxSteps = prefs.getInt(KEY_MAX_STEPS, 8).coerceIn(1, 20),
            confirmSensitive = prefs.getBoolean(KEY_CONFIRM_SENSITIVE, true),
            voiceOut = prefs.getBoolean(KEY_VOICE_OUT, false),
            autoReadScreen = prefs.getBoolean(KEY_AUTO_READ_SCREEN, true)
        )
    }

    fun saveConfig(config: AgentConfig) {
        val defaultModel = defaultModelFor(config.provider)
        prefs.edit()
            .putString(KEY_PROVIDER, config.provider.id)
            .putString(KEY_WORKER_URL, config.workerUrl.trim().trimEnd('/'))
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_MODEL, config.model.trim().ifEmpty { defaultModel })
            .putString(KEY_VISION_MODEL, config.visionModel.trim().ifEmpty { DEFAULT_WORKER_VISION_MODEL })
            .putInt(KEY_MAX_STEPS, config.maxSteps.coerceIn(1, 20))
            .putBoolean(KEY_CONFIRM_SENSITIVE, config.confirmSensitive)
            .putBoolean(KEY_VOICE_OUT, config.voiceOut)
            .putBoolean(KEY_AUTO_READ_SCREEN, config.autoReadScreen)
            .apply()
    }

    fun getMemoryNotes(): List<String> {
        val raw = prefs.getString(KEY_MEMORY_NOTES, "[]") ?: "[]"
        return try {
            val type = object : TypeToken<List<String>>() {}.type
            gson.fromJson(raw, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addMemoryNote(note: String): Boolean {
        val clean = note.trim()
        if (clean.isEmpty()) return false
        val current = getMemoryNotes().toMutableList()
        if (current.any { it.equals(clean, ignoreCase = true) }) return false
        current.add(0, clean.take(300))
        while (current.size > 40) current.removeAt(current.lastIndex)
        saveMemoryNotes(current)
        return true
    }

    fun saveMemoryNotes(notes: List<String>) {
        prefs.edit().putString(KEY_MEMORY_NOTES, gson.toJson(notes)).apply()
    }

    fun clearMemoryNotes() {
        prefs.edit().remove(KEY_MEMORY_NOTES).apply()
    }

    fun formatMemoryForPrompt(): String {
        val notes = getMemoryNotes()
        if (notes.isEmpty()) return ""
        return notes.mapIndexed { idx, n -> "${idx + 1}. $n" }.joinToString("\n")
    }

    companion object {
        private const val PREFS_NAME = "jarvis_v2_prefs"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_WORKER_URL = "worker_url"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_VISION_MODEL = "vision_model"
        private const val KEY_MAX_STEPS = "max_steps"
        private const val KEY_CONFIRM_SENSITIVE = "confirm_sensitive"
        private const val KEY_VOICE_OUT = "voice_out"
        private const val KEY_AUTO_READ_SCREEN = "auto_read_screen"
        private const val KEY_MEMORY_NOTES = "memory_notes"

        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        const val DEFAULT_AZURE_MODEL = "gpt-4o-mini"
        const val DEFAULT_WORKER_MODEL = "@cf/meta/llama-3.3-70b-instruct-fp8-fast"
        const val DEFAULT_WORKER_VISION_MODEL = "@cf/meta/llama-3.2-11b-vision-instruct"

        fun defaultModelFor(provider: AiProvider): String = when (provider) {
            AiProvider.GEMINI -> DEFAULT_GEMINI_MODEL
            AiProvider.AZURE -> DEFAULT_AZURE_MODEL
            AiProvider.WORKER -> DEFAULT_WORKER_MODEL
        }
    }
}
