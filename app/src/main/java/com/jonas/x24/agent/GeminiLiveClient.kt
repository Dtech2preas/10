package com.jonas.x24.agent

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Bidirectional real-time voice session using the Gemini Multimodal Live WebSocket API.
 * Streams 16kHz mono PCM16 mic input up and plays 24kHz mono PCM16 audio responses back
 * with instant barge-in interruption.
 */
class GeminiLiveClient(
    private val onStatus: (String, Boolean) -> Unit,
    private val onTranscript: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var active = false
    @Volatile private var cachedLiveModel: String? = null
    private var ws: WebSocket? = null
    private var micJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    fun isActive(): Boolean = active

    /**
     * Auto-discovers a Live Audio (bidiGenerateContent) model available on the user's API key
     * so deprecated hardcoded model IDs never break Live Voice again.
     */
    private fun discoverLiveModel(apiKey: String): String {
        cachedLiveModel?.let { return it }
        val req = okhttp3.Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200")
            .header("x-goog-api-key", apiKey)
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return FALLBACK_LIVE_MODEL
                val body = resp.body?.string().orEmpty()
                val arr = JsonParser.parseString(body).asJsonObject.getAsJsonArray("models")
                    ?: return FALLBACK_LIVE_MODEL
                val candidates = mutableListOf<String>()
                for (el in arr) {
                    val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val methods = obj.getAsJsonArray("supportedGenerationMethods")
                    val supportsLive = methods?.any { it.asString.equals("bidiGenerateContent", true) } == true
                    if (!supportsLive) continue
                    val name = obj.get("name")?.asString?.trim().orEmpty()
                    if (name.isNotEmpty()) candidates.add(name)
                }
                val best = candidates.firstOrNull { it.contains("native-audio", true) }
                    ?: candidates.firstOrNull { it.contains("live", true) && it.contains("flash", true) }
                    ?: candidates.firstOrNull()
                    ?: FALLBACK_LIVE_MODEL
                DiagnosticLog.log("LIVE", "Auto-discovered Live model: $best (from ${candidates.size} candidates)")
                cachedLiveModel = best
                best
            }
        } catch (e: Exception) {
            DiagnosticLog.log("LIVE", "Model discovery failed (${e.message}), using fallback $FALLBACK_LIVE_MODEL")
            FALLBACK_LIVE_MODEL
        }
    }

    @SuppressLint("MissingPermission")
    fun start(config: AgentConfig) {
        stop()
        val key = config.apiKey.trim()
        if (key.isEmpty()) {
            onStatus("Add Google AI Studio API key in Config first.", false)
            return
        }

        val voiceName = config.ttsVoice.ifBlank { LocalMemoryStore.DEFAULT_GEMINI_VOICE }
        active = true
        onStatus("Connecting Live Voice...", true)

        scope.launch {
            val liveModel = discoverLiveModel(key)
            if (!active) return@launch
            val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent?key=$key"
            DiagnosticLog.log("LIVE", "Opening Gemini Live WebSocket ($liveModel / $voiceName)")

            val req = Request.Builder().url(url).build()
            ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setup = JsonObject().apply {
                    add("setup", JsonObject().apply {
                        addProperty("model", liveModel)
                        add("generation_config", JsonObject().apply {
                            add("response_modalities", JsonArray().apply { add("AUDIO") })
                            add("speech_config", JsonObject().apply {
                                add("voice_config", JsonObject().apply {
                                    add("prebuilt_voice_config", JsonObject().apply {
                                        addProperty("voice_name", voiceName)
                                    })
                                })
                            })
                        })
                        add("system_instruction", JsonObject().apply {
                            add("parts", JsonArray().apply {
                                add(JsonObject().apply {
                                    addProperty(
                                        "text",
                                        "You are Jarvis, a sharp, warm, witty personal voice companion on the user's phone. Keep replies concise and natural for spoken conversation."
                                    )
                                })
                            })
                        })
                    })
                }
                webSocket.send(gson.toJson(setup))
                initAudioTrack()
                startMicStream(webSocket)
                onStatus("Live Voice ON — talk naturally", true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val root = JsonParser.parseString(text).asJsonObject
                    val content = root.getAsJsonObject("serverContent") ?: return
                    if (content.get("interrupted")?.asBoolean == true) {
                        flushSpeaker()
                        return
                    }
                    val parts = content.getAsJsonObject("modelTurn")?.getAsJsonArray("parts") ?: return
                    for (p in parts) {
                        val obj = p.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val t = obj.get("text")?.takeIf { !it.isJsonNull }?.asString
                        if (!t.isNullOrBlank()) onTranscript(t)
                        val inline = obj.getAsJsonObject("inlineData") ?: continue
                        val b64 = inline.get("data")?.asString.orEmpty()
                        if (b64.isNotEmpty()) {
                            val pcm = Base64.decode(b64, Base64.DEFAULT)
                            audioTrack?.write(pcm, 0, pcm.size)
                        }
                    }
                } catch (e: Exception) {
                    DiagnosticLog.err("LIVE", "Frame parse error", e)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                DiagnosticLog.err("LIVE", "WebSocket failed", t)
                onStatus("Live Voice disconnected: ${t.message?.take(60)}", false)
                stop()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                DiagnosticLog.log("LIVE", "Closed ($code): $reason")
                if (code == 1008) cachedLiveModel = null
                if (active) {
                    onStatus("Live Voice ended", false)
                    stop()
                }
            }
        })
        }
    }

    private fun initAudioTrack() {
        val sr = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply { play() }
    }

    private fun flushSpeaker() {
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicStream(webSocket: WebSocket) {
        val sr = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sr,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (e: Exception) {
            DiagnosticLog.err("LIVE", "AudioRecord init failed", e)
            onStatus("Mic unavailable for Live Voice", false)
            return
        }
        audioRecord = rec
        rec.startRecording()

        micJob = scope.launch {
            val buf = ByteArray(3200) // ~100ms chunks
            while (isActive && active) {
                val read = try { rec.read(buf, 0, buf.size) } catch (_: Exception) { -1 }
                if (read > 0) {
                    val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                    val msg = JsonObject().apply {
                        add("realtime_input", JsonObject().apply {
                            add("media_chunks", JsonArray().apply {
                                add(JsonObject().apply {
                                    addProperty("mime_type", "audio/pcm;rate=16000")
                                    addProperty("data", b64)
                                })
                            })
                        })
                    }
                    try {
                        webSocket.send(gson.toJson(msg))
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        }
    }

    fun stop() {
        active = false
        micJob?.cancel()
        micJob = null
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { ws?.close(1000, "User stopped") } catch (_: Exception) {}
        ws = null
        try { audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
    }

    fun shutdown() {
        stop()
        scope.cancel()
    }

    companion object {
        private const val FALLBACK_LIVE_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
    }
}
