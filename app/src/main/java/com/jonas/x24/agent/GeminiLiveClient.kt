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
    private var ws: WebSocket? = null
    private var micJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    fun isActive(): Boolean = active

    @SuppressLint("MissingPermission")
    fun start(config: AgentConfig) {
        stop()
        val key = config.apiKey.trim()
        if (key.isEmpty()) {
            onStatus("Add Google AI Studio API key in Config first.", false)
            return
        }

        val liveModel = "models/gemini-2.0-flash-live-001"
        val voiceName = config.ttsVoice.ifBlank { LocalMemoryStore.DEFAULT_GEMINI_VOICE }
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent?key=$key"

        active = true
        onStatus("Connecting Live Voice...", true)
        DiagnosticLog.log("LIVE", "Opening Gemini Live WebSocket ($voiceName)")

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
                if (active) {
                    onStatus("Live Voice ended", false)
                    stop()
                }
            }
        })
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
}
