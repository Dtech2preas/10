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
        // One-time v2.6 migration: switch existing users to instant Phone Voice (ANDROID_TTS)
        if (!prefs.getBoolean(KEY_MIGRATED_ANDROID_TTS_V26, false)) {
            prefs.edit()
                .putString(KEY_TTS_ENGINE, TtsEngine.ANDROID_TTS.id)
                .putBoolean(KEY_MIGRATED_ANDROID_TTS_V26, true)
                .apply()
        }
        return AgentConfig(
            provider = provider,
            workerUrl = prefs.getString(KEY_WORKER_URL, "") ?: "",
            apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
            model = prefs.getString(KEY_MODEL, defaultModel)?.takeIf { it.isNotBlank() } ?: defaultModel,
            visionModel = prefs.getString(KEY_VISION_MODEL, DEFAULT_WORKER_VISION_MODEL) ?: DEFAULT_WORKER_VISION_MODEL,
            maxSteps = prefs.getInt(KEY_MAX_STEPS, 25).coerceIn(0, 250),
            confirmSensitive = prefs.getBoolean(KEY_CONFIRM_SENSITIVE, true),
            voiceOut = prefs.getBoolean(KEY_VOICE_OUT, true),
            autoReadScreen = prefs.getBoolean(KEY_AUTO_READ_SCREEN, true),
            proactiveEnabled = prefs.getBoolean(KEY_PROACTIVE_ENABLED, true),
            overlayEnabled = prefs.getBoolean(KEY_OVERLAY_ENABLED, false),
            ttsEngine = TtsEngine.fromId(prefs.getString(KEY_TTS_ENGINE, TtsEngine.ANDROID_TTS.id)),
            ttsVoice = prefs.getString(KEY_TTS_VOICE, DEFAULT_GEMINI_VOICE)?.takeIf { it.isNotBlank() } ?: DEFAULT_GEMINI_VOICE,
            ttsModel = prefs.getString(KEY_TTS_MODEL, DEFAULT_TTS_MODEL)?.takeIf { it.isNotBlank() } ?: DEFAULT_TTS_MODEL,
            androidVoiceName = prefs.getString(KEY_ANDROID_VOICE, "") ?: "",
            speechRate = prefs.getFloat(KEY_SPEECH_RATE, 1.12f).coerceIn(0.6f, 2.0f),
            speechPitch = prefs.getFloat(KEY_SPEECH_PITCH, 0.94f).coerceIn(0.6f, 1.5f),
            pauseTimeoutMs = prefs.getLong(KEY_PAUSE_TIMEOUT_MS, 2600L).coerceIn(1200L, 6000L),
            shakeEnabled = prefs.getBoolean(KEY_SHAKE_ENABLED, false),
            ignoredNotifPackages = prefs.getString(KEY_IGNORED_NOTIF_PKGS, "") ?: "",
            realtimeMode = prefs.getBoolean(KEY_REALTIME_MODE, false),
            readNotifsAloud = prefs.getBoolean(KEY_READ_NOTIFS_ALOUD, false),
            thinkingLevel = prefs.getString(KEY_THINKING_LEVEL, "minimal")?.takeIf { it.isNotBlank() } ?: "minimal",
            copilotMode = prefs.getString(KEY_COPILOT_MODE, "subtle")?.takeIf { it.isNotBlank() } ?: "subtle",
            personalityTone = prefs.getString(KEY_PERSONALITY_TONE, "witty")?.takeIf { it.isNotBlank() } ?: "witty",
            alarmBackupNumber = prefs.getString(KEY_ALARM_BACKUP_NUMBER, "") ?: "",
            clipboardWatchEnabled = prefs.getBoolean(KEY_CLIPBOARD_WATCH, true),
            callAnnounceEnabled = prefs.getBoolean(KEY_CALL_ANNOUNCE, true),
            breakGuardianEnabled = prefs.getBoolean(KEY_BREAK_GUARDIAN, true),
            azureSpeechRegion = prefs.getString(KEY_AZURE_SPEECH_REGION, "southafricanorth")?.takeIf { it.isNotBlank() } ?: "southafricanorth",
            azureSpeechVoice = prefs.getString(KEY_AZURE_SPEECH_VOICE, "en-GB-RyanNeural")?.takeIf { it.isNotBlank() } ?: "en-GB-RyanNeural",
            azureSpeechKey = prefs.getString(KEY_AZURE_SPEECH_KEY, "") ?: "",
            wakeWordEnabled = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false),
            picovoiceAccessKey = prefs.getString(KEY_PICOVOICE_KEY, "") ?: ""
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
            .putInt(KEY_MAX_STEPS, config.maxSteps.coerceIn(0, 250))
            .putBoolean(KEY_CONFIRM_SENSITIVE, config.confirmSensitive)
            .putBoolean(KEY_VOICE_OUT, config.voiceOut)
            .putBoolean(KEY_AUTO_READ_SCREEN, config.autoReadScreen)
            .putBoolean(KEY_PROACTIVE_ENABLED, config.proactiveEnabled)
            .putBoolean(KEY_OVERLAY_ENABLED, config.overlayEnabled)
            .putString(KEY_TTS_ENGINE, config.ttsEngine.id)
            .putString(KEY_TTS_VOICE, config.ttsVoice.trim().ifEmpty { DEFAULT_GEMINI_VOICE })
            .putString(KEY_TTS_MODEL, config.ttsModel.trim().ifEmpty { DEFAULT_TTS_MODEL })
            .putString(KEY_ANDROID_VOICE, config.androidVoiceName.trim())
            .putFloat(KEY_SPEECH_RATE, config.speechRate.coerceIn(0.6f, 2.0f))
            .putFloat(KEY_SPEECH_PITCH, config.speechPitch.coerceIn(0.6f, 1.5f))
            .putLong(KEY_PAUSE_TIMEOUT_MS, config.pauseTimeoutMs.coerceIn(1200L, 6000L))
            .putBoolean(KEY_SHAKE_ENABLED, config.shakeEnabled)
            .putString(KEY_IGNORED_NOTIF_PKGS, config.ignoredNotifPackages.trim())
            .putBoolean(KEY_REALTIME_MODE, config.realtimeMode)
            .putBoolean(KEY_READ_NOTIFS_ALOUD, config.readNotifsAloud)
            .putString(KEY_THINKING_LEVEL, config.thinkingLevel.trim().lowercase().ifEmpty { "minimal" })
            .putString(KEY_COPILOT_MODE, config.copilotMode.trim().lowercase().ifEmpty { "subtle" })
            .putString(KEY_PERSONALITY_TONE, config.personalityTone.trim().lowercase().ifEmpty { "witty" })
            .putString(KEY_ALARM_BACKUP_NUMBER, config.alarmBackupNumber.trim())
            .putBoolean(KEY_CLIPBOARD_WATCH, config.clipboardWatchEnabled)
            .putBoolean(KEY_CALL_ANNOUNCE, config.callAnnounceEnabled)
            .putBoolean(KEY_BREAK_GUARDIAN, config.breakGuardianEnabled)
            .putString(KEY_AZURE_SPEECH_REGION, config.azureSpeechRegion.trim().lowercase().ifEmpty { "southafricanorth" })
            .putString(KEY_AZURE_SPEECH_VOICE, config.azureSpeechVoice.trim().ifEmpty { "en-GB-RyanNeural" })
            .putString(KEY_AZURE_SPEECH_KEY, config.azureSpeechKey.trim())
            .putBoolean(KEY_WAKE_WORD_ENABLED, config.wakeWordEnabled)
            .putString(KEY_PICOVOICE_KEY, config.picovoiceAccessKey.trim())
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

    fun getTermuxWorkflows(): MutableMap<String, String> {
        val raw = prefs.getString(KEY_TERMUX_WORKFLOWS, "{}") ?: "{}"
        return try {
            val type = object : TypeToken<MutableMap<String, String>>() {}.type
            gson.fromJson(raw, type) ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    fun saveTermuxWorkflow(name: String, command: String): Boolean {
        val key = name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
        if (key.isEmpty() || command.isBlank()) return false
        val map = getTermuxWorkflows()
        map[key] = command.trim()
        prefs.edit().putString(KEY_TERMUX_WORKFLOWS, gson.toJson(map)).apply()
        return true
    }

    fun formatTermuxWorkflows(): String {
        val map = getTermuxWorkflows()
        if (map.isEmpty()) return "(No saved Termux workflows yet.)"
        return map.entries.joinToString("\n") { (k, v) -> "- $k: $v" }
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
        private const val KEY_PROACTIVE_ENABLED = "proactive_enabled"
        private const val KEY_OVERLAY_ENABLED = "overlay_enabled"
        private const val KEY_TTS_ENGINE = "tts_engine"
        private const val KEY_TTS_VOICE = "tts_voice"
        private const val KEY_TTS_MODEL = "tts_model"
        private const val KEY_ANDROID_VOICE = "android_voice"
        private const val KEY_SPEECH_RATE = "speech_rate"
        private const val KEY_SPEECH_PITCH = "speech_pitch"
        private const val KEY_PAUSE_TIMEOUT_MS = "pause_timeout_ms"
        private const val KEY_SHAKE_ENABLED = "shake_enabled"
        private const val KEY_IGNORED_NOTIF_PKGS = "ignored_notif_pkgs"
        private const val KEY_REALTIME_MODE = "realtime_mode"
        private const val KEY_READ_NOTIFS_ALOUD = "read_notifs_aloud"
        private const val KEY_THINKING_LEVEL = "thinking_level"
        private const val KEY_COPILOT_MODE = "copilot_mode"
        private const val KEY_PERSONALITY_TONE = "personality_tone"
        private const val KEY_ALARM_BACKUP_NUMBER = "alarm_backup_number"
        private const val KEY_CLIPBOARD_WATCH = "clipboard_watch"
        private const val KEY_CALL_ANNOUNCE = "call_announce"
        private const val KEY_BREAK_GUARDIAN = "break_guardian"
        private const val KEY_AZURE_SPEECH_REGION = "azure_speech_region"
        private const val KEY_AZURE_SPEECH_VOICE = "azure_speech_voice"
        private const val KEY_AZURE_SPEECH_KEY = "azure_speech_key"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_PICOVOICE_KEY = "picovoice_access_key"
        private const val KEY_TERMUX_WORKFLOWS = "termux_workflows"
        private const val KEY_MEMORY_NOTES = "memory_notes"
        private const val KEY_MIGRATED_ANDROID_TTS_V26 = "migrated_android_tts_v26"

        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        const val DEFAULT_AZURE_MODEL = "gpt-5.4-mini"
        const val DEFAULT_WORKER_MODEL = "@cf/meta/llama-3.3-70b-instruct-fp8-fast"
        const val DEFAULT_WORKER_VISION_MODEL = "@cf/meta/llama-3.2-11b-vision-instruct"
        const val DEFAULT_TTS_MODEL = "gemini-2.5-flash-preview-tts"
        const val DEFAULT_GEMINI_VOICE = "Charon"

        fun defaultModelFor(provider: AiProvider): String = when (provider) {
            AiProvider.GEMINI -> DEFAULT_GEMINI_MODEL
            AiProvider.AZURE -> DEFAULT_AZURE_MODEL
            AiProvider.WORKER -> DEFAULT_WORKER_MODEL
        }
    }
}
