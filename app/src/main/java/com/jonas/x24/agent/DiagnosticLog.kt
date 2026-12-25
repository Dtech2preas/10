package com.jonas.x24.agent

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Persistent, secret-redacted diagnostic logger for Jarvis v2.
 * Records conversation turns, AI request/response metadata, tool executions,
 * Termux results, TTS timing/errors, and Accessibility lifecycle events.
 */
object DiagnosticLog {

    private const val FILE_NAME = "jarvis_diagnostic.log"
    private const val MAX_LINES = 600
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val lines = CopyOnWriteArrayList<String>()

    @Volatile
    private var logFile: File? = null

    @Volatile
    var lastAccessEvent: String = "(none yet)"

    fun init(context: Context) {
        if (logFile != null) return
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        logFile = file
        try {
            if (file.exists()) {
                val existing = file.readLines()
                val tail = if (existing.size > MAX_LINES) existing.takeLast(MAX_LINES) else existing
                lines.clear()
                lines.addAll(tail)
            }
        } catch (_: Exception) {
        }
        log(
            "SYS",
            "App init | ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
        )
    }

    fun log(tag: String, message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val clean = redactSecrets(message)
            .replace("\r", "")
            .take(2500)
        val entry = "[$ts][$tag] $clean"
        if (tag == "ACCESS") {
            lastAccessEvent = entry
        }
        lines.add(entry)
        while (lines.size > MAX_LINES) {
            try {
                lines.removeAt(0)
            } catch (_: Exception) {
                break
            }
        }
        persistAppend(entry)
    }

    fun err(tag: String, message: String, throwable: Throwable? = null) {
        val detail = if (throwable != null) {
            "$message | ${throwable::class.java.simpleName}: ${throwable.message}\n${throwable.stackTraceToString().take(900)}"
        } else {
            message
        }
        log("ERR/$tag", detail)
    }

    fun getAllText(header: String = ""): String {
        val body = lines.joinToString("\n")
        return buildString {
            if (header.isNotBlank()) {
                append(header.trim()).append("\n")
                append("=".repeat(44)).append("\n")
            }
            append(body.ifEmpty { "(no log entries yet)" })
        }
    }

    fun getLineCount(): Int = lines.size

    fun clear() {
        lines.clear()
        try {
            logFile?.writeText("")
        } catch (_: Exception) {
        }
        log("SYS", "Logs cleared by user.")
    }

    private fun persistAppend(line: String) {
        val file = logFile ?: return
        try {
            synchronized(file) {
                file.appendText(line + "\n")
                if (file.length() > 260_000L) {
                    val trimmed = file.readLines().takeLast(MAX_LINES / 2)
                    file.writeText(trimmed.joinToString("\n") + "\n")
                }
            }
        } catch (_: Exception) {
        }
    }

    fun redactSecrets(input: String): String {
        return input
            .replace(Regex("AIza[0-9A-Za-z_\\-]{20,}"), "AIza***REDACTED***")
            .replace(Regex("(?i)(bearer\\s+)[0-9A-Za-z._\\-]{12,}"), "$1***REDACTED***")
            .replace(Regex("(?i)(api[-_]?key[\"']?\\s*[:=]\\s*[\"']?)[^\\s\"',}]+"), "$1***REDACTED***")
            .replace(Regex("data:image/\\w+;base64,[A-Za-z0-9+/=]{80,}"), "<base64-image-omitted>")
    }
}
