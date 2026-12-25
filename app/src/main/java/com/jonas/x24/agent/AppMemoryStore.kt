package com.jonas.x24.agent

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

data class LearnedControl(
    val action: String,
    val label: String = "",
    val viewId: String = "",
    val normX: Float = -1f,
    val normY: Float = -1f,
    val hits: Int = 1,
    val fails: Int = 0,
    val lastUsed: Long = System.currentTimeMillis()
) {
    fun toCompactLine(): String {
        val parts = mutableListOf<String>()
        if (viewId.isNotBlank()) parts.add("id=$viewId")
        if (label.isNotBlank()) parts.add("\"${label.take(40)}\"")
        if (normX in 0f..1f && normY in 0f..1f) {
            parts.add(String.format(java.util.Locale.US, "pos=(%.2f,%.2f)", normX, normY))
        }
        return "- $action -> ${parts.joinToString(" ")} (hits=$hits)"
    }
}

data class LearnedAppLayout(
    val packageName: String,
    val appLabel: String,
    val controls: MutableMap<String, LearnedControl> = mutableMapOf(),
    val lastUpdated: Long = System.currentTimeMillis()
)

data class FlowStep(
    val tool: String,
    val argsJson: String = "{}"
)

data class LearnedFlow(
    val name: String,
    val appLabel: String,
    val steps: List<FlowStep>,
    val uses: Int = 0
)

/**
 * Local per-app UI layout memory so Jarvis remembers fixed buttons
 * (by viewId, label, and normalized screen coordinates) and can tap them
 * directly without needing an extra read_screen step every time.
 */
class AppMemoryStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    @Synchronized
    private fun loadAll(): MutableMap<String, LearnedAppLayout> {
        val raw = prefs.getString(KEY_LAYOUTS, "{}") ?: "{}"
        return try {
            val type = object : TypeToken<MutableMap<String, LearnedAppLayout>>() {}.type
            gson.fromJson(raw, type) ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    @Synchronized
    private fun saveAll(map: Map<String, LearnedAppLayout>) {
        prefs.edit().putString(KEY_LAYOUTS, gson.toJson(map)).apply()
    }

    @Synchronized
    fun saveControl(
        packageName: String,
        appLabel: String,
        action: String,
        label: String = "",
        viewId: String = "",
        normX: Float = -1f,
        normY: Float = -1f
    ): LearnedControl {
        val pkg = packageName.trim()
        val key = normalizeActionKey(action)
        val all = loadAll()
        val existing = all[pkg] ?: LearnedAppLayout(
            packageName = pkg,
            appLabel = appLabel.ifBlank { pkg }
        )
        val prev = existing.controls[key]
        val updated = LearnedControl(
            action = key,
            label = label.trim().ifEmpty { prev?.label.orEmpty() },
            viewId = viewId.trim().ifEmpty { prev?.viewId.orEmpty() },
            normX = if (normX in 0f..1f) normX else (prev?.normX ?: -1f),
            normY = if (normY in 0f..1f) normY else (prev?.normY ?: -1f),
            hits = (prev?.hits ?: 0) + 1,
            fails = 0,
            lastUsed = System.currentTimeMillis()
        )
        existing.controls[key] = updated
        // Keep up to 25 controls per app, pruning least-used
        if (existing.controls.size > 25) {
            val dropKey = existing.controls.entries
                .minByOrNull { it.value.lastUsed }?.key
            if (dropKey != null) existing.controls.remove(dropKey)
        }
        all[pkg] = existing.copy(
            appLabel = appLabel.ifBlank { existing.appLabel },
            lastUpdated = System.currentTimeMillis()
        )
        // Keep up to 30 apps total
        if (all.size > 30) {
            val dropPkg = all.entries.minByOrNull { it.value.lastUpdated }?.key
            if (dropPkg != null) all.remove(dropPkg)
        }
        saveAll(all)
        return updated
    }

    private val dynamicLabelRegex = Regex(
        "(,\\s*empty$|\\bon\\s+[a-h][1-8]$|^\\d{1,2}:\\d{2}(?::\\d{2})?$|^\\d+$)",
        RegexOption.IGNORE_CASE
    )

    @Synchronized
    fun autoLearnFromElement(snapshot: ScreenSnapshot, el: ScreenElement) {
        if (snapshot.packageName.isBlank() || snapshot.packageName == "unknown") return
        // Skip system/launcher noise, passwords, and dynamic board/list cells (e.g. Chess squares, clocks)
        if (el.isPassword || snapshot.packageName == "com.android.systemui") return
        if (el.viewId.isNullOrBlank() && el.label.isBlank()) return
        if (snapshot.width <= 0 || snapshot.height <= 0) return
        if (dynamicLabelRegex.containsMatchIn(el.label.trim())) return
        if (el.label.equals("View", ignoreCase = true) && el.viewId.isNullOrBlank()) return

        val rawName = when {
            el.label.isNotBlank() && el.label.length <= 28 -> el.label
            !el.viewId.isNullOrBlank() -> el.viewId
            else -> return
        }
        val actionKey = normalizeActionKey(rawName)
        if (actionKey.length < 2) return

        saveControl(
            packageName = snapshot.packageName,
            appLabel = snapshot.appLabel,
            action = actionKey,
            label = if (el.label.length <= 60) el.label else "",
            viewId = el.viewId.orEmpty(),
            normX = (el.centerX / snapshot.width.toFloat()).coerceIn(0f, 1f),
            normY = (el.centerY / snapshot.height.toFloat()).coerceIn(0f, 1f)
        )
    }

    @Synchronized
    fun findControl(packageOrLabel: String, action: String): Pair<LearnedAppLayout, LearnedControl>? {
        val all = loadAll()
        val targetAction = normalizeActionKey(action)
        val layout = findLayout(all, packageOrLabel) ?: return null
        val exact = layout.controls[targetAction]
        if (exact != null) return layout to exact
        val fuzzy = layout.controls.entries.firstOrNull { (k, v) ->
            k.contains(targetAction) || targetAction.contains(k) ||
                v.label.equals(action, ignoreCase = true) ||
                v.label.contains(action, ignoreCase = true)
        }?.value
        return fuzzy?.let { layout to it }
    }

    @Synchronized
    fun recordResult(packageName: String, action: String, success: Boolean) {
        val all = loadAll()
        val layout = all[packageName] ?: return
        val key = normalizeActionKey(action)
        val cur = layout.controls[key] ?: return
        if (success) {
            layout.controls[key] = cur.copy(
                hits = cur.hits + 1,
                fails = 0,
                lastUsed = System.currentTimeMillis()
            )
        } else {
            val newFails = cur.fails + 1
            if (newFails >= 3) {
                layout.controls.remove(key)
            } else {
                layout.controls[key] = cur.copy(fails = newFails)
            }
        }
        saveAll(all)
    }

    @Synchronized
    fun forgetControl(packageOrLabel: String, action: String): Boolean {
        val all = loadAll()
        val layout = findLayout(all, packageOrLabel) ?: return false
        val key = normalizeActionKey(action)
        val removed = layout.controls.remove(key) != null
        if (removed) {
            if (layout.controls.isEmpty()) all.remove(layout.packageName)
            saveAll(all)
        }
        return removed
    }

    @Synchronized
    fun formatForAppPrompt(packageName: String): String {
        val all = loadAll()
        val layout = all[packageName] ?: return ""
        if (layout.controls.isEmpty()) return ""
        val lines = layout.controls.values
            .filterNot { dynamicLabelRegex.containsMatchIn(it.label.trim()) }
            .sortedWith(compareByDescending<LearnedControl> { it.hits }.thenByDescending { it.lastUsed })
            .take(10)
            .joinToString("\n") { it.toCompactLine() }
        if (lines.isBlank()) return ""
        return "Learned controls for ${layout.appLabel} (${layout.packageName}):\n$lines"
    }

    @Synchronized
    fun formatSummary(appFilter: String = ""): String {
        val all = loadAll()
        if (all.isEmpty()) return "(No app layouts learned yet.)"
        val targets = if (appFilter.isBlank()) {
            all.values.sortedByDescending { it.lastUpdated }.take(12)
        } else {
            listOfNotNull(findLayout(all, appFilter))
        }
        if (targets.isEmpty()) return "No learned layout found for \"$appFilter\"."
        return targets.joinToString("\n\n") { layout ->
            val rows = layout.controls.values
                .sortedByDescending { it.hits }
                .take(12)
                .joinToString("\n") { it.toCompactLine() }
            "${layout.appLabel} (${layout.packageName}) — ${layout.controls.size} controls:\n$rows"
        }
    }

    @Synchronized
    fun getStats(): Pair<Int, Int> {
        val all = loadAll()
        val apps = all.size
        val controls = all.values.sumOf { it.controls.size }
        return apps to controls
    }

    @Synchronized
    fun getAllSnapshot(): Map<String, LearnedAppLayout> = loadAll()

    @Synchronized
    fun mergeAll(incoming: Map<String, LearnedAppLayout>): Int {
        val current = loadAll()
        var merged = 0
        for ((pkg, layout) in incoming) {
            val target = current[pkg] ?: LearnedAppLayout(pkg, layout.appLabel)
            for ((k, ctrl) in layout.controls) {
                val prev = target.controls[k]
                if (prev == null || ctrl.hits >= prev.hits) {
                    target.controls[k] = ctrl
                }
            }
            current[pkg] = target
            merged++
        }
        saveAll(current)
        return merged
    }

    @Synchronized
    fun clearAll() {
        prefs.edit().remove(KEY_LAYOUTS).remove(KEY_FLOWS).remove(KEY_ALIASES).apply()
    }

    // --- Spoken App Aliases (e.g. "d-tech music" -> com.dtech.ourmusic, "chess" -> com.chess) ---

    @Synchronized
    private fun loadAliases(): MutableMap<String, String> {
        val raw = prefs.getString(KEY_ALIASES, "{}") ?: "{}"
        return try {
            val type = object : TypeToken<MutableMap<String, String>>() {}.type
            gson.fromJson(raw, type) ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    @Synchronized
    fun saveAlias(alias: String, packageName: String): Boolean {
        val k = normalizeActionKey(alias)
        val pkg = packageName.trim()
        if (k.length < 2 || !pkg.contains(".")) return false
        val all = loadAliases()
        all[k] = pkg
        prefs.edit().putString(KEY_ALIASES, gson.toJson(all)).apply()
        return true
    }

    @Synchronized
    fun resolveAlias(query: String): String? {
        val k = normalizeActionKey(query)
        if (k.isEmpty()) return null
        val all = loadAliases()
        return all[k]
    }

    @Synchronized
    fun getAllAliasesSnapshot(): Map<String, String> = loadAliases()

    @Synchronized
    fun mergeAliases(incoming: Map<String, String>) {
        val all = loadAliases()
        for ((k, v) in incoming) {
            if (k.isNotBlank() && v.contains(".")) all[normalizeActionKey(k)] = v.trim()
        }
        prefs.edit().putString(KEY_ALIASES, gson.toJson(all)).apply()
    }

    @Synchronized
    fun formatAliasesList(): String {
        val all = loadAliases()
        if (all.isEmpty()) return "(No app aliases saved yet.)"
        return all.entries.joinToString("\n") { (k, v) -> "- $k -> $v" }
    }

    // --- Multi-step Flow Macros (replays verified sequences locally with 0 LLM tokens!) ---

    @Synchronized
    private fun loadFlows(): MutableMap<String, LearnedFlow> {
        val raw = prefs.getString(KEY_FLOWS, "{}") ?: "{}"
        return try {
            val type = object : TypeToken<MutableMap<String, LearnedFlow>>() {}.type
            gson.fromJson(raw, type) ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    @Synchronized
    private fun saveFlows(map: Map<String, LearnedFlow>) {
        prefs.edit().putString(KEY_FLOWS, gson.toJson(map)).apply()
    }

    @Synchronized
    fun saveFlow(name: String, appLabel: String, stepsJson: String): Pair<Boolean, String> {
        val key = normalizeActionKey(name)
        if (key.isEmpty()) return false to "Flow name is empty."
        return try {
            val arr = com.google.gson.JsonParser.parseString(stepsJson).asJsonArray
            val steps = mutableListOf<FlowStep>()
            for (el in arr) {
                val obj = el.asJsonObject
                val tool = obj.get("tool")?.asString ?: obj.get("name")?.asString ?: continue
                val args = if (obj.has("args") && obj.get("args").isJsonObject) {
                    obj.getAsJsonObject("args").toString()
                } else "{}"
                steps.add(FlowStep(tool, args))
            }
            if (steps.isEmpty()) return false to "No valid steps found in steps_json."
            val all = loadFlows()
            all[key] = LearnedFlow(key, appLabel.ifBlank { "App" }, steps)
            saveFlows(all)
            true to "Saved flow macro '$key' (${steps.size} steps)."
        } catch (e: Exception) {
            false to "Invalid steps_json: ${e.message}"
        }
    }

    @Synchronized
    fun findFlow(name: String): LearnedFlow? {
        val key = normalizeActionKey(name)
        val all = loadFlows()
        return all[key] ?: all.values.firstOrNull { it.name.contains(key) || key.contains(it.name) }
    }

    @Synchronized
    fun incrementFlowUse(name: String) {
        val key = normalizeActionKey(name)
        val all = loadFlows()
        val f = all[key] ?: return
        all[key] = f.copy(uses = f.uses + 1)
        saveFlows(all)
    }

    @Synchronized
    fun getAllFlowsSnapshot(): Map<String, LearnedFlow> = loadFlows()

    @Synchronized
    fun mergeFlows(incoming: Map<String, LearnedFlow>): Int {
        val all = loadFlows()
        for ((k, v) in incoming) {
            if (!all.containsKey(k) || v.uses >= (all[k]?.uses ?: 0)) all[k] = v
        }
        saveFlows(all)
        return incoming.size
    }

    @Synchronized
    fun formatFlowsList(): String {
        val all = loadFlows()
        if (all.isEmpty()) return "(No saved flow macros yet.)"
        return all.values.joinToString("\n") { f ->
            "- ${f.name} [${f.appLabel}] (${f.steps.size} steps, used ${f.uses}x)"
        }
    }

    private fun findLayout(
        all: Map<String, LearnedAppLayout>,
        packageOrLabel: String
    ): LearnedAppLayout? {
        val q = packageOrLabel.trim()
        if (q.isEmpty()) return null
        return all[q] ?: all.values.firstOrNull {
            it.appLabel.equals(q, ignoreCase = true) ||
                it.packageName.contains(q, ignoreCase = true) ||
                it.appLabel.contains(q, ignoreCase = true)
        }
    }

    private fun normalizeActionKey(raw: String): String =
        raw.trim().lowercase()
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(40)

    companion object {
        private const val PREFS_NAME = "jarvis_app_layouts"
        private const val KEY_LAYOUTS = "layouts_json"
        private const val KEY_FLOWS = "flows_json"
        private const val KEY_ALIASES = "aliases_json"
    }
}
