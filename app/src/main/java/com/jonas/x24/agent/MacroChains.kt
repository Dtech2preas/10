package com.jonas.x24.agent

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

data class VoiceMacro(
    val name: String,
    val description: String,
    val steps: List<String> // list of Jarvis commands / quick triggers executed in order
)

/**
 * #19 Voice Macro Chains — chain multiple Jarvis actions into one phrase!
 * Built-ins:
 *  - "morning dev" -> open jarvis + phone vitals + play chill mix
 *  - "end of day"  -> expenses today + habit status + backup brain + night mode
 *  - "deep work"   -> focus 60 + dnd on + play chill mix
 */
object MacroChains {

    private const val PREFS = "jarvis_macros"
    private const val KEY_LIST = "custom_macros_json"
    private val gson = Gson()

    private val defaults = listOf(
        VoiceMacro(
            name = "morning dev",
            description = "Open Jarvis agy session, report vitals & briefing, play chill mix",
            steps = listOf("run j", "phone vitals", "play my chill mix")
        ),
        VoiceMacro(
            name = "end of day",
            description = "Expense summary, habit streaks, backup brain, and night mode",
            steps = listOf("how much did i spend today", "streak status", "night mode")
        ),
        VoiceMacro(
            name = "deep work",
            description = "Focus 60m, DND on, volume 40%, play focus mix",
            steps = listOf("focus for 60 minutes", "volume 40", "play my focus mix")
        )
    )

    fun loadAll(context: Context): List<VoiceMacro> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LIST, "[]") ?: "[]"
        val custom: List<VoiceMacro> = try {
            val t = object : TypeToken<List<VoiceMacro>>() {}.type
            gson.fromJson(raw, t) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        val names = custom.map { it.name.lowercase() }.toSet()
        return defaults.filterNot { it.name.lowercase() in names } + custom
    }

    fun find(context: Context, query: String): VoiceMacro? {
        val q = query.trim().lowercase().replace(Regex("[.!?]+"), "")
        return loadAll(context).firstOrNull { it.name.lowercase() == q }
    }

    fun save(context: Context, name: String, description: String, steps: List<String>): Pair<Boolean, String> {
        val cleanName = name.trim().lowercase()
        val cleanSteps = steps.map { it.trim() }.filter { it.isNotBlank() }
        if (cleanName.isEmpty() || cleanSteps.isEmpty()) return false to "Need macro name and at least 1 step."
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_LIST, "[]") ?: "[]"
        val custom: MutableList<VoiceMacro> = try {
            val t = object : TypeToken<MutableList<VoiceMacro>>() {}.type
            gson.fromJson(raw, t) ?: mutableListOf()
        } catch (_: Exception) {
            mutableListOf()
        }
        custom.removeAll { it.name.equals(cleanName, true) }
        custom.add(VoiceMacro(cleanName, description.ifBlank { cleanSteps.joinToString(" -> ") }, cleanSteps))
        prefs.edit().putString(KEY_LIST, gson.toJson(custom)).apply()
        return true to "Saved macro '$cleanName' (${cleanSteps.size} steps)."
    }

    fun formatList(context: Context): String =
        loadAll(context).joinToString("\n") { m -> "• \"${m.name}\": ${m.steps.joinToString(" → ")}" }
}
