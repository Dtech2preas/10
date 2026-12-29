package com.jonas.x24.agent

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * #5 Lightweight zero-dependency PDF text extractor for Jarvis (`web_pdf`).
 * Downloads a PDF (up to 6 MB) and inflates FlateDecode streams to pull readable
 * literal text strings `(text) Tj` / `[(text)] TJ` without bloating the APK!
 */
object WebPdfReader {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun readPdfUrl(url: String, maxChars: Int = 4500): String = withContext(Dispatchers.IO) {
        val clean = if (url.startsWith("http://") || url.startsWith("https://")) url.trim() else "https://${url.trim()}"
        try {
            val req = Request.Builder()
                .url(clean)
                .header("User-Agent", "Mozilla/5.0 Jarvis/4.2")
                .build()
            val bytes = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext "PDF fetch failed: HTTP ${resp.code} for $clean"
                val body = resp.body ?: return@withContext "Empty PDF response."
                val contentLen = body.contentLength()
                if (contentLen > 6 * 1024 * 1024L) {
                    return@withContext "PDF is larger than 6 MB — open it directly with web_show or open_url."
                }
                body.bytes()
            }
            if (bytes.size > 6 * 1024 * 1024) {
                return@withContext "PDF exceeded 6 MB limit."
            }
            val extracted = extractTextFromPdfBytes(bytes, maxChars)
            if (extracted.isBlank()) {
                "Downloaded PDF (${bytes.size / 1024} KB) from $clean, but it appears scanned/image-only or encrypted (no embedded text found)."
            } else {
                "=== PDF READER ($clean, ${bytes.size / 1024} KB) ===\n$extracted"
            }
        } catch (e: Exception) {
            "Failed to read PDF ($clean): ${e.message}"
        }
    }

    private fun extractTextFromPdfBytes(pdf: ByteArray, maxChars: Int): String {
        val out = StringBuilder()
        val latin = String(pdf, Charsets.ISO_8859_1)

        // 1. Decompress FlateDecode streams
        var searchIdx = 0
        while (out.length < maxChars) {
            val sStart = latin.indexOf("stream", searchIdx)
            if (sStart < 0) break
            var dataStart = sStart + 6
            if (dataStart < pdf.size && pdf[dataStart] == '\r'.code.toByte()) dataStart++
            if (dataStart < pdf.size && pdf[dataStart] == '\n'.code.toByte()) dataStart++
            val sEnd = latin.indexOf("endstream", dataStart)
            if (sEnd <= dataStart) break
            searchIdx = sEnd + 9

            val headerWindow = latin.substring((sStart - 240).coerceAtLeast(0), sStart)
            if (headerWindow.contains("/Image") || headerWindow.contains("/FontFile")) continue

            val chunk = if (headerWindow.contains("FlateDecode")) {
                inflateQuietly(pdf, dataStart, sEnd - dataStart)
            } else {
                String(pdf, dataStart, sEnd - dataStart, Charsets.ISO_8859_1)
            }
            if (!chunk.isNullOrBlank() && (chunk.contains("Tj") || chunk.contains("TJ"))) {
                appendPdfOperatorsText(chunk, out, maxChars)
            }
        }
        return out.toString()
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(maxChars)
    }

    private fun inflateQuietly(data: ByteArray, offset: Int, length: Int): String? {
        return try {
            val inf = Inflater()
            inf.setInput(data, offset, length)
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var guard = 0
            while (!inf.finished() && guard < 120) {
                val count = inf.inflate(buf)
                if (count == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break
                } else {
                    baos.write(buf, 0, count)
                }
                guard++
            }
            inf.end()
            baos.toString("ISO_8859_1")
        } catch (_: Exception) {
            null
        }
    }

    private fun appendPdfOperatorsText(streamText: String, out: StringBuilder, maxChars: Int) {
        val litRegex = Regex("\\(([^()\\\\]*(?:\\\\.[^()\\\\]*)*)\\)")
        var inTextBlock = false
        for (line in streamText.lineSequence()) {
            if (out.length >= maxChars) return
            if (line.contains("BT")) inTextBlock = true
            if (inTextBlock && (line.contains("Tj") || line.contains("TJ"))) {
                for (m in litRegex.findAll(line)) {
                    val raw = m.groupValues[1]
                        .replace("\\n", "\n")
                        .replace("\\r", " ")
                        .replace("\\t", " ")
                        .replace("\\(", "(")
                        .replace("\\)", ")")
                        .replace("\\\\", "\\")
                    if (raw.any { it.isLetterOrDigit() }) {
                        out.append(raw).append(' ')
                    }
                }
                out.append('\n')
            }
            if (line.contains("ET")) inTextBlock = false
        }
    }
}
