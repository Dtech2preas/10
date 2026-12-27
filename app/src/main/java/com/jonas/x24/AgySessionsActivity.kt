package com.jonas.x24

import android.graphics.Color
import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.jonas.x24.agent.AgySession
import com.jonas.x24.agent.AppMemoryStore
import com.jonas.x24.agent.BrainBackupManager
import com.jonas.x24.agent.BrainStore
import com.jonas.x24.agent.GoalManager
import com.jonas.x24.agent.LocalMemoryStore
import com.jonas.x24.agent.TermuxBridge
import com.jonas.x24.services.x24AccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Manages named Termux / agy project sessions with repo paths, status JSON paths,
 * and hardcoded status-JSON update rules for live Jarvis supervision.
 */
class AgySessionsActivity : AppCompatActivity() {

    private lateinit var brain: BrainStore
    private lateinit var memory: LocalMemoryStore
    private lateinit var appMemory: AppMemoryStore
    private lateinit var termux: TermuxBridge
    private lateinit var llItems: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_agy_sessions)

        brain = BrainStore.get(this)
        memory = LocalMemoryStore(this)
        appMemory = AppMemoryStore(this)
        termux = TermuxBridge(this)
        llItems = findViewById(R.id.llAgyItems)

        findViewById<MaterialButton>(R.id.btnAgyAdd).setOnClickListener {
            showEditDialog(null)
        }
        findViewById<MaterialButton>(R.id.btnAgyAddCmd).setOnClickListener {
            showFastCmdDialog(null)
        }
        render()
    }

    private fun render() {
        llItems.removeAllViews()
        // Section 1: Termux Fast Commands (/usage, /goal, ...)
        llItems.addView(TextView(this).apply {
            text = "FAST COMMANDS (/usage, /goal, ...)"
            setTextColor(Color.parseColor("#F59E0B"))
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(4, 4, 4, 10)
        })
        val fastCmds = brain.listFastCommands()
        fastCmds.forEach { fc ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 18, 24, 18)
                setBackgroundColor(Color.parseColor("#1D2842"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 12 }
                setOnClickListener { showFastCmdDialog(fc) }
            }
            card.addView(TextView(this).apply {
                text = "${fc.command}  —  ${fc.title}"
                setTextColor(Color.parseColor("#FBBF24"))
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = fc.whenToUse
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 12f
                setPadding(0, 4, 0, 0)
            })
            llItems.addView(card)
        }

        llItems.addView(TextView(this).apply {
            text = "PROJECT SESSIONS"
            setTextColor(Color.parseColor("#22D3EE"))
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(4, 18, 4, 10)
        })
        val sessions = brain.listAgySessions()
        if (sessions.isEmpty()) {
            llItems.addView(TextView(this).apply {
                text = "No agy sessions saved yet. Tap + Add to register one."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 13f
                setPadding(8, 24, 8, 24)
            })
            return
        }
        sessions.forEach { s ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(28, 22, 28, 22)
                setBackgroundColor(Color.parseColor("#131B2E"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 16 }
                setOnClickListener { showEditDialog(s) }
            }
            card.addView(TextView(this).apply {
                text = "${s.name}  (plain Termux)"
                setTextColor(Color.parseColor("#22D3EE"))
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            if (s.description.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = s.description
                    setTextColor(Color.parseColor("#F1F5F9"))
                    textSize = 13f
                    setPadding(0, 4, 0, 0)
                })
            }
            card.addView(TextView(this).apply {
                text = "Cmd: ${s.command}\nRepo: ${s.repoPath.ifBlank { "~" }}\nStatus JSON: ${s.statusJsonPath.ifBlank { "(unset)" }}"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11f
                setPadding(0, 6, 0, 8)
            })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(MaterialButton(this).apply {
                text = "Launch Live"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = 8
                }
                setOnClickListener { launchLive(s) }
            })
            row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Edit"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = 8
                }
                setOnClickListener { showEditDialog(s) }
            })
            card.addView(row)
            llItems.addView(card)
        }
    }

    private fun launchLive(s: AgySession) {
        val cfg = memory.loadConfig()
        memory.saveConfig(cfg.copy(realtimeMode = true, maxSteps = maxOf(cfg.maxSteps, 250)))
        x24AccessibilityService.setRealtimeMode(true)
        if (!GoalManager.load(this).active) {
            GoalManager.startGoal(this, "Supervise agy session '${s.name}'", idleTimeoutSecs = 90, nudgeText = "continue supervising agy session ${s.name}")
        }
        GoalManager.setActiveAgySession(this, s.name)
        val workDir = s.repoPath.ifBlank { TermuxBridge.TERMUX_HOME }
        val safeLabel = s.name.replace("'", "")
        val cmd = "echo '=== AGY SESSION: $safeLabel ==='; cd '$workDir' 2>/dev/null || true; ${s.command}"
        lifecycleScope.launch {
            val runningPids = termux.findRunningAgyPids(s.command)
            if (runningPids.isNotEmpty()) {
                termux.openTermux()
                Toast.makeText(
                    this@AgySessionsActivity,
                    "'${s.name}' is already active (PID ${runningPids.joinToString(",")}) — switched to Termux.",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                termux.openTermux()
                delay(550)
                val res = termux.runCommand(
                    "ui_agy_${s.id}",
                    cmd,
                    workDir = workDir,
                    background = false,
                    sessionAction = TermuxBridge.SESSION_ACTION_SWITCH_NEW
                )
                Toast.makeText(this@AgySessionsActivity, res.output.take(120), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun box(hint: String, value: String, multi: Boolean = false): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        if (multi) {
            minLines = 2
            maxLines = 6
        }
    }

    private fun showEditDialog(existing: AgySession?) {
        val etName = box("Short name (e.g. jarvis, music, quizzes)", existing?.name.orEmpty())
        val etCmd = box("Start command (e.g. agy --conversation=... --dangerously-skip-permissions)", existing?.command.orEmpty(), multi = true)
        val etRepo = box("Repo path (e.g. /data/data/com.termux/files/home/10)", existing?.repoPath.orEmpty())
        val etJson = box("Status JSON path (e.g. .../10/.jarvis_status.json)", existing?.statusJsonPath.orEmpty())
        val etDesc = box("Short description", existing?.description.orEmpty(), multi = true)
        val etRule = box("Hardcoded status-JSON update rule", existing?.autoUpdateRule ?: BrainStore.DEFAULT_AGY_STATUS_RULE, multi = true)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 16, 44, 4)
            listOf(etName, etCmd, etRepo, etJson, etDesc, etRule).forEach { addView(it) }
        }

        val scroll = android.widget.ScrollView(this).apply { addView(container) }
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add Agy Session" else "Edit '${existing.name}'")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                if (existing != null && !existing.name.equals(etName.text.toString().trim(), true)) {
                    brain.deleteAgySession(existing.name)
                }
                val ok = brain.upsertAgySession(
                    etName.text.toString(),
                    etCmd.text.toString(),
                    etRepo.text.toString(),
                    etJson.text.toString(),
                    etDesc.text.toString(),
                    etRule.text.toString()
                )
                if (ok) {
                    BrainBackupManager.autoBackup(this, memory, appMemory)
                    Toast.makeText(this, "Saved agy session.", Toast.LENGTH_SHORT).show()
                    render()
                } else {
                    Toast.makeText(this, "Name and command are required.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton(if (existing != null) "Delete" else null) { _, _ ->
                if (existing != null) {
                    brain.deleteAgySession(existing.name)
                    BrainBackupManager.autoBackup(this, memory, appMemory)
                    Toast.makeText(this, "Deleted '${existing.name}'.", Toast.LENGTH_SHORT).show()
                    render()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFastCmdDialog(existing: com.jonas.x24.agent.TermuxFastCommand?) {
        val etCmd = box("Command (e.g. /usage, /goal)", existing?.command.orEmpty())
        val etTitle = box("Short label (e.g. Check AI usage & refresh)", existing?.title.orEmpty())
        val etWhen = box("When Jarvis should use (or NOT use) it", existing?.whenToUse.orEmpty(), multi = true)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 16, 44, 4)
            listOf(etCmd, etTitle, etWhen).forEach { addView(it) }
        }
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add Fast Command" else "Edit '${existing.command}'")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                if (existing != null && !existing.command.equals(etCmd.text.toString().trim(), true)) {
                    brain.deleteFastCommand(existing.command)
                }
                if (brain.upsertFastCommand(etCmd.text.toString(), etTitle.text.toString(), etWhen.text.toString())) {
                    BrainBackupManager.autoBackup(this, memory, appMemory)
                    Toast.makeText(this, "Fast command saved.", Toast.LENGTH_SHORT).show()
                    render()
                }
            }
            .setNeutralButton(if (existing != null) "Delete" else null) { _, _ ->
                if (existing != null) {
                    brain.deleteFastCommand(existing.command)
                    BrainBackupManager.autoBackup(this, memory, appMemory)
                    Toast.makeText(this, "Deleted '${existing.command}'.", Toast.LENGTH_SHORT).show()
                    render()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
