package com.jonas.x24.agent

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Dual-engine voice synthesizer for Jarvis:
 *  - Gemini Neural TTS (uses the user's Google AI Studio API key, 24kHz PCM -> AudioTrack)
 *  - Android System TTS (instant, free, offline fallback with best-voice auto-selection)
 */
class VoiceEngine(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    private var androidTts: TextToSpeech? = null
    private var ttsReady = false

    @Volatile
    private var activeTrack: AudioTrack? = null
    private var speakJob: Job? = null

    var onStatusNote: ((String) -> Unit)? = null

    init {
        androidTts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                androidTts?.language = Locale.getDefault()
            }
        }
    }

    fun stop() {
        speakJob?.cancel()
        speakJob = null
        try {
            activeTrack?.pause()
            activeTrack?.flush()
            activeTrack?.release()
        } catch (_: Exception) {
        } finally {
            activeTrack = null
        }
        try {
            androidTts?.stop()
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        stop()
        scope.cancel()
        try {
            androidTts?.shutdown()
        } catch (_: Exception) {
        }
        androidTts = null
    }

    fun getAvailableAndroidVoices(): List<Voice> {
        if (!ttsReady) return emptyList()
        return try {
            androidTts?.voices
                ?.filter { !it.isNetworkConnectionRequired || it.quality >= Voice.QUALITY_HIGH }
                ?.sortedWith(compareByDescending<Voice> { it.quality }.thenBy { it.name })
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun speak(rawText: String, config: AgentConfig, forcePreview: Boolean = false) {
        if (!forcePreview && !config.voiceOut) return
        val clean = sanitizeForSpeech(rawText)
        if (clean.isEmpty()) return

        stop()

        val useGemini = config.ttsEngine == TtsEngine.GEMINI_TTS &&
            config.provider == AiProvider.GEMINI &&
            config.apiKey.isNotBlank()

        if (!useGemini) {
            speakAndroid(clean, config)
            return
        }

        speakJob = scope.launch {
            onStatusNote?.invoke("Speaking...")
            val result = synthesizeAndPlayGemini(clean, config)
            if (!result.first) {
                Log.w("VoiceEngine", "Gemini TTS fallback to system voice: ${result.second}")
                speakAndroid(clean, config)
            }
        }
    }

    private suspend fun synthesizeAndPlayGemini(text: String, config: AgentConfig): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val model = config.ttsModel.trim().ifEmpty { LocalMemoryStore.DEFAULT_TTS_MODEL }
                .removePrefix("models/")
            val voiceName = config.ttsVoice.trim().ifEmpty { LocalMemoryStore.DEFAULT_GEMINI_VOICE }
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

            val payload = JsonObject().apply {
                add("contents", JsonArray().apply {
                    add(JsonObject().apply {
                        add("parts", JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("text", text)
                            })
                        })
                    })
                })
                add("generationConfig", JsonObject().apply {
                    add("responseModalities", JsonArray().apply { add("AUDIO") })
                    add("speechConfig", JsonObject().apply {
                        add("voiceConfig", JsonObject().apply {
                            add("prebuiltVoiceConfig", JsonObject().apply {
                                addProperty("voiceName", voiceName)
                            })
                        })
                    })
                })
            }

            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", config.apiKey.trim())
                .post(gson.toJson(payload).toRequestBody(jsonMedia))
                .build()

            try {
                http.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext false to "HTTP ${resp.code}: ${body.take(160)}"
                    }
                    val root = JsonParser.parseString(body).asJsonObject
                    val part = root.getAsJsonArray("candidates")
                        ?.get(0)?.asJsonObject
                        ?.getAsJsonObject("content")
                        ?.getAsJsonArray("parts")
                        ?.firstOrNull { it.isJsonObject && it.asJsonObject.has("inlineData") }
                        ?.asJsonObject
                        ?: return@withContext false to "No inline audio returned"

                    val inlineData = part.getAsJsonObject("inlineData")
                    val mimeType = inlineData.get("mimeType")?.asString.orEmpty()
                    val b64 = inlineData.get("data")?.asString.orEmpty()
                    if (b64.isEmpty()) return@withContext false to "Empty audio payload"

                    val sampleRate = parseSampleRate(mimeType) ?: 24000
                    val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
                    playPcm16Mono(pcmBytes, sampleRate)
                    true to "OK"
                }
            } catch (e: Exception) {
                false to (e.message ?: "TTS error")
            }
        }

    private fun parseSampleRate(mimeType: String): Int? {
        val m = Regex("rate=(\\d+)").find(mimeType) ?: return null
        return m.groupValues[1].toIntOrNull()?.coerceIn(8000, 48000)
    }

    private fun playPcm16Mono(pcmBytes: ByteArray, sampleRate: Int) {
        if (pcmBytes.isEmpty()) return
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf, pcmBytes.size.coerceAtMost(24000 * 4)))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeTrack = track
        try {
            track.play()
            var offset = 0
            val chunkSize = 4096
            while (offset < pcmBytes.size && activeTrack === track) {
                val len = minOf(chunkSize, pcmBytes.size - offset)
                val written = track.write(pcmBytes, offset, len)
                if (written <= 0) break
                offset += written
            }
            // Wait briefly for tail drain
            val drainMs = ((pcmBytes.size / 2.0) / sampleRate * 1000.0).toLong().coerceAtMost(150)
            if (drainMs > 0) Thread.sleep(drainMs)
        } finally {
            try {
                if (activeTrack === track) activeTrack = null
                track.stop()
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun speakAndroid(text: String, config: AgentConfig) {
        val engine = androidTts ?: return
        if (!ttsReady) return
        try {
            // Select user-chosen voice or auto-pick highest quality English/local voice
            val voices = engine.voices.orEmpty()
            val desiredName = config.androidVoiceName.trim()
            val chosen = if (desiredName.isNotEmpty()) {
                voices.firstOrNull { it.name == desiredName }
            } else {
                val lang = Locale.getDefault().language
                voices
                    .filter { it.locale.language == lang }
                    .maxByOrNull { it.quality }
            }
            if (chosen != null) engine.voice = chosen

            engine.setSpeechRate(config.speechRate.coerceIn(0.6f, 1.6f))
            engine.setPitch(config.speechPitch.coerceIn(0.6f, 1.5f))
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_sys_tts")
        } catch (e: Exception) {
            Log.e("VoiceEngine", "Android TTS error", e)
        }
    }

    companion object {
        val GEMINI_VOICES = listOf(
            "Charon" to "Charon (Calm, deep — Jarvis vibe)",
            "Orus" to "Orus (Firm, crisp)",
            "Fenrir" to "Fenrir (Bold, energetic)",
            "Puck" to "Puck (Upbeat, quick)",
            "Aoede" to "Aoede (Warm, natural)",
            "Kore" to "Kore (Clear, steady)",
            "Zephyr" to "Zephyr (Bright, airy)"
        )

        fun sanitizeForSpeech(raw: String): String {
            return raw
                .replace(Regex("```[\\s\\S]*?```"), " code block omitted. ")
                .replace(Regex("https?://\\S+"), "link")
                .replace(Regex("[*_`#~>]+"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(480)
        }
    }
}
