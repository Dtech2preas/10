package com.jonas.x24.agent

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken

data class RoutineStep(
    val tool: String,
    val argsJson: String = "{}"
)

data class RoutineScene(
    val name: String,
    val description: String,
    val steps: List<RoutineStep>
)

/**
 * Local zero-token named routines ("scenes") such as study_mode or night_mode.
 */
class RoutinesManager(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val gson = Gson()

    private fun ensureDefaults(map: MutableMap<String, RoutineScene>) {
        if (map.isNotEmpty()) return
        map["study_mode"] = RoutineScene(
            name = "study_mode",
            description = "DND on, brightness 40%, open Termux",
            steps = listOf(
                RoutineStep("toggle_dnd", """{"on":true}"""),
                RoutineStep("set_brightness", """{"percent":40}"""),
                RoutineStep("open_termux", "{}")
            )
        )
        map["night_mode"] = RoutineScene(
            name = "night_mode",
            description = "DND on, brightness 15%, media volume 20%",
            steps = listOf(
                RoutineStep("toggle_dnd", """{"on":true}"""),
                RoutineStep("set_brightness", """{"percent":15}"""),
                RoutineStep("set_volume", """{"percent":20}""")
            )
        )
        map["morning_reset"] = RoutineScene(
            name = "morning_reset",
            description = "DND off, brightness 70%, device status & notifications",
            steps = listOf(
                RoutineStep("toggle_dnd", """{"on":false}"""),
                RoutineStep("set_brightness", """{"percent":70}"""),
                RoutineStep("get_device_status", "{}"),
                RoutineStep("read_notifications", "{}")
            )
        )
        saveAll(map)
    }

    @Synchronized
    fun loadAll(): MutableMap<String, RoutineScene> {
        val raw = prefs.getString(KEY_ROUTINES, null)
        val map: MutableMap<String, RoutineScene> = if (raw.isNullOrBlank()) {
            mutableMapOf()
        } else {
            try {
                val type = object : TypeToken<MutableMap<String, RoutineScene>>() {}.type
                gson.fromJson(raw, type) ?: mutableMapOf()
            } catch (_: Exception) {
                mutableMapOf()
            }
        }
        ensureDefaults(map)
        return map
    }

    @Synchronized
    fun saveAll(map: Map<String, RoutineScene>) {
        prefs.edit().putString(KEY_ROUTINES, gson.toJson(map)).apply()
    }

    @Synchronized
    fun saveRoutine(name: String, description: String, stepsJson: String): Pair<Boolean, String> {
        val key = normalizeName(name)
        if (key.isEmpty()) return false to "Routine name is empty."
        return try {
            val arr = JsonParser.parseString(stepsJson).asJsonArray
            val steps = mutableListOf<RoutineStep>()
            for (el in arr) {
                val obj = el.asJsonObject
                val tool = obj.get("tool")?.asString ?: obj.get("name")?.asString ?: continue
                val args = if (obj.has("args") && obj.get("args").isJsonObject) {
                    obj.getAsJsonObject("args").toString()
                } else "{}"
                steps.add(RoutineStep(tool, args))
            }
            if (steps.isEmpty()) return false to "No valid steps found in steps_json."
            val all = loadAll()
            all[key] = RoutineScene(key, description.ifBlank { "${steps.size} steps" }, steps)
            saveAll(all)
            true to "Saved routine '$key' (${steps.size} steps)."
        } catch (e: Exception) {
            false to "Invalid steps_json: ${e.message}"
        }
    }

    @Synchronized
    fun findRoutine(name: String): RoutineScene? {
        val key = normalizeName(name)
        val all = loadAll()
        return all[key] ?: all.values.firstOrNull { it.name.contains(key) || key.contains(it.name) }
    }

    @Synchronized
    fun formatList(): String {
        val all = loadAll()
        return all.values.joinToString("\n") { r ->
            "- ${r.name}: ${r.description} (${r.steps.size} steps)"
        }
    }

    fun stepToToolCall(step: RoutineStep, idx: Int): ToolCall {
        val obj = try {
            JsonParser.parseString(step.argsJson).asJsonObject
        } catch (_: Exception) {
            JsonObject()
        }
        return ToolCall("routine_${System.currentTimeMillis()}_$idx", step.tool, obj)
    }

    private fun normalizeName(raw: String): String =
        raw.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')

    companion object {
        private const val PREFS = "jarvis_routines"
        private const val KEY_ROUTINES = "routines_json"
    }
}
