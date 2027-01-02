package com.jonas.x24.agent

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class SrtCue(val index: Int, val startMs: Long, val endMs: Long, val text: String)

data class Mp3GenResult(
    val ok: Boolean,
    val message: String,
    val path: String = "",
    val durationMs: Long = 0L,
    val cueCount: Int = 0
)

/**
 * TTS -> MP3 Studio:
 *  - Parses plain text OR SRT subtitles (even when pasted "flattened" without line breaks)
 *  - Speaks every cue with the chosen Azure Neural voice (3 parallel requests)
 *  - Keeps the subtitle timeline: inserts exact silent MP3 frames so each cue starts at its timestamp
 *    and gently speeds up a cue (max 1.5x) when the speech would overrun its slot
 *  - Saves a single .mp3 straight into the phone's Downloads folder
 */
object TtsMp3Studio {

    private const val OUTPUT_FORMAT = "audio-24khz-96kbitrate-mono-mp3"
    private const val BYTES_PER_MS = 12.0          // 96 kbps CBR = 12,000 bytes/sec
    private const val FRAME_MS = 24.0              // MPEG-2 Layer III @ 24 kHz = 576 samples/frame
    private val SILENT_FRAME: ByteArray = ByteArray(288).also {
        // MPEG-2 Layer III, no CRC, 96 kbps, 24 kHz, mono, zeroed side-info/main-data = pure silence
        it[0] = 0xFF.toByte()
        it[1] = 0xF3.toByte()
        it[2] = 0xA4.toByte()
        it[3] = 0xC0.toByte()
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private val TS_REGEX = Regex(
        "(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{3})"
    )

    private fun toMs(h: String, m: String, s: String, ms: String): Long =
        h.toLong() * 3_600_000L + m.toLong() * 60_000L + s.toLong() * 1_000L + ms.toLong()

    private fun cleanCueText(raw: String): String =
        raw.replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\{[^}]*\\}"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** Parses SRT (normal OR flattened) into timed cues. Returns empty list if no timestamps exist. */
    fun parseSrt(rawInput: String): List<SrtCue> {
        val src = rawInput.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n')
        val matches = TS_REGEX.findAll(src).toList()
        if (matches.isEmpty()) return emptyList()
        val out = mutableListOf<SrtCue>()
        for ((i, m) in matches.withIndex()) {
            val g = m.groupValues
            val start = toMs(g[1], g[2], g[3], g[4])
            val end = toMs(g[5], g[6], g[7], g[8])
            val textStart = m.range.last + 1
            val hasNext = i + 1 < matches.size
            val textEnd = if (hasNext) matches[i + 1].range.first else src.length
            var seg = src.substring(textStart, textEnd)
            if (hasNext) {
                if (seg.contains('\n')) {
                    val lines = seg.split('\n').toMutableList()
                    while (lines.isNotEmpty() && lines.last().isBlank()) lines.removeAt(lines.lastIndex)
                    if (lines.size > 1 && lines.last().trim().matches(Regex("\\d{1,5}"))) {
                        lines.removeAt(lines.lastIndex)
                    }
                    seg = lines.joinToString(" ")
                } else {
                    // Flattened paste: the NEXT cue's index number is glued to the end of this text
                    val expected = (i + 2).toString()
                    val t = seg.trimEnd()
                    if (t.endsWith(expected) && t.length > expected.length) {
                        seg = t.dropLast(expected.length)
                    }
                }
            }
            val text = cleanCueText(seg)
            if (text.isNotBlank()) out.add(SrtCue(out.size + 1, start, maxOf(end, start), text))
        }
        return out
    }

    /** Splits plain text into sentence-sized chunks (no timing). */
    fun planPlainText(raw: String): List<SrtCue> {
        val flat = raw.replace(Regex("\\s+"), " ").trim()
        if (flat.isBlank()) return emptyList()
        val sentences = flat.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
        val chunks = mutableListOf<String>()
        val buf = StringBuilder()
        for (s in sentences) {
            if (buf.isNotEmpty() && buf.length + s.length > 280) {
                chunks.add(buf.toString().trim())
                buf.clear()
            }
            buf.append(s).append(' ')
            if (buf.length > 280) {
                chunks.add(buf.toString().trim())
                buf.clear()
            }
        }
        if (buf.isNotBlank()) chunks.add(buf.toString().trim())
        return chunks.mapIndexed { i, t -> SrtCue(i + 1, 0L, 0L, t) }
    }

    /** SRT when timestamps exist, otherwise plain sentence chunks. */
    fun planCues(raw: String): List<SrtCue> {
        val srt = parseSrt(raw)
        return if (srt.isNotEmpty()) srt else planPlainText(raw)
    }

    fun isTimed(cues: List<SrtCue>): Boolean = cues.any { it.endMs > it.startMs }

    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60
        val s = totalSec % 60
        return if (m > 0) "${m}m${"%02d".format(s)}s" else "${s}s"
    }

    suspend fun generate(
        context: Context,
        config: AgentConfig,
        cues: List<SrtCue>,
        voiceName: String,
        speed: Float,
        matchTiming: Boolean,
        outName: String,
        onProgress: (String) -> Unit = {}
    ): Mp3GenResult = withContext(Dispatchers.IO) {
        val key = config.azureSpeechKey.trim().ifBlank {
            if (config.provider == AiProvider.AZURE) config.apiKey.trim() else ""
        }
        if (key.isBlank()) {
            return@withContext Mp3GenResult(false, "No Azure Speech key found. Add your Azure key in Jarvis -> Config first.")
        }
        if (cues.isEmpty()) {
            return@withContext Mp3GenResult(false, "Nothing to speak — the text was empty.")
        }
        val region = config.azureSpeechRegion.trim().lowercase().ifEmpty { "southafricanorth" }
        val voice = voiceName.trim().ifBlank { config.azureSpeechVoice.trim().ifEmpty { "en-GB-RyanNeural" } }
        val locale = voice.split("-").take(2).joinToString("-").ifBlank { "en-GB" }
        val timed = matchTiming && isTimed(cues)
        val baseSpeed = speed.coerceIn(0.6f, 1.6f)
        val done = AtomicInteger(0)
        val sem = Semaphore(3)
        DiagnosticLog.log("TTS", "MP3 Studio start | voice=$voice cues=${cues.size} timed=$timed speed=$baseSpeed")
        onProgress("Synthesizing 0/${cues.size}...")

        val audios: List<ByteArray?> = coroutineScope {
            cues.map { cue ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val a = synthCue(key, region, voice, locale, cue, baseSpeed, timed)
                        onProgress("Synthesizing ${done.incrementAndGet()}/${cues.size}...")
                        a
                    }
                }
            }.awaitAll()
        }
        val failed = audios.indexOfFirst { it == null }
        if (failed >= 0) {
            return@withContext Mp3GenResult(
                false,
                "Azure failed on cue ${cues[failed].index} (\"${cues[failed].text.take(40)}...\"). Check internet / Azure key and try again."
            )
        }

        onProgress("Stitching timeline...")
        val out = ByteArrayOutputStream()
        var cursorMs = 0.0
        fun pad(ms: Double) {
            if (ms < FRAME_MS) return
            val frames = Math.round(ms / FRAME_MS).toInt()
            repeat(frames) { out.write(SILENT_FRAME, 0, SILENT_FRAME.size) }
            cursorMs += frames * FRAME_MS
        }
        cues.forEachIndexed { i, cue ->
            val a = audios[i]!!
            if (timed) pad(cue.startMs - cursorMs) else if (i > 0) pad(280.0)
            out.write(a, 0, a.size)
            cursorMs += a.size / BYTES_PER_MS
        }
        if (timed) {
            val lastEnd = cues.maxOf { it.endMs }
            pad(lastEnd - cursorMs)
        }

        val bytes = out.toByteArray()
        onProgress("Saving to Downloads...")
        val fileName = buildFileName(outName)
        val savedPath = try {
            saveToDownloads(context, fileName, bytes)
        } catch (e: Exception) {
            return@withContext Mp3GenResult(false, "Generated audio but couldn't save it: ${e.message}")
        }
        val dur = cursorMs.toLong()
        val sizeKb = bytes.size / 1024
        DiagnosticLog.log("TTS", "MP3 Studio saved $savedPath (${formatDuration(dur)}, ${sizeKb}KB, ${cues.size} cues)")
        Mp3GenResult(
            true,
            "Saved ${cues.size} cue${if (cues.size == 1) "" else "s"} (${formatDuration(dur)}, ${sizeKb} KB) -> $savedPath",
            savedPath,
            dur,
            cues.size
        )
    }

    private fun synthCue(
        key: String,
        region: String,
        voice: String,
        locale: String,
        cue: SrtCue,
        baseSpeed: Float,
        timed: Boolean
    ): ByteArray? {
        var bytes = fetchMp3(key, region, voice, locale, cue.text, baseSpeed) ?: return null
        if (timed) {
            val slot = cue.endMs - cue.startMs
            val dur = bytes.size / BYTES_PER_MS
            if (slot >= 800L && dur > slot * 1.03) {
                val needed = (baseSpeed * (dur / slot)).toFloat()
                    .coerceAtMost(baseSpeed * 1.5f)
                    .coerceAtMost(2.0f)
                fetchMp3(key, region, voice, locale, cue.text, needed)?.let { bytes = it }
            }
        }
        return bytes
    }

    private fun fetchMp3(
        key: String,
        region: String,
        voice: String,
        locale: String,
        text: String,
        rate: Float
    ): ByteArray? {
        val pct = Math.round((rate - 1.0f) * 100f)
        val rateAttr = if (pct >= 0) "+$pct%" else "$pct%"
        val esc = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
        val ssml = "<speak version='1.0' xml:lang='$locale'><voice name='$voice'><prosody rate='$rateAttr'>$esc</prosody></voice></speak>"
        repeat(3) { attempt ->
            try {
                val req = Request.Builder()
                    .url("https://$region.tts.speech.microsoft.com/cognitiveservices/v1")
                    .addHeader("Ocp-Apim-Subscription-Key", key)
                    .addHeader("Content-Type", "application/ssml+xml")
                    .addHeader("X-Microsoft-OutputFormat", OUTPUT_FORMAT)
                    .addHeader("User-Agent", "Jarvis-x24-TtsStudio")
                    .post(ssml.toRequestBody("application/ssml+xml; charset=utf-8".toMediaType()))
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val b = resp.body?.bytes()
                        if (b != null && b.size > 200) return stripId3(b)
                    } else if (resp.code != 429 && resp.code < 500) {
                        DiagnosticLog.log("TTS", "MP3 Studio Azure HTTP ${resp.code}: ${resp.body?.string()?.take(160).orEmpty()}")
                        return null
                    }
                }
            } catch (_: Exception) {
            }
            try { Thread.sleep(700L * (attempt + 1)) } catch (_: InterruptedException) {}
        }
        return null
    }

    private fun stripId3(b: ByteArray): ByteArray {
        if (b.size > 10 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) {
            val size = ((b[6].toInt() and 0x7F) shl 21) or ((b[7].toInt() and 0x7F) shl 14) or
                ((b[8].toInt() and 0x7F) shl 7) or (b[9].toInt() and 0x7F)
            val offset = 10 + size
            if (offset in 1 until b.size) return b.copyOfRange(offset, b.size)
        }
        return b
    }

    private fun buildFileName(requested: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = requested.trim().removeSuffix(".mp3").removeSuffix(".MP3")
            .replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .trim()
            .ifBlank { "jarvis_tts_$stamp" }
        return "$base.mp3"
    }

    private fun saveToDownloads(context: Context, fileName: String, data: ByteArray): String {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appCtx.contentResolver
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                ?: throw IllegalStateException("MediaStore refused to create the file")
            resolver.openOutputStream(uri)?.use { it.write(data) }
                ?: throw IllegalStateException("Could not open output stream")
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return "Download/$fileName"
        }
        val dir = File(appCtx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "JarvisTts").apply { mkdirs() }
        val f = File(dir, fileName)
        f.writeBytes(data)
        return f.absolutePath
    }
}
