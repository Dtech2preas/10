package com.jonas.x24.agent

import android.content.Context
import android.media.AudioManager
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * #31 Per-App Voice & Personality Overrides.
 * Automatically shifts Jarvis's personality AND Azure SSML express-as style
 * based on active app or headphones connection:
 *  - Termux & Chess -> tactical
 *  - WhatsApp / Telegram / Instagram -> warm
 *  - Wired/Bluetooth headphones (commute/driving feel) -> short (when no app rule)
 */
object AppToneOverrides {

    private const val PREFS = "jarvis_app_tones"
    private const val KEY_MAP = "overrides_json"
    private val gson = Gson()

    private val defaultOverrides = mapOf(
        "com.termux" to "tactical",
        "com.chess" to "tactical",
        "com.whatsapp" to "warm",
        "org.telegram.messenger" to "warm",
        "com.instagram.android" to "warm"
    )

    fun getAll(context: Context): Map<String, String> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MAP, null)
        val custom: Map<String, String> = try {
            if (raw.isNullOrBlank()) emptyMap()
            else {
                val t = object : TypeToken<Map<String, String>>() {}.type
                gson.fromJson(raw, t) ?: emptyMap()
            }
        } catch (_: Exception) {
            emptyMap()
        }
        return defaultOverrides + custom
    }

    fun setOverride(context: Context, appOrPkg: String, tone: String): Pair<Boolean, String> {
        val cleanTone = tone.trim().lowercase()
        if (cleanTone !in setOf("witty", "warm", "tactical", "short", "friend", "default", "clear")) {
            return false to "Tone must be friend, witty, warm, tactical, short, or clear."
        }
        val key = resolveKey(appOrPkg)
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = getCustomMap(prefs).toMutableMap()
        if (cleanTone == "default" || cleanTone == "clear") {
            current.remove(key)
            prefs.edit().putString(KEY_MAP, gson.toJson(current)).apply()
            return true to "Cleared tone override for $key."
        }
        current[key] = cleanTone
        prefs.edit().putString(KEY_MAP, gson.toJson(current)).apply()
        return true to "Set tone for $key to $cleanTone."
    }

    private fun getCustomMap(prefs: android.content.SharedPreferences): Map<String, String> {
        val raw = prefs.getString(KEY_MAP, "{}") ?: "{}"
        return try {
            val t = object : TypeToken<Map<String, String>>() {}.type
            gson.fromJson(raw, t) ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun resolveKey(raw: String): String {
        val low = raw.trim().lowercase()
        return when {
            low.contains(".") -> low
            low.contains("termux") -> "com.termux"
            low.contains("chess") -> "com.chess"
            low.contains("whatsapp") -> "com.whatsapp"
            low.contains("telegram") -> "org.telegram.messenger"
            low.contains("instagram") -> "com.instagram.android"
            low.contains("music") -> "com.dtech.ourmusic"
            low.contains("chrome") -> "com.android.chrome"
            low.contains("youtube") -> "com.google.android.youtube"
            low.contains("headphone") || low.contains("earbud") || low.contains("driving") -> "headphones"
            else -> low
        }
    }

    fun resolveTone(context: Context, activePkg: String, fallbackTone: String): String {
        val map = getAll(context)
        if (activePkg.isNotBlank()) {
            map[activePkg.lowercase()]?.let { return it }
        }
        if (areHeadphonesOn(context)) {
            map["headphones"]?.let { return it }
            return "short"
        }
        return fallbackTone.lowercase().ifBlank { "witty" }
    }

    /** Maps personality tone -> Azure SSML mstts:express-as style name. */
    fun toAzureStyle(tone: String): String = when (tone.lowercase()) {
        "friend" -> "friendly"
        "witty" -> "cheerful"
        "warm" -> "friendly"
        "tactical" -> "newscast-formal"
        "short" -> "chat"
        else -> ""
    }

    private fun areHeadphonesOn(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                }
            } else {
                @Suppress("DEPRECATION")
                am.isWiredHeadsetOn || am.isBluetoothA2dpOn
            }
        } catch (_: Exception) {
            false
        }
    }

    fun formatList(context: Context): String {
        val map = getAll(context)
        return map.entries.joinToString("\n") { (k, v) -> "• $k -> $v" }
    }
}
