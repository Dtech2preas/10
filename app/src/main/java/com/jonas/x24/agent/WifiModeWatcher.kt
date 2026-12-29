package com.jonas.x24.agent

import android.content.Context
import android.net.wifi.WifiManager
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jonas.x24.commands.CommandManager

data class WifiRule(
    val ssid: String,
    val mode: String // "study" | "home" | "silent" | "normal"
)

/**
 * #27 Auto-Mute/Unmute by Wi-Fi SSID (campus/class -> study_mode DND + quiet vol; home -> normal vol).
 * Zero battery overhead — checked inside the existing 30s heartbeat & WorkManager tick!
 */
object WifiModeWatcher {

    private const val PREFS = "jarvis_wifi_rules"
    private const val KEY_RULES = "rules_json"
    private const val KEY_LAST_SSID = "last_applied_ssid"
    private val gson = Gson()

    fun getCurrentSsid(context: Context): String {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return ""
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo ?: return ""
            val raw = info.ssid.orEmpty().trim('"')
            if (raw == "<unknown ssid>" || raw == "0x") "" else raw
        } catch (_: Exception) {
            ""
        }
    }

    fun loadRules(context: Context): List<WifiRule> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_RULES, "[]") ?: "[]"
        return try {
            val t = object : TypeToken<List<WifiRule>>() {}.type
            gson.fromJson(raw, t) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveRule(context: Context, ssid: String, mode: String): String {
        val cleanSsid = ssid.trim().ifBlank { getCurrentSsid(context) }
        val cleanMode = mode.trim().lowercase().takeIf { it in setOf("study", "home", "silent", "normal") }
            ?: return "Mode must be study, home, silent, or normal."
        if (cleanSsid.isBlank()) return "Could not detect current Wi-Fi name (grant Location permission or pass SSID manually)."
        val list = loadRules(context).toMutableList()
        list.removeAll { it.ssid.equals(cleanSsid, true) }
        list.add(WifiRule(cleanSsid, cleanMode))
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RULES, gson.toJson(list)).apply()
        return "Saved Wi-Fi rule: '$cleanSsid' -> $cleanMode mode."
    }

    fun maybeApply(context: Context): String? {
        val rules = loadRules(context)
        if (rules.isEmpty()) return null
        val ssid = getCurrentSsid(context)
        if (ssid.isBlank()) return null
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (ssid.equals(prefs.getString(KEY_LAST_SSID, ""), true)) return null
        val match = rules.firstOrNull { ssid.contains(it.ssid, true) || it.ssid.equals(ssid, true) } ?: return null
        prefs.edit().putString(KEY_LAST_SSID, ssid).apply()

        val cmd = CommandManager(context)
        return when (match.mode) {
            "study", "silent" -> {
                cmd.toggleDnd(true)
                cmd.setVolume("PERCENT", 20)
                "Connected to $ssid — switched to ${match.mode} mode (DND on, volume 20%)."
            }
            "home", "normal" -> {
                cmd.toggleDnd(false)
                cmd.setVolume("PERCENT", 65)
                "Welcome back ($ssid) — normal volume restored, DND off."
            }
            else -> null
        }
    }

    fun formatList(context: Context): String {
        val list = loadRules(context)
        if (list.isEmpty()) return "No Wi-Fi auto-mode rules yet."
        return list.joinToString("\n") { "• \"${it.ssid}\" -> ${it.mode} mode" }
    }
}
