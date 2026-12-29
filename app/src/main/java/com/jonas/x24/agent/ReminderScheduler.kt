package com.jonas.x24.agent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

data class ScheduledReminder(
    val id: String,
    val message: String,
    val triggerAtMs: Long
)

/**
 * Real AlarmManager-backed local reminders that fire even if Jarvis is closed,
 * posting a notification and announcing aloud when enabled.
 */
object ReminderScheduler {

    private const val PREFS = "jarvis_reminders"
    private const val KEY_LIST = "reminders_json"
    private val gson = Gson()

    fun scheduleInMinutes(context: Context, minutes: Int, message: String): Pair<Boolean, String> {
        val mins = minutes.coerceAtLeast(1)
        val triggerAt = System.currentTimeMillis() + mins * 60_000L
        return scheduleAt(context, triggerAt, message)
    }

    fun scheduleAtTime(context: Context, hhmm: String, message: String): Pair<Boolean, String> {
        val parts = hhmm.trim().split(":")
        if (parts.size != 2) return false to "Invalid time format; use HH:MM (24-hour)."
        val hour = parts[0].toIntOrNull()?.coerceIn(0, 23) ?: return false to "Invalid hour."
        val min = parts[1].toIntOrNull()?.coerceIn(0, 59) ?: return false to "Invalid minute."
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, min)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return scheduleAt(context, cal.timeInMillis, message)
    }

    fun scheduleAt(context: Context, triggerAtMs: Long, message: String): Pair<Boolean, String> {
        val clean = message.trim()
        if (clean.isEmpty()) return false to "Reminder message is empty."
        val id = UUID.randomUUID().toString().take(8)
        val reminder = ScheduledReminder(id, clean, triggerAtMs)

        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            putExtra(ReminderReceiver.EXTRA_ID, id)
            putExtra(ReminderReceiver.EXTRA_MESSAGE, clean)
        }
        val pi = PendingIntent.getBroadcast(
            context, id.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        } catch (_: SecurityException) {
            am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        }

        val list = loadAll(context).toMutableList()
        list.add(reminder)
        saveAll(context, list)

        val whenStr = SimpleDateFormat("EEE h:mm a", Locale.getDefault()).format(Date(triggerAtMs))
        DiagnosticLog.log("MEM", "Scheduled reminder [$id] for $whenStr: $clean")
        return true to "Reminder [$id] set for $whenStr: \"$clean\""
    }

    fun cancel(context: Context, id: String): Pair<Boolean, String> {
        val list = loadAll(context).toMutableList()
        val removed = list.removeAll { it.id == id.trim() }
        if (!removed) return false to "Reminder '$id' not found."
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, ReminderReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            context, id.trim().hashCode(), intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) am.cancel(pi)
        saveAll(context, list)
        return true to "Cancelled reminder [$id]."
    }

    fun removeFired(context: Context, id: String) {
        val list = loadAll(context).filterNot { it.id == id }
        saveAll(context, list)
    }

    /** #13 Re-registers every upcoming reminder after reboot or app upgrade. */
    fun rescheduleAll(context: Context): Int {
        val now = System.currentTimeMillis()
        val upcoming = loadAll(context).filter { it.triggerAtMs > now + 5_000L }
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        var count = 0
        for (r in upcoming) {
            val intent = Intent(context, ReminderReceiver::class.java).apply {
                putExtra(ReminderReceiver.EXTRA_ID, r.id)
                putExtra(ReminderReceiver.EXTRA_MESSAGE, r.message)
            }
            val pi = PendingIntent.getBroadcast(
                context, r.id.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.triggerAtMs, pi)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.triggerAtMs, pi)
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, r.triggerAtMs, pi)
                }
                count++
            } catch (_: Exception) {
            }
        }
        saveAll(context, upcoming)
        return count
    }

    fun listFormatted(context: Context): String {
        val now = System.currentTimeMillis()
        val active = loadAll(context).filter { it.triggerAtMs >= now - 60_000L }.sortedBy { it.triggerAtMs }
        if (active.isEmpty()) return "No upcoming reminders."
        val fmt = SimpleDateFormat("EEE MMM d, h:mm a", Locale.getDefault())
        return active.joinToString("\n") { r ->
            "- [${r.id}] ${fmt.format(Date(r.triggerAtMs))}: ${r.message}"
        }
    }

    private fun loadAll(context: Context): List<ScheduledReminder> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LIST, "[]") ?: "[]"
        return try {
            val type = object : TypeToken<List<ScheduledReminder>>() {}.type
            gson.fromJson(raw, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveAll(context: Context, list: List<ScheduledReminder>) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LIST, gson.toJson(list)).apply()
    }
}
