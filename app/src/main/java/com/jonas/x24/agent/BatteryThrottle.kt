package com.jonas.x24.agent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.jonas.x24.services.x24AccessibilityService

/**
 * #14 Battery & Thermal Auto-Throttling.
 * When battery < 20% (not charging) OR battery temp >= 40.0°C:
 *  - Switches Real-Time screen watch OFF automatically
 *  - Slows webpage watchers from 15m -> 45m
 *  - Pauses Chatty Co-Pilot LLM comments
 */
object BatteryThrottle {

    private const val PREFS = "jarvis_battery_throttle"
    private const val KEY_LAST_ALERT = "last_throttle_alert_ms"
    private const val ALERT_COOLDOWN_MS = 30 * 60_000L

    data class State(val pct: Int, val tempC: Float, val charging: Boolean, val throttled: Boolean, val reason: String)

    fun readState(context: Context): State {
        val intent = try {
            context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        }
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val tempC = (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val lowBatt = pct in 0..19 && !charging
        val hot = tempC >= 40.0f
        val throttled = lowBatt || hot
        val reason = when {
            hot -> String.format(java.util.Locale.US, "phone temp %.1f°C", tempC)
            lowBatt -> "battery at $pct%"
            else -> ""
        }
        return State(pct, tempC, charging, throttled, reason)
    }

    fun isThrottled(context: Context): Boolean = readState(context).throttled

    fun getWebWatchIntervalMs(context: Context): Long =
        if (isThrottled(context)) 45 * 60_000L else 15 * 60_000L

    /** Called periodically from the 24/7 heartbeat. Returns a one-time alert string when throttling kicks in. */
    fun maybeApplyThrottle(context: Context): String? {
        val st = readState(context)
        if (!st.throttled) return null

        val mem = LocalMemoryStore(context)
        val cfg = mem.loadConfig()
        var changed = false
        if (cfg.realtimeMode) {
            mem.saveConfig(cfg.copy(realtimeMode = false))
            x24AccessibilityService.setRealtimeMode(false)
            changed = true
            DiagnosticLog.log("THROTTLE", "Auto-disabled Real-Time mode (${st.reason})")
        }

        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_ALERT, 0L)
        if (changed || (now - last) >= ALERT_COOLDOWN_MS) {
            prefs.edit().putLong(KEY_LAST_ALERT, now).apply()
            return "Throttling background watches (${st.reason}) — Real-Time off and web checks slowed to save power."
        }
        return null
    }
}
