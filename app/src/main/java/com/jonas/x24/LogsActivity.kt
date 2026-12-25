package com.jonas.x24

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.jonas.x24.agent.AppMemoryStore
import com.jonas.x24.agent.DiagnosticLog
import com.jonas.x24.agent.LocalMemoryStore
import com.jonas.x24.services.x24AccessibilityService
import com.jonas.x24.services.x24NotificationService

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

        findViewById<MaterialButton>(R.id.btnRefreshLogs).setOnClickListener { render() }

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

    private fun buildHealthHeader(): String {
        val cfg = LocalMemoryStore(this).loadConfig()
        val (apps, ctrls) = AppMemoryStore(this).getStats()
        val pm = getSystemService(PowerManager::class.java)
        val unrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
        val accessOn = x24AccessibilityService.instance != null
        val notifOn = x24NotificationService.instance != null
        val meter = com.jonas.x24.agent.TokenTracker.formatSummary(this)
        return buildString {
            append("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})\n")
            append("Provider: ${cfg.provider.id} | Model: ${cfg.model}\n")
            append("Usage: $meter\n")
            append("Voice: ${if (cfg.voiceOut) "ON" else "OFF"} | TTS: ${cfg.ttsEngine.id} (${cfg.ttsVoice})\n")
            append("Accessibility: ${if (accessOn) "ON" else "OFF"} | Battery Unrestricted: ${if (unrestricted) "YES" else "NO"} | Notifs: ${if (notifOn) "ON" else "OFF"}\n")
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
