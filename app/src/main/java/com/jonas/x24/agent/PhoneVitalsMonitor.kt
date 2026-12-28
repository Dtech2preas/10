package com.jonas.x24.agent

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import java.util.Locale

data class PhoneVitals(
    val batteryPercent: Int,
    val isCharging: Boolean,
    val tempCelsius: Float,
    val voltageMv: Int,
    val healthLabel: String,
    val freeStorageGb: Float,
    val totalStorageGb: Float,
    val availRamGb: Float,
    val totalRamGb: Float
)

/**
 * Zero-token real-time phone health & thermal awareness.
 * Reads battery temperature, charge state, storage headroom, and RAM pressure
 * with smart cooldowns so Jarvis warns you when it matters without nagging.
 */
object PhoneVitalsMonitor {

    private const val PREFS = "jarvis_vitals_prefs"
    private const val KEY_LAST_HEAT = "last_heat_alert"
    private const val KEY_LAST_CRITICAL_HEAT = "last_crit_heat_alert"
    private const val KEY_LAST_FULL = "last_full_alert"
    private const val KEY_LAST_LOW = "last_low_alert"
    private const val KEY_LAST_STORAGE = "last_storage_alert"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(context: Context): PhoneVitals {
        val battIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
        val pct = if (level >= 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else -1
        val status = battIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val rawTemp = battIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempC = rawTemp / 10f
        val voltage = battIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val healthInt = battIntent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        val healthLabel = when (healthInt) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheating"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over-voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            else -> "normal"
        }

        val (freeGb, totalGb) = try {
            val sf = StatFs(Environment.getDataDirectory().path)
            val free = (sf.availableBlocksLong * sf.blockSizeLong) / (1024f * 1024f * 1024f)
            val total = (sf.blockCountLong * sf.blockSizeLong) / (1024f * 1024f * 1024f)
            free to total
        } catch (_: Exception) {
            -1f to -1f
        }

        val (availRam, totalRam) = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            (mi.availMem / (1024f * 1024f * 1024f)) to (mi.totalMem / (1024f * 1024f * 1024f))
        } catch (_: Exception) {
            -1f to -1f
        }

        return PhoneVitals(pct, charging, tempC, voltage, healthLabel, freeGb, totalGb, availRam, totalRam)
    }

    fun isThermalUrgent(context: Context): Boolean {
        val v = read(context)
        return v.tempCelsius >= 43.0f || (v.batteryPercent in 1..10 && !v.isCharging)
    }

    /**
     * Checks whether any vitals alert should fire right now (respects cooldowns).
     * Returns pair(alertMessage, isUrgent).
     */
    fun checkAlert(context: Context): Pair<String, Boolean>? {
        val v = read(context)
        val p = prefs(context)
        val now = System.currentTimeMillis()

        // 1. Critical overheating (>= 44C) — urgent, ignores quiet mode
        if (v.tempCelsius >= 44.0f && (now - p.getLong(KEY_LAST_CRITICAL_HEAT, 0L)) > 10 * 60_000L) {
            p.edit().putLong(KEY_LAST_CRITICAL_HEAT, now).putLong(KEY_LAST_HEAT, now).apply()
            return String.format(Locale.US, "Warning — your phone is very hot at %.1f°C. Unplug it and let it cool down right away.", v.tempCelsius) to true
        }

        // 2. Running hot (>= 40C)
        if (v.tempCelsius >= 40.0f && (now - p.getLong(KEY_LAST_HEAT, 0L)) > 15 * 60_000L) {
            p.edit().putLong(KEY_LAST_HEAT, now).apply()
            val tip = if (v.isCharging) "Probably worth unplugging for a bit." else "Might want to give it a quick breather."
            return String.format(Locale.US, "Heads up — your phone's running warm at %.1f°C. %s", v.tempCelsius, tip) to false
        }

        // 3. Low battery
        if (v.batteryPercent in 1..15 && !v.isCharging && (now - p.getLong(KEY_LAST_LOW, 0L)) > 40 * 60_000L) {
            p.edit().putLong(KEY_LAST_LOW, now).apply()
            return "Battery's down to ${v.batteryPercent}%. Better plug in soon or say 'battery saver'." to (v.batteryPercent <= 8)
        }

        // 4. Fully charged (100% + charging)
        if (v.batteryPercent == 100 && v.isCharging && (now - p.getLong(KEY_LAST_FULL, 0L)) > 60 * 60_000L) {
            p.edit().putLong(KEY_LAST_FULL, now).apply()
            return "You're at 100% charged — good time to unplug to keep the battery healthy." to false
        }

        // 5. Low storage (< 1.5 GB)
        if (v.freeStorageGb in 0.01f..1.5f && (now - p.getLong(KEY_LAST_STORAGE, 0L)) > 6 * 3600_000L) {
            p.edit().putLong(KEY_LAST_STORAGE, now).apply()
            return String.format(Locale.US, "Storage is getting tight — only %.1f GB free.", v.freeStorageGb) to false
        }

        return null
    }

    fun formatSummary(context: Context): String {
        val v = read(context)
        val battPart = if (v.batteryPercent >= 0) "${v.batteryPercent}%${if (v.isCharging) " (charging)" else ""}" else "unknown"
        val tempPart = if (v.tempCelsius > 0f) String.format(Locale.US, "%.1f°C", v.tempCelsius) else "n/a"
        val storPart = if (v.freeStorageGb >= 0f) String.format(Locale.US, "%.1f/%.1f GB free", v.freeStorageGb, v.totalStorageGb) else "n/a"
        val ramPart = if (v.availRamGb >= 0f) String.format(Locale.US, "%.1f/%.1f GB free", v.availRamGb, v.totalRamGb) else "n/a"
        return "Battery $battPart, temp $tempPart (${v.healthLabel}), storage $storPart, RAM $ramPart."
    }
}
