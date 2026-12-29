package com.jonas.x24.agent

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Base64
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Dual-engine voice synthesizer for Jarvis:
 *  - Gemini Neural TTS (sentence-pipelined, proper playbackHeadPosition drain so endings NEVER cut off!)
 *  - Android System TTS (instant, free, offline fallback with best-voice auto-selection)
 */
class VoiceEngine(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private var androidTts: TextToSpeech? = null
    private var ttsReady = false
    @Volatile private var pendingColdStart: Pair<String, AgentConfig>? = null
    @Volatile private var cachedVoiceKey: String = ""
    @Volatile private var appliedRate: Float = -1f
    @Volatile private var appliedPitch: Float = -1f
    @Volatile private var lastSpeakStartMs: Long = 0L
    @Volatile private var hasAudioFocus: Boolean = false

    @Volatile
    private var activeTrack: AudioTrack? = null
    private var speakJob: Job? = null
    private var streamChannel: Channel<String>? = null
    @Volatile private var streamVoiceKey: String = ""
    @Volatile private var expressUnsupportedVoices = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val pcmCacheDir: File by lazy {
        File(context.applicationContext.filesDir, "tts_cache").apply { mkdirs() }
    }

    var onStatusNote: ((String) -> Unit)? = null

    @Volatile
    private var pendingOnDone: (() -> Unit)? = null
    private var audioFocusRequest: android.media.AudioFocusRequest? = null
    private val audioManager: android.media.AudioManager? =
        context.applicationContext.getSystemService(android.media.AudioManager::class.java)

    private fun requestDuckFocus() {
        if (hasAudioFocus) return
        try {
            val am = audioManager ?: return
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val req = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
            hasAudioFocus = true
        } catch (_: Exception) {
        }
    }

    private fun abandonDuckFocus() {
        if (!hasAudioFocus) return
        hasAudioFocus = false
        try {
            val am = audioManager ?: return
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {
        }
    }

    init {
        androidTts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                androidTts?.language = Locale.getDefault()
                androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        val ms = System.currentTimeMillis() - lastSpeakStartMs
                        if (lastSpeakStartMs > 0L && ms in 0..30_000L) {
                            DiagnosticLog.log("TTS", "Android TTS first audio in ${ms}ms")
                        }
                    }
                    override fun onDone(utteranceId: String?) {
                        abandonDuckFocus()
                        val cb = pendingOnDone
                        pendingOnDone = null
                        if (cb != null) scope.launch { cb() }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        abandonDuckFocus()
                        val cb = pendingOnDone
                        pendingOnDone = null
                        if (cb != null) scope.launch { cb() }
                    }
                })
                // Flush cold-start speech queued before TTS finished binding
                val queued = pendingColdStart
                pendingColdStart = null
                if (queued != null) {
                    scope.launch { speakAndroid(queued.first, queued.second) }
                }
            }
            DiagnosticLog.log("TTS", "Android TextToSpeech init ready=$ttsReady")
        }
    }

    fun isSpeaking(): Boolean =
        speakJob?.isActive == true || activeTrack != null || (try { androidTts?.isSpeaking == true } catch (_: Exception) { false })

    fun stop(releaseFocus: Boolean = true) {
        if (releaseFocus) abandonDuckFocus()
        pendingOnDone = null
        pendingColdStart = null
        streamChannel?.close()
        streamChannel = null
        speakJob?.cancel()
        speakJob = null
        val t = activeTrack
        activeTrack = null
        if (t != null) {
            try {
                t.pause()
                t.flush()
                t.release()
            } catch (_: Exception) {
            }
        }
        try {
            androidTts?.stop()
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        stop(releaseFocus = false)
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

    /**
     * #7 Streaming LLM -> Azure Neural TTS entrypoints.
     * Starts playing sentence 1 on Azure Neural TTS while sentence 2 is still generating!
     */
    @Volatile private var pendingStreamOnDone: (() -> Unit)? = null

    fun beginStream(config: AgentConfig, activePkg: String = "") {
        if (!config.voiceOut) return
        val effectiveAzureKey = config.azureSpeechKey.trim().ifBlank {
            if (config.provider == AiProvider.AZURE) config.apiKey.trim() else ""
        }
        val canAzure = effectiveAzureKey.isNotBlank() && config.ttsEngine == TtsEngine.AZURE_TTS
        if (!canAzure) return

        stop(releaseFocus = false)
        pendingStreamOnDone = null
        val ch = Channel<String>(Channel.UNLIMITED)
        streamChannel = ch
        val tone = AppToneOverrides.resolveTone(context, activePkg, config.personalityTone)
        streamVoiceKey = tone
        speakJob = scope.launch {
            try {
                for (rawSentence in ch) {
                    if (!isActive) break
                    val clean = sanitizeForSpeech(rawSentence)
                    if (clean.isBlank()) continue
                    val (pcmData, err) = withContext(Dispatchers.IO) {
                        fetchAzurePcm(clean, config, effectiveAzureKey, tone)
                    }
                    if (!isActive) break
                    if (pcmData != null) {
                        withContext(Dispatchers.IO) { playPcm16MonoFull(pcmData.first, pcmData.second) }
                    } else {
                        DiagnosticLog.log("TTS", "Stream Azure chunk failed ($err) -> Android fallback")
                        speakAndroid(clean, config)
                    }
                }
                val cb = pendingStreamOnDone
                pendingStreamOnDone = null
                if (isActive && cb != null) cb()
            } catch (_: kotlinx.coroutines.CancellationException) {
                pendingStreamOnDone = null
            } finally {
                if (streamChannel === ch) streamChannel = null
            }
        }
    }

    fun pushStreamSentence(sentence: String) {
        val ch = streamChannel ?: return
        if (sentence.isNotBlank()) ch.trySend(sentence)
    }

    fun endStream(onFinished: (() -> Unit)? = null) {
        pendingStreamOnDone = onFinished
        streamChannel?.close()
    }

    fun isStreamActive(): Boolean = streamChannel != null || (speakJob?.isActive == true)

    fun speak(
        rawText: String,
        config: AgentConfig,
        forcePreview: Boolean = false,
        onFinished: (() -> Unit)? = null
    ) {
        if (!forcePreview && !config.voiceOut) {
            onFinished?.invoke()
            return
        }
        val clean = sanitizeForSpeech(rawText)
        if (clean.isEmpty()) {
            onFinished?.invoke()
            return
        }

        stop(releaseFocus = false)

        val hasGemini = config.provider == AiProvider.GEMINI && config.apiKey.isNotBlank()
        val effectiveAzureKey = config.azureSpeechKey.trim().ifBlank {
            if (config.provider == AiProvider.AZURE) config.apiKey.trim() else ""
        }
        val hasAzureSpeech = effectiveAzureKey.isNotBlank()
        val isStatusOrError = clean.startsWith("Gemini API ", true) ||
            clean.startsWith("Gemini returned ", true) ||
            clean.startsWith("Azure AI HTTP ", true) ||
            clean.startsWith("Could not reach ", true) ||
            clean.startsWith("Stopped", true) ||
            clean.startsWith("Failed to parse ", true)

        val useAzure = hasAzureSpeech && !isStatusOrError && when (config.ttsEngine) {
            TtsEngine.AZURE_TTS -> true
            TtsEngine.HYBRID -> config.provider == AiProvider.AZURE && clean.length > 55
            else -> false
        }
        val useGemini = !useAzure && hasGemini && !isStatusOrError && when (config.ttsEngine) {
            TtsEngine.GEMINI_TTS -> true
            TtsEngine.ANDROID_TTS -> false
            TtsEngine.HYBRID -> clean.length > 85 // instant Phone Voice for short replies, Studio voice for longer answers!
            TtsEngine.AZURE_TTS -> false
        }

        if (!useAzure && !useGemini) {
            DiagnosticLog.log("TTS", "Speaking via Android TTS (${clean.length} chars)")
            pendingOnDone = onFinished
            speakAndroid(clean, config)
            return
        }

        val sentences = splitIntoSpeechChunks(clean)
        val engineLabel = if (useAzure) "Azure Neural TTS" else "Gemini TTS"
        val voiceLabel = if (useAzure) config.azureSpeechVoice else config.ttsVoice
        val activePkg = com.jonas.x24.services.x24AccessibilityService.lastPackageName
        val effectiveTone = AppToneOverrides.resolveTone(context, activePkg, config.personalityTone)
        DiagnosticLog.log(
            "TTS",
            "$engineLabel start | voice=$voiceLabel tone=$effectiveTone region=${config.azureSpeechRegion} chunks=${sentences.size} chars=${clean.length}"
        )

        speakJob = scope.launch {
            onStatusNote?.invoke("Synthesizing voice...")
            try {
                // Pipeline: start fetching chunk i+1 while chunk i plays!
                var currentFetch = async(Dispatchers.IO) {
                    if (useAzure) fetchAzurePcm(sentences[0], config, effectiveAzureKey, effectiveTone)
                    else fetchGeminiPcm(sentences[0], config)
                }
                for (i in sentences.indices) {
                    if (!isActive) break
                    val (pcmData, err) = currentFetch.await()
                    if (!isActive) break
                    val nextFetch = if (i + 1 < sentences.size && isActive) {
                        async(Dispatchers.IO) {
                            if (useAzure) fetchAzurePcm(sentences[i + 1], config, effectiveAzureKey, effectiveTone)
                            else fetchGeminiPcm(sentences[i + 1], config)
                        }
                    } else null

                    if (pcmData == null) {
                        nextFetch?.cancel()
                        DiagnosticLog.log("TTS", "$engineLabel chunk ${i + 1} failed ($err) -> Android fallback")
                        val remaining = sentences.drop(i).joinToString(" ")
                        pendingOnDone = onFinished
                        speakAndroid(remaining, config)
                        return@launch
                    }

                    val (bytes, sampleRate) = pcmData
                    val durationMs = ((bytes.size / 2.0) / sampleRate * 1000.0).toLong()
                    DiagnosticLog.log(
                        "TTS",
                        "Playing $engineLabel chunk ${i + 1}/${sentences.size}: ${bytes.size}B @ ${sampleRate}Hz (~${durationMs}ms)"
                    )
                    withContext(Dispatchers.IO) {
                        playPcm16MonoFull(bytes, sampleRate)
                    }
                    if (nextFetch != null) currentFetch = nextFetch
                }
                DiagnosticLog.log("TTS", "$engineLabel finished all ${sentences.size} chunks cleanly")
                if (isActive) onFinished?.invoke()
            } catch (e: kotlinx.coroutines.CancellationException) {
                DiagnosticLog.log("TTS", "$engineLabel cancelled")
            } catch (e: Exception) {
                DiagnosticLog.err("TTS", "$engineLabel unexpected error", e)
                pendingOnDone = onFinished
                speakAndroid(clean, config)
            }
        }
    }

    private fun cacheKey(voiceName: String, ratePct: Int, pitchPct: Int, style: String, text: String): String {
        val raw = "$voiceName|$ratePct|$pitchPct|$style|${text.trim().lowercase()}"
        val md = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return md.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun fetchAzurePcm(
        text: String,
        config: AgentConfig,
        speechKey: String,
        tone: String = config.personalityTone,
        allowStyle: Boolean = true
    ): Pair<Pair<ByteArray, Int>?, String?> {
        val started = System.currentTimeMillis()
        val region = config.azureSpeechRegion.trim().lowercase().ifEmpty { "southafricanorth" }
        val voiceName = config.azureSpeechVoice.trim().ifEmpty { "en-GB-RyanNeural" }
        val locale = voiceName.split("-").take(2).joinToString("-").ifBlank { "en-GB" }
        val ratePct = (((config.speechRate.coerceIn(0.6f, 2.0f) - 1.0f) * 100f).toInt())
        val rateAttr = if (ratePct >= 0) "+${ratePct}%" else "${ratePct}%"
        val pitchPct = (((config.speechPitch.coerceIn(0.6f, 1.5f) - 1.0f) * 50f).toInt())
        val pitchAttr = if (pitchPct >= 0) "+${pitchPct}%" else "${pitchPct}%"

        // #8 Expressive Azure SSML styles (auto-disabled per voice if rejected)
        val style = if (allowStyle && voiceName !in expressUnsupportedVoices) AppToneOverrides.toAzureStyle(tone) else ""

        // #9 Local PCM Audio Cache for short common replies (0ms, $0, offline!)
        val isCacheable = text.length <= 55
        val cacheFile = if (isCacheable) File(pcmCacheDir, "${cacheKey(voiceName, ratePct, pitchPct, style, text)}.pcm") else null
        if (cacheFile != null && cacheFile.exists() && cacheFile.length() > 100L) {
            return try {
                val cached = cacheFile.readBytes()
                DiagnosticLog.log("TTS", "CACHE HIT ${cached.size}B in 0ms ($voiceName: \"$text\")")
                (cached to 24000) to null
            } catch (_: Exception) {
                null to "cache read error"
            }
        }

        val escaped = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
        val prosody = "<prosody rate='$rateAttr' pitch='$pitchAttr'>$escaped</prosody>"
        val ssml = if (style.isNotEmpty()) {
            val deg = when (tone.lowercase()) {
                "friend" -> "1.3"
                "witty" -> "1.2"
                else -> "1.0"
            }
            "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xmlns:mstts='https://www.w3.org/2001/mstts' xml:lang='$locale'><voice name='$voiceName'><mstts:express-as style='$style' styledegree='$deg'>$prosody</mstts:express-as></voice></speak>"
        } else {
            "<speak version='1.0' xml:lang='$locale'><voice name='$voiceName'>$prosody</voice></speak>"
        }
        val url = "https://$region.tts.speech.microsoft.com/cognitiveservices/v1"
        val req = Request.Builder()
            .url(url)
            .addHeader("Ocp-Apim-Subscription-Key", speechKey)
            .addHeader("Content-Type", "application/ssml+xml")
            .addHeader("X-Microsoft-OutputFormat", "raw-24khz-16bit-mono-pcm")
            .addHeader("User-Agent", "Jarvis-x24")
            .post(ssml.toRequestBody("application/ssml+xml; charset=utf-8".toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                val ms = System.currentTimeMillis() - started
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string()?.take(200).orEmpty()
                    if (style.isNotEmpty() && resp.code == 400) {
                        expressUnsupportedVoices.add(voiceName)
                        DiagnosticLog.log("TTS", "Azure voice $voiceName rejected express-as '$style' -> retrying plain SSML")
                        return fetchAzurePcm(text, config, speechKey, tone, allowStyle = false)
                    }
                    DiagnosticLog.log("TTS", "Azure Speech HTTP ${resp.code} (${ms}ms): $errBody")
                    return null to "HTTP ${resp.code}"
                }
                val bytes = resp.body?.bytes()
                if (bytes == null || bytes.size < 100) {
                    return null to "Empty audio"
                }
                if (cacheFile != null && bytes.size <= 350_000) {
                    try {
                        cacheFile.writeBytes(bytes)
                        // Keep cache bounded (~6 MB max)
                        val files = pcmCacheDir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
                        if (files.size > 40) files.drop(40).forEach { it.delete() }
                    } catch (_: Exception) {
                    }
                }
                DiagnosticLog.log("TTS", "Azure Speech fetched ${bytes.size}B in ${ms}ms ($voiceName${if (style.isNotEmpty()) "/$style" else ""})")
                (bytes to 24000) to null
            }
        } catch (e: Exception) {
            null to (e.message ?: "network error")
        }
    }

    private fun fetchGeminiPcm(
        text: String,
        config: AgentConfig
    ): Pair<Pair<ByteArray, Int>?, String?> {
        val started = System.currentTimeMillis()
        val model = config.ttsModel.trim().ifEmpty { LocalMemoryStore.DEFAULT_TTS_MODEL }
            .removePrefix("models/")
        val voiceName = config.ttsVoice.trim().ifEmpty { LocalMemoryStore.DEFAULT_GEMINI_VOICE }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        val payload = JsonObject().apply {
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply { addProperty("text", "Read the following transcript aloud verbatim with no extra words:\n$text") })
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

        return try {
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val elapsed = System.currentTimeMillis() - started
                if (!resp.isSuccessful) {
                    DiagnosticLog.log("TTS", "Gemini TTS HTTP ${resp.code} in ${elapsed}ms: ${body.take(200)}")
                    return null to "HTTP ${resp.code}"
                }
                val root = JsonParser.parseString(body).asJsonObject
                val part = root.getAsJsonArray("candidates")
                    ?.get(0)?.asJsonObject
                    ?.getAsJsonObject("content")
                    ?.getAsJsonArray("parts")
                    ?.firstOrNull { it.isJsonObject && it.asJsonObject.has("inlineData") }
                    ?.asJsonObject
                    ?: return null to "No inline audio returned"

                val inlineData = part.getAsJsonObject("inlineData")
                val mimeType = inlineData.get("mimeType")?.asString.orEmpty()
                val b64 = inlineData.get("data")?.asString.orEmpty()
                if (b64.isEmpty()) return null to "Empty audio data"

                val sampleRate = parseSampleRate(mimeType) ?: 24000
                val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
                DiagnosticLog.log("TTS", "Gemini TTS fetched ${pcmBytes.size}B ($mimeType) in ${elapsed}ms")
                (pcmBytes to sampleRate) to null
            }
        } catch (e: Exception) {
            null to (e.message ?: "network error")
        }
    }

    private fun parseSampleRate(mimeType: String): Int? {
        val m = Regex("rate=(\\d+)").find(mimeType) ?: return null
        return m.groupValues[1].toIntOrNull()?.coerceIn(8000, 48000)
    }

    /**
     * Streams the entire 16-bit mono PCM buffer and waits until playbackHeadPosition
     * reaches totalFrames (plus a small 220ms tail cushion) so the final word is never cut off.
     */
    private fun playPcm16MonoFull(pcmBytes: ByteArray, sampleRate: Int) {
        if (pcmBytes.isEmpty()) return
        val totalFrames = pcmBytes.size / 2
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)
        val bufferSize = maxOf(minBuf * 2, sampleRate) // smooth streaming without huge end lag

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
            .setBufferSizeInBytes(bufferSize)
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

            // Wait properly until hardware finishes playing every frame!
            val totalDurationMs = (totalFrames.toDouble() / sampleRate * 1000.0).toLong()
            val deadline = System.currentTimeMillis() + totalDurationMs + 1500L
            while (activeTrack === track && System.currentTimeMillis() < deadline) {
                val head = try { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL } catch (_: Exception) { break }
                if (head >= totalFrames) break
                Thread.sleep(25)
            }
            // Small acoustic cushion so the last consonant decays cleanly
            if (activeTrack === track) {
                Thread.sleep(220)
            }
        } finally {
            try {
                if (activeTrack === track) {
                    activeTrack = null
                    track.stop()
                    track.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun speakAndroid(text: String, config: AgentConfig) {
        val engine = androidTts ?: return
        if (!ttsReady) {
            DiagnosticLog.log("TTS", "Android TTS initializing -> queued utterance (${text.length} chars)")
            pendingColdStart = text to config
            return
        }
        try {
            // Cache voice lookup (offline-first!) so we NEVER pay IPC voice-list overhead per turn!
            val desiredName = config.androidVoiceName.trim()
            val lang = Locale.getDefault().language
            val voiceKey = "$desiredName|$lang"
            if (cachedVoiceKey != voiceKey) {
                val voices = engine.voices.orEmpty()
                val chosen = if (desiredName.isNotEmpty()) {
                    voices.firstOrNull { it.name == desiredName }
                } else {
                    val langVoices = voices.filter { it.locale.language == lang }
                    // Prefer instant ON-DEVICE offline voices over slow cloud-streamed Google voices!
                    langVoices.filter { !it.isNetworkConnectionRequired }.maxByOrNull { it.quality }
                        ?: langVoices.maxByOrNull { it.quality }
                }
                if (chosen != null) {
                    engine.voice = chosen
                    DiagnosticLog.log("TTS", "Selected voice '${chosen.name}' (offline=${!chosen.isNetworkConnectionRequired}, q=${chosen.quality})")
                }
                cachedVoiceKey = voiceKey
            }
            val rate = config.speechRate.coerceIn(0.6f, 2.0f)
            val pitch = config.speechPitch.coerceIn(0.6f, 1.5f)
            if (appliedRate != rate) {
                engine.setSpeechRate(rate)
                appliedRate = rate
            }
            if (appliedPitch != pitch) {
                engine.setPitch(pitch)
                appliedPitch = pitch
            }
            requestDuckFocus()
            lastSpeakStartMs = System.currentTimeMillis()
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_sys_tts")
        } catch (e: Exception) {
            DiagnosticLog.err("TTS", "Android TTS speak error", e)
        }
    }

    companion object {
        val AZURE_VOICES = listOf(
            "en-GB-RyanNeural" to "Ryan (UK — Classic Jarvis!)",
            "en-GB-OliverNeural" to "Oliver (UK — Warm, polished)",
            "en-US-AndrewMultilingualNeural" to "Andrew (US — Ultra-natural)",
            "en-US-BrianMultilingualNeural" to "Brian (US — Smooth, confident)",
            "en-US-DavisNeural" to "Davis (US — Expressive)",
            "en-US-GuyNeural" to "Guy (US — Clear, upbeat)",
            "en-US-AvaMultilingualNeural" to "Ava (US — Warm female)",
            "en-ZA-LukeNeural" to "Luke (South Africa — Male)",
            "en-ZA-LeahNeural" to "Leah (South Africa — Female)"
        )

        val GEMINI_VOICES = listOf(
            "Charon" to "Charon (Calm, deep — Jarvis vibe)",
            "Orus" to "Orus (Firm, crisp)",
            "Fenrir" to "Fenrir (Bold, energetic)",
            "Puck" to "Puck (Upbeat, quick)",
            "Aoede" to "Aoede (Warm, natural)",
            "Kore" to "Kore (Clear, steady)",
            "Zephyr" to "Zephyr (Bright, airy)"
        )

        /**
         * Splits longer replies on sentence boundaries so chunk 1 starts playing
         * while chunk 2 is already synthesizing in parallel.
         */
        fun splitIntoSpeechChunks(text: String): List<String> {
            val trimmed = text.trim()
            if (trimmed.length <= 120) return listOf(trimmed)
            val rawParts = trimmed.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
            if (rawParts.size <= 1) return listOf(trimmed)

            val chunks = mutableListOf<String>()
            val buf = StringBuilder()
            for (part in rawParts) {
                if (chunks.isEmpty() && buf.isEmpty()) {
                    // Keep first chunk short for fast time-to-first-audio!
                    chunks.add(part)
                } else if (buf.length + part.length <= 220) {
                    if (buf.isNotEmpty()) buf.append(' ')
                    buf.append(part)
                } else {
                    if (buf.isNotEmpty()) chunks.add(buf.toString())
                    buf.clear()
                    buf.append(part)
                }
            }
            if (buf.isNotEmpty()) chunks.add(buf.toString())
            return chunks.ifEmpty { listOf(trimmed) }
        }

        fun sanitizeForSpeech(raw: String): String {
            return raw
                .replace(Regex("```[\\s\\S]*?```"), " code block omitted. ")
                .replace(Regex("https?://\\S+"), "link")
                .replace(Regex("[*_`#~>]+"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(700)
        }
    }
}
