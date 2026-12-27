package com.jonas.x24

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.jonas.x24.agent.AppMemoryStore
import com.jonas.x24.agent.DiagnosticLog
import com.jonas.x24.agent.LocalMemoryStore
import com.jonas.x24.agent.TokenTracker
import com.jonas.x24.services.x24AccessibilityService
import com.jonas.x24.services.x24NotificationService
import java.io.File

class LogsActivity : AppCompatActivity() {

    private lateinit var tvMeta: TextView
    private lateinit var tvHealth: TextView
    private lateinit var tvBody: TextView
    private lateinit var svLogs: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_logs)

        tvMeta = findViewById(R.id.tvLogMeta)
        tvHealth = findViewById(R.id.tvHealthHeader)
        tvBody = findViewById(R.id.tvLogBody)
        svLogs = findViewById(R.id.svLogs)

        findViewById<MaterialButton>(R.id.btnSaveLogsFile).setOnClickListener {
            val text = DiagnosticLog.getAllText(buildHealthHeader())
            val (_, msg) = saveToDownloads(text)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }

        findViewById<MaterialButton>(R.id.btnCopyAllLogs).setOnClickListener {
            val text = DiagnosticLog.getAllText(buildHealthHeader())
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Jarvis Logs", text))
            Toast.makeText(
                this,
                "Copied ${DiagnosticLog.getLineCount()} log entries (API keys redacted).",
                Toast.LENGTH_SHORT
            ).show()
        }

        findViewById<MaterialButton>(R.id.btnClearLogs).setOnClickListener {
            DiagnosticLog.clear()
            render()
        }

        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun saveToDownloads(content: String): Pair<Boolean, String> {
        val fileName = "jarvis_logs.txt"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = contentResolver
                val sel = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
                resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    sel,
                    arrayOf(fileName, "${Environment.DIRECTORY_DOWNLOADS}/")
                )
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: return false to "Could not create Download/$fileName"
                resolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                true to "Saved to Download/$fileName"
            } else {
                @Suppress("DEPRECATION")
                val file = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), fileName)
                file.writeText(content, Charsets.UTF_8)
                true to "Saved to ${file.absolutePath}"
            }
        } catch (e: Exception) {
            false to "Save failed: ${e.message}"
        }
    }

    private fun buildHealthHeader(): String {
        val cfg = LocalMemoryStore(this).loadConfig()
        val (apps, ctrls) = AppMemoryStore(this).getStats()
        val pm = getSystemService(PowerManager::class.java)
        val unrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
        val accessOn = x24AccessibilityService.instance != null
        val notifOn = x24NotificationService.instance != null
        val budget = if (cfg.provider == com.jonas.x24.agent.AiProvider.AZURE) 100.0 else 10.0
        val meter = TokenTracker.formatSummary(this, budget)
        return buildString {
            append("Version: ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\n")
            append("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})\n")
            append("Provider: ${cfg.provider.id} | Model: ${cfg.model}\n")
            append("Usage: $meter\n")
            append("Voice: ${if (cfg.voiceOut) "ON" else "OFF"} | TTS: ${cfg.ttsEngine.id} (${cfg.ttsVoice})\n")
            val stepsStr = if (cfg.maxSteps == 0) "Auto(500)" else if (cfg.realtimeMode) "${cfg.maxSteps}(RT>=250)" else "${cfg.maxSteps}"
            append("Accessibility: ${if (accessOn) "ON" else "OFF"} | Realtime: ${if (cfg.realtimeMode) "ON" else "OFF"} | MaxSteps: $stepsStr | Battery: ${if (unrestricted) "YES" else "NO"} | Notifs: ${if (notifOn) "ON" else "OFF"}\n")
            append("Goal: ${com.jonas.x24.agent.GoalManager.formatHeaderTag(this@LogsActivity)}\n")
            append("Learned Layouts: $apps apps / $ctrls buttons\n")
            append("Last ACCESS event: ${DiagnosticLog.lastAccessEvent}")
        }
    }

    private fun render() {
        val header = buildHealthHeader()
        tvHealth.text = header
        tvMeta.text = "${DiagnosticLog.getLineCount()} entries (keys auto-redacted)"
        tvBody.text = DiagnosticLog.getAllText()
        svLogs.post { svLogs.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
