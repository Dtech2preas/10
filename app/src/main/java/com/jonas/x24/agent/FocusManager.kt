package com.jonas.x24.agent

import android.content.Context
import com.jonas.x24.commands.CommandManager
import com.jonas.x24.services.x24NotificationService

/**
 * Timed Focus Mode with DND, auto-texting non-VIP callers, and an automatic
 * catch-up summary when the focus block finishes.
 */
object FocusManager {

    private const val PREFS = "jarvis_focus_prefs"
    private const val KEY_ACTIVE = "focus_active"
    private const val KEY_LABEL = "focus_label"
    private const val KEY_START_MS = "focus_start_ms"
    private const val KEY_END_MS = "focus_end_ms"
    private const val KEY_START_NOTIF_COUNT = "focus_start_notifs"
    private const val KEY_AUTO_TEXT = "focus_auto_text"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isActive(context: Context): Boolean {
        val p = prefs(context)
        if (!p.getBoolean(KEY_ACTIVE, false)) return false
        return System.currentTimeMillis() < p.getLong(KEY_END_MS, 0L)
    }

    fun isAutoTextEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_TEXT, true)

    fun setAutoTextEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_TEXT, enabled).apply()
    }

    fun startFocus(context: Context, minutes: Int, label: String = "Focus"): String {
        val mins = minutes.coerceIn(5, 240)
        val now = System.currentTimeMillis()
        val end = now + mins * 60_000L
        val cfg = LocalMemoryStore(context).loadConfig()
        val curNotifs = try {
            x24NotificationService.instance?.getActiveEntries(cfg.ignoredNotifPackages)?.size ?: 0
        } catch (_: Exception) {
            0
        }
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE, true)
            .putString(KEY_LABEL, label.ifBlank { "Focus" })
            .putLong(KEY_START_MS, now)
            .putLong(KEY_END_MS, end)
            .putInt(KEY_START_NOTIF_COUNT, curNotifs)
            .apply()
        CommandManager(context).toggleDnd(true)
        DiagnosticLog.log("FOCUS", "Started '$label' for ${mins}m")
        return "Focus mode on for $mins minutes. DND is enabled and I'll give you a catch-up when it ends."
    }

    fun stopFocus(context: Context, commands: CommandManager = CommandManager(context)): String {
        val p = prefs(context)
        val wasActive = p.getBoolean(KEY_ACTIVE, false)
        if (!wasActive) return "Focus mode isn't active right now."
        val label = p.getString(KEY_LABEL, "Focus").orEmpty()
        val startMs = p.getLong(KEY_START_MS, 0L)
        val startNotifs = p.getInt(KEY_START_NOTIF_COUNT, 0)
        p.edit().putBoolean(KEY_ACTIVE, false).apply()
        commands.toggleDnd(false)

        val cfg = LocalMemoryStore(context).loadConfig()
        val nowNotifs = try {
            x24NotificationService.instance?.getActiveEntries(cfg.ignoredNotifPackages).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val missedDuring = CallAssistant.getMissedCallsSince(context, startMs)
        val newNotifs = (nowNotifs.size - startNotifs).coerceAtLeast(0)
        val parts = mutableListOf("$label finished — DND is off.")
        if (missedDuring.isNotEmpty()) {
            parts.add("Missed ${missedDuring.size} call${if (missedDuring.size == 1) "" else "s"} from ${missedDuring.joinToString(", ") { it.displayName }}.")
        }
        if (newNotifs > 0) {
            val senders = nowNotifs.map { it.title }.distinct().take(3).joinToString(", ")
            parts.add("$newNotifs new notification${if (newNotifs == 1) "" else "s"} (incl. $senders).")
        } else if (missedDuring.isEmpty()) {
            parts.add("All quiet while you focused.")
        }
        val summary = parts.joinToString(" ")
        DiagnosticLog.log("FOCUS", summary)
        return summary
    }

    fun checkFocusFinished(context: Context): String? {
        val p = prefs(context)
        if (!p.getBoolean(KEY_ACTIVE, false)) return null
        if (System.currentTimeMillis() >= p.getLong(KEY_END_MS, 0L)) {
            return stopFocus(context)
        }
        return null
    }

    fun getStatus(context: Context): String {
        val p = prefs(context)
        if (!isActive(context)) return "Focus mode is off."
        val leftMin = (((p.getLong(KEY_END_MS, 0L) - System.currentTimeMillis()) / 60_000L) + 1L).coerceAtLeast(1L)
        val label = p.getString(KEY_LABEL, "Focus").orEmpty()
        return "$label mode is on — about $leftMin minute${if (leftMin == 1L) "" else "s"} left."
    }
}
