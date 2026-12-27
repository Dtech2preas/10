package com.jonas.x24

import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.jonas.x24.agent.AppMemoryStore
import com.jonas.x24.agent.BrainBackupManager
import com.jonas.x24.agent.BrainStore
import com.jonas.x24.agent.LocalMemoryStore

/**
 * Viewer/editor for Jarvis's structured SQLite Brain:
 * App Playbooks, Facts, Recipes, and Self-Correction Lessons.
 */
class BrainActivity : AppCompatActivity() {

    private lateinit var brain: BrainStore
    private lateinit var memory: LocalMemoryStore
    private lateinit var appMemory: AppMemoryStore
    private lateinit var tvStats: TextView
    private lateinit var etSearch: TextInputEditText
    private lateinit var llItems: LinearLayout
    private var activeTab: String = "playbooks"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_brain)

        brain = BrainStore.get(this)
        memory = LocalMemoryStore(this)
        appMemory = AppMemoryStore(this)
        brain.migrateLegacyNotesIfNeeded(memory)

        tvStats = findViewById(R.id.tvBrainStats)
        etSearch = findViewById(R.id.etBrainSearch)
        llItems = findViewById(R.id.llBrainItems)

        findViewById<ChipGroup>(R.id.cgBrainTab).setOnCheckedStateChangeListener { _, checkedIds ->
            activeTab = when (checkedIds.firstOrNull()) {
                R.id.chipTabFacts -> "facts"
                R.id.chipTabRecipes -> "recipes"
                R.id.chipTabLessons -> "lessons"
                else -> "playbooks"
            }
            render()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = render()
        })

        findViewById<MaterialButton>(R.id.btnBrainAdd).setOnClickListener {
            when (activeTab) {
                "playbooks" -> showPlaybookDialog(null, null, null)
                "facts" -> showFactDialog(null, "user", "", "")
                "recipes" -> showRecipeDialog(null, "", "", "", "")
                else -> showLessonDialog("", "", "")
            }
        }

        render()
    }

    private fun render() {
        tvStats.text = brain.getCountsSummary()
        val q = etSearch.text?.toString()?.trim()?.lowercase().orEmpty()
        llItems.removeAllViews()

        when (activeTab) {
            "playbooks" -> {
                val list = brain.listPlaybooks().filter {
                    q.isEmpty() || "${it.packageName} ${it.appLabel} ${it.rules}".lowercase().contains(q)
                }
                if (list.isEmpty()) addEmpty("No playbooks matched.")
                list.forEach { pb ->
                    addCard(
                        title = "${pb.appLabel} (${pb.packageName})",
                        body = pb.rules,
                        onTap = { showPlaybookDialog(pb.packageName, pb.appLabel, pb.rules) },
                        onDelete = {
                            brain.deletePlaybook(pb.packageName)
                            backupAndRefresh("Playbook deleted.")
                        }
                    )
                }
            }

            "facts" -> {
                val list = brain.listFacts(200).filter {
                    q.isEmpty() || "${it.category} ${it.tags} ${it.content}".lowercase().contains(q)
                }
                if (list.isEmpty()) addEmpty("No facts saved yet.")
                list.forEach { f ->
                    val tagStr = if (f.tags.isNotBlank()) " · #${f.tags}" else ""
                    addCard(
                        title = "[${f.category}]$tagStr",
                        body = f.content,
                        onTap = { showFactDialog(f.id, f.category, f.content, f.tags) },
                        onDelete = {
                            brain.deleteFact(f.id)
                            backupAndRefresh("Fact deleted.")
                        }
                    )
                }
            }

            "recipes" -> {
                val list = brain.listRecipes(100).filter {
                    q.isEmpty() || "${it.name} ${it.triggerText} ${it.steps} ${it.appPkg}".lowercase().contains(q)
                }
                if (list.isEmpty()) addEmpty("No recipes saved yet.")
                list.forEach { r ->
                    addCard(
                        title = "${r.name}${if (r.appPkg.isNotBlank()) " (${r.appPkg})" else ""}",
                        body = "When: ${r.triggerText}\n${r.steps}",
                        onTap = { showRecipeDialog(r.id, r.name, r.triggerText, r.steps, r.appPkg) },
                        onDelete = {
                            brain.deleteRecipe(r.id)
                            backupAndRefresh("Recipe deleted.")
                        }
                    )
                }
            }

            "lessons" -> {
                val list = brain.listLessons(100).filter {
                    q.isEmpty() || "${it.appPkg} ${it.mistake} ${it.fix}".lowercase().contains(q)
                }
                if (list.isEmpty()) addEmpty("No lessons logged yet.")
                list.forEach { l ->
                    addCard(
                        title = l.appPkg.ifBlank { "general" },
                        body = "Avoid: ${l.mistake}\nDo: ${l.fix}",
                        onTap = {
                            AlertDialog.Builder(this)
                                .setTitle("Delete lesson?")
                                .setMessage("Avoid: ${l.mistake}\nDo: ${l.fix}")
                                .setPositiveButton("Delete") { _, _ ->
                                    brain.deleteLesson(l.id)
                                    backupAndRefresh("Lesson deleted.")
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        },
                        onDelete = {
                            brain.deleteLesson(l.id)
                            backupAndRefresh("Lesson deleted.")
                        }
                    )
                }
            }
        }
    }

    private fun addEmpty(msg: String) {
        llItems.addView(TextView(this).apply {
            text = msg
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            setPadding(8, 24, 8, 24)
        })
    }

    private fun addCard(title: String, body: String, onTap: () -> Unit, onDelete: () -> Unit) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 22, 28, 22)
            setBackgroundColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 16 }
            setOnClickListener { onTap() }
            setOnLongClickListener {
                AlertDialog.Builder(this@BrainActivity)
                    .setTitle("Delete entry?")
                    .setMessage(title)
                    .setPositiveButton("Delete") { _, _ -> onDelete() }
                    .setNegativeButton("Cancel", null)
                    .show()
                true
            }
        }
        card.addView(TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#60A5FA"))
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        card.addView(TextView(this).apply {
            text = body
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            setPadding(0, 6, 0, 0)
        })
        llItems.addView(card)
    }

    private fun backupAndRefresh(msg: String) {
        BrainBackupManager.autoBackup(this, memory, appMemory)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        render()
    }

    private fun inputBox(hint: String, value: String, multi: Boolean = false): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        if (multi) {
            minLines = 3
            maxLines = 8
        }
    }

    private fun wrap(vararg views: EditText): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(44, 20, 44, 4)
        views.forEach { addView(it) }
    }

    private fun showPlaybookDialog(pkg: String?, label: String?, rules: String?) {
        val etPkg = inputBox("Package (e.g. com.termux)", pkg.orEmpty())
        val etLbl = inputBox("App label (e.g. Termux)", label.orEmpty())
        val etRules = inputBox("Rules injected when this app is open", rules.orEmpty(), multi = true)
        AlertDialog.Builder(this)
            .setTitle(if (pkg == null) "Add App Playbook" else "Edit Playbook")
            .setView(wrap(etPkg, etLbl, etRules))
            .setPositiveButton("Save") { _, _ ->
                if (brain.upsertPlaybook(etPkg.text.toString(), etLbl.text.toString(), etRules.text.toString())) {
                    backupAndRefresh("Playbook saved.")
                }
            }
            .setNeutralButton(if (pkg != null) "Delete" else null) { _, _ ->
                if (pkg != null) {
                    brain.deletePlaybook(pkg)
                    backupAndRefresh("Playbook deleted.")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFactDialog(id: Long?, category: String, content: String, tags: String) {
        val etCat = inputBox("Category (user, projects, music, school...)", category)
        val etTags = inputBox("Tags (comma-separated, optional)", tags)
        val etContent = inputBox("Fact or preference", content, multi = true)
        AlertDialog.Builder(this)
            .setTitle(if (id == null) "Add Fact" else "Edit Fact")
            .setView(wrap(etCat, etTags, etContent))
            .setPositiveButton("Save") { _, _ ->
                if (id == null) brain.addFact(etContent.text.toString(), etCat.text.toString(), etTags.text.toString())
                else brain.updateFact(id, etContent.text.toString(), etCat.text.toString(), etTags.text.toString())
                backupAndRefresh("Fact saved.")
            }
            .setNeutralButton(if (id != null) "Delete" else null) { _, _ ->
                if (id != null) {
                    brain.deleteFact(id)
                    backupAndRefresh("Fact deleted.")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRecipeDialog(id: Long?, name: String, trigger: String, steps: String, appPkg: String) {
        val etName = inputBox("Recipe name", name)
        val etApp = inputBox("App package (optional)", appPkg)
        val etTrig = inputBox("When to use it (keywords)", trigger)
        val etSteps = inputBox("Steps / exact command", steps, multi = true)
        AlertDialog.Builder(this)
            .setTitle(if (id == null) "Add Recipe" else "Edit Recipe")
            .setView(wrap(etName, etApp, etTrig, etSteps))
            .setPositiveButton("Save") { _, _ ->
                if (id == null) brain.addRecipe(etName.text.toString(), etTrig.text.toString(), etSteps.text.toString(), etApp.text.toString())
                else brain.updateRecipe(id, etName.text.toString(), etTrig.text.toString(), etSteps.text.toString(), etApp.text.toString())
                backupAndRefresh("Recipe saved.")
            }
            .setNeutralButton(if (id != null) "Delete" else null) { _, _ ->
                if (id != null) {
                    brain.deleteRecipe(id)
                    backupAndRefresh("Recipe deleted.")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLessonDialog(appPkg: String, mistake: String, fix: String) {
        val etApp = inputBox("App package (e.g. com.termux)", appPkg)
        val etMistake = inputBox("Mistake to avoid", mistake)
        val etFix = inputBox("What to do instead", fix, multi = true)
        AlertDialog.Builder(this)
            .setTitle("Add Lesson")
            .setView(wrap(etApp, etMistake, etFix))
            .setPositiveButton("Save") { _, _ ->
                brain.addLesson(etApp.text.toString(), etMistake.text.toString(), etFix.text.toString())
                backupAndRefresh("Lesson saved.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
