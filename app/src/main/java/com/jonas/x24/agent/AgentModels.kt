package com.jonas.x24.agent

import com.google.gson.JsonObject

enum class AiProvider(val id: String, val label: String) {
    GEMINI("gemini", "Google AI Studio"),
    AZURE("azure", "Azure AI"),
    WORKER("worker", "Cloudflare Worker");

    companion object {
        fun fromId(id: String?): AiProvider =
            values().firstOrNull { it.id.equals(id, ignoreCase = true) } ?: GEMINI
    }
}

enum class TtsEngine(val id: String, val label: String) {
    HYBRID("hybrid", "Hybrid (Fast + Studio)"),
    AZURE_TTS("azure_tts", "Azure Neural (Jarvis)"),
    GEMINI_TTS("gemini_tts", "Gemini Neural Voice"),
    ANDROID_TTS("android_tts", "Phone System Voice");

    companion object {
        fun fromId(id: String?): TtsEngine =
            values().firstOrNull { it.id.equals(id, ignoreCase = true) } ?: ANDROID_TTS
    }
}

data class AgentConfig(
    val provider: AiProvider = AiProvider.GEMINI,
    val workerUrl: String = "",
    val apiKey: String = "",
    val model: String = "gemini-2.5-flash",
    val visionModel: String = "@cf/meta/llama-3.2-11b-vision-instruct",
    val maxSteps: Int = 8,
    val confirmSensitive: Boolean = true,
    val voiceOut: Boolean = true,
    val autoReadScreen: Boolean = true,
    val proactiveEnabled: Boolean = true,
    val overlayEnabled: Boolean = false,
    val ttsEngine: TtsEngine = TtsEngine.ANDROID_TTS,
    val ttsVoice: String = "Charon",
    val ttsModel: String = "gemini-2.5-flash-preview-tts",
    val androidVoiceName: String = "",
    val speechRate: Float = 1.0f,
    val speechPitch: Float = 0.94f,
    val pauseTimeoutMs: Long = 2600L,
    val shakeEnabled: Boolean = false,
    val ignoredNotifPackages: String = "",
    val realtimeMode: Boolean = false,
    val readNotifsAloud: Boolean = false,
    val thinkingLevel: String = "minimal",
    val copilotMode: String = "subtle",
    val personalityTone: String = "witty",
    val alarmBackupNumber: String = "",
    val clipboardWatchEnabled: Boolean = true,
    val callAnnounceEnabled: Boolean = true,
    val breakGuardianEnabled: Boolean = true,
    val azureSpeechRegion: String = "southafricanorth",
    val azureSpeechVoice: String = "en-GB-RyanNeural",
    val azureSpeechKey: String = "",
    val wakeWordEnabled: Boolean = false,
    val picovoiceAccessKey: String = ""
) {
    fun isConfigured(): Boolean = when (provider) {
        AiProvider.GEMINI -> apiKey.isNotBlank()
        AiProvider.AZURE -> workerUrl.isNotBlank() && apiKey.isNotBlank()
        AiProvider.WORKER -> workerUrl.isNotBlank()
    }
}

data class ToolCall(
    val id: String,
    val name: String,
    val args: JsonObject = JsonObject()
) {
    fun getString(key: String, default: String = ""): String =
        if (args.has(key) && !args.get(key).isJsonNull) args.get(key).asString else default

    fun getInt(key: String, default: Int = 0): Int =
        try {
            if (args.has(key) && !args.get(key).isJsonNull) args.get(key).asInt else default
        } catch (_: Exception) {
            default
        }

    fun getFloat(key: String, default: Float = 0f): Float =
        try {
            if (args.has(key) && !args.get(key).isJsonNull) args.get(key).asFloat else default
        } catch (_: Exception) {
            default
        }

    fun getBoolean(key: String, default: Boolean = false): Boolean =
        try {
            if (args.has(key) && !args.get(key).isJsonNull) args.get(key).asBoolean else default
        } catch (_: Exception) {
            default
        }
}

data class ToolResult(
    val toolCallId: String,
    val name: String,
    val ok: Boolean,
    val output: String,
    val screenshotBase64: String? = null
)

data class AgentApiResponse(
    val reply: String,
    val toolCalls: List<ToolCall>,
    val done: Boolean,
    val rawError: String? = null,
    val expectReply: Boolean = false
)

data class ScreenElement(
    val id: Int,
    val role: String,
    val label: String,
    val viewId: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?,
    val isPassword: Boolean
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun toCompactLine(): String {
        val flags = buildList {
            if (clickable) add("tap")
            if (editable) add("edit")
            if (scrollable) add("scroll")
            if (checked == true) add("checked")
            if (isPassword) add("PASSWORD")
        }.joinToString(",")
        val idPart = if (!viewId.isNullOrBlank()) " id=$viewId" else ""
        val flagPart = if (flags.isNotEmpty()) " [$flags]" else ""
        val isTerminal = viewId?.contains("terminal_view", ignoreCase = true) == true
        val safeLabel = when {
            isPassword -> "<masked password>"
            isTerminal -> label.trimEnd().takeLast(3500)
            else -> label.replace(Regex("\\s+"), " ").trim().take(90)
        }
        return "#$id $role \"$safeLabel\"$flagPart ($left,$top,$right,$bottom)$idPart"
    }
}

data class ScreenSnapshot(
    val packageName: String,
    val appLabel: String,
    val width: Int,
    val height: Int,
    val elements: List<ScreenElement>,
    val timestamp: Long = System.currentTimeMillis()
) {
    fun toPromptSummary(maxElements: Int = 100): String {
        if (elements.isEmpty()) {
            return "App: $appLabel ($packageName) ${width}x${height}\n(No readable UI nodes — screen may be transitioning, rendering a game/canvas, or Accessibility is off.)"
        }
        val sb = StringBuilder()
        sb.append("App: $appLabel ($packageName) | Screen: ${width}x${height} | Elements: ${elements.size}\n")
        val shown = elements.take(maxElements)
        for (el in shown) {
            sb.append(el.toCompactLine()).append('\n')
        }
        if (elements.size > maxElements) {
            sb.append("... (${elements.size - maxElements} more elements truncated; scroll or take a screenshot if needed)\n")
        }
        return sb.toString().trim()
    }
}

data class ConfirmationRequest(
    val title: String,
    val summary: String,
    val detail: String,
    val toolName: String
)

sealed class TimelineItem {
    abstract val id: String

    data class UserMessage(
        override val id: String,
        val text: String,
        val hasScreenshot: Boolean = false
    ) : TimelineItem()

    data class AssistantMessage(
        override val id: String,
        val text: String
    ) : TimelineItem()

    data class ToolCard(
        override val id: String,
        val toolName: String,
        val argsSummary: String,
        val status: String, // "RUNNING", "OK", "ERROR", "DENIED"
        val output: String
    ) : TimelineItem()

    data class ConfirmCard(
        override val id: String,
        val request: ConfirmationRequest,
        val resolved: Boolean = false,
        val approved: Boolean? = null
    ) : TimelineItem()
}
