package com.jonas.x24

import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.jonas.x24.agent.LocalMemoryStore
import com.jonas.x24.agent.TtsMp3Studio
import com.jonas.x24.agent.VoiceEngine
import kotlinx.coroutines.launch

/**
 * TTS -> MP3 Studio: paste text or SRT subtitles, pick any Azure Neural voice,
 * and save a timeline-accurate MP3 straight into Downloads.
 */
class TtsStudioActivity : AppCompatActivity() {

    private lateinit var etText: EditText
    private lateinit var etName: EditText
    private lateinit var spVoice: Spinner
    private lateinit var spSpeed: Spinner
    private lateinit var cbTiming: CheckBox
    private lateinit var tvInfo: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnGenerate: Button

    private val voiceValues = mutableListOf<String>()
    private val speedLabels = listOf("0.85x (slower)", "0.95x", "1.0x (normal)", "1.1x", "1.2x (faster)")
    private val speedValues = listOf(0.85f, 0.95f, 1.0f, 1.1f, 1.2f)

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (text.isBlank()) {
                Toast.makeText(this, "That file is empty.", Toast.LENGTH_SHORT).show()
            } else {
                etText.setText(text)
                val nm = contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                }
                if (!nm.isNullOrBlank() && etName.text.isNullOrBlank()) {
                    etName.setText(nm.substringBeforeLast('.'))
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't read file: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun styledAdapter(items: List<String>): ArrayAdapter<String> =
        object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply { setTextColor(Color.WHITE) }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#1E293B"))
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                }
        }.also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#94A3B8"))
        textSize = 12f
        setPadding(0, dp(14), 0, dp(4))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "TTS → MP3 Studio"
        val cfg = LocalMemoryStore(this).loadConfig()

        val labels = mutableListOf<String>()
        voiceValues.add(cfg.azureSpeechVoice.ifBlank { "en-GB-RyanNeural" })
        labels.add("Current voice: ${voiceValues[0]}")
        for ((id, name) in VoiceEngine.AZURE_VOICES) {
            if (id == voiceValues[0]) continue
            voiceValues.add(id)
            labels.add(name)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(28))
        }
        root.addView(TextView(this).apply {
            text = "TTS → MP3 Studio"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
        })
        root.addView(TextView(this).apply {
            text = "Paste plain text or SRT subtitles (with 00:00:00,000 --> 00:00:05,500 timestamps). " +
                "Jarvis speaks every cue in your Azure voice, keeps the timing, and saves an MP3 to your Downloads."
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(6), 0, dp(10))
        })

        etText = EditText(this).apply {
            hint = "Paste text or SRT here..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#131B2E"))
            minLines = 9
            maxLines = 16
            gravity = android.view.Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        root.addView(etText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        tvInfo = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#FBBF24"))
            setPadding(0, dp(6), 0, 0)
            text = "Waiting for text..."
        }
        root.addView(tvInfo)

        root.addView(Button(this).apply {
            text = "Import .txt / .srt file"
            setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        })

        root.addView(label("VOICE"))
        spVoice = Spinner(this).apply { adapter = styledAdapter(labels) }
        root.addView(spVoice)

        root.addView(label("SPEED"))
        spSpeed = Spinner(this).apply {
            adapter = styledAdapter(speedLabels)
            setSelection(2)
        }
        root.addView(spSpeed)

        cbTiming = CheckBox(this).apply {
            text = "Match subtitle timing (silence between cues, auto speed-up when a line is too long)"
            setTextColor(Color.WHITE)
            isChecked = true
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(cbTiming)

        root.addView(label("FILE NAME (saved as .mp3 in Downloads)"))
        etName = EditText(this).apply {
            hint = "e.g. dtech_quizzes_promo"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#131B2E"))
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(etName)

        btnGenerate = Button(this).apply {
            text = "Generate MP3"
            setOnClickListener { generate() }
        }
        root.addView(btnGenerate, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(18)
        })

        tvStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(tvStatus)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1220"))
            addView(root)
        })

        etText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = updateInfo()
        })
    }

    private fun updateInfo() {
        val raw = etText.text?.toString().orEmpty()
        if (raw.isBlank()) {
            tvInfo.text = "Waiting for text..."
            return
        }
        val cues = TtsMp3Studio.planCues(raw)
        val timed = TtsMp3Studio.isTimed(cues)
        tvInfo.text = if (timed) {
            "Detected ${cues.size} timed cue(s) · timeline ${TtsMp3Studio.formatDuration(cues.maxOf { it.endMs })}"
        } else {
            "Plain text · ${cues.size} chunk(s), no timestamps"
        }
    }

    private fun generate() {
        val raw = etText.text?.toString().orEmpty()
        if (raw.isBlank()) {
            Toast.makeText(this, "Paste some text first.", Toast.LENGTH_SHORT).show()
            return
        }
        val cfg = LocalMemoryStore(this).loadConfig()
        val cues = TtsMp3Studio.planCues(raw)
        val voice = voiceValues.getOrElse(spVoice.selectedItemPosition) { voiceValues.first() }
        val speed = speedValues.getOrElse(spSpeed.selectedItemPosition) { 1.0f }
        val name = etName.text?.toString().orEmpty()
        val match = cbTiming.isChecked

        btnGenerate.isEnabled = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvStatus.text = "Starting..."
        lifecycleScope.launch {
            val res = TtsMp3Studio.generate(this@TtsStudioActivity, cfg, cues, voice, speed, match, name) { msg ->
                runOnUiThread { tvStatus.text = msg }
            }
            tvStatus.text = if (res.ok) "✅ ${res.message}" else "⚠️ ${res.message}"
            btnGenerate.isEnabled = true
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Toast.makeText(this@TtsStudioActivity, if (res.ok) "MP3 saved to Downloads" else "Generation failed", Toast.LENGTH_LONG).show()
        }
    }
}
