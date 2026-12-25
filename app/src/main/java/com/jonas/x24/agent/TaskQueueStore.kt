package com.jonas.x24.agent

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

data class QueuedTask(
    val id: String,
    val prompt: String,
    val condition: String, // "wifi" | "charging" | "battery_above" | "battery_below" | "time"
    val threshold: Int = 50,
    val triggerAtMs: Long = 0L,
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Lightweight persistent deferred task queue stored locally on device.
 * Evaluated cleanly when conditions match ("when I get Wi-Fi / battery > 50%, run X").
 */
object TaskQueueStore {

    private const val PREFS = "jarvis_task_queue"
    private const val KEY_ITEMS = "items_json"
    private val gson = Gson()

    @Synchronized
    fun loadAll(context: Context): MutableList<QueuedTask> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, "[]") ?: "[]"
        return try {
            val type = object : TypeToken<MutableList<QueuedTask>>() {}.type
            gson.fromJson(raw, type) ?: mutableListOf()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    private fun saveAll(context: Context, list: List<QueuedTask>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ITEMS, gson.toJson(list)).apply()
    }

    @Synchronized
    fun enqueue(
        context: Context,
        prompt: String,
        condition: String,
        threshold: Int = 50,
        delayMinutes: Int = 0
    ): Pair<Boolean, String> {
        val cleanPrompt = prompt.trim()
        val cond = condition.trim().lowercase()
        if (cleanPrompt.isEmpty()) return false to "Task prompt is empty."
        if (cond !in setOf("wifi", "charging", "battery_above", "battery_below", "time")) {
            return false to "Condition must be one of: wifi, charging, battery_above, battery_below, time."
        }
        val list = loadAll(context)
        val task = QueuedTask(
            id = UUID.randomUUID().toString().take(8),
            prompt = cleanPrompt,
            condition = cond,
            threshold = threshold.coerceIn(1, 100),
            triggerAtMs = if (cond == "time" && delayMinutes > 0) System.currentTimeMillis() + delayMinutes * 60_000L else 0L
        )
        list.add(task)
        saveAll(context, list)
        DiagnosticLog.log("QUEUE", "Enqueued [${task.id}] cond=${task.condition}($threshold): ${cleanPrompt.take(80)}")
        return true to "Queued task [${task.id}] (when ${formatCondition(task)}): $cleanPrompt"
    }

    @Synchronized
    fun cancel(context: Context, id: String): Pair<Boolean, String> {
        val list = loadAll(context)
        val removed = list.removeAll { it.id.equals(id.trim(), ignoreCase = true) }
        if (removed) saveAll(context, list)
        return removed to if (removed) "Cancelled queued task '$id'." else "Queued task '$id' not found."
    }

    @Synchronized
    fun popReadyTasks(context: Context): List<QueuedTask> {
        val list = loadAll(context)
        if (list.isEmpty()) return emptyList()

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.isCharging == true
        val now = System.currentTimeMillis()

        val ready = mutableListOf<QueuedTask>()
        val remaining = mutableListOf<QueuedTask>()
        for (t in list) {
            val met = when (t.condition) {
                "wifi" -> onWifi
                "charging" -> charging
                "battery_above" -> battery >= 0 && battery >= t.threshold
                "battery_below" -> battery >= 0 && battery <= t.threshold
                "time" -> t.triggerAtMs > 0L && now >= t.triggerAtMs
                else -> false
            }
            if (met) ready.add(t) else remaining.add(t)
        }
        if (ready.isNotEmpty()) saveAll(context, remaining)
        return ready
    }

    fun formatList(context: Context): String {
        val list = loadAll(context)
        if (list.isEmpty()) return "(No deferred tasks queued.)"
        return list.joinToString("\n") { t ->
            "- [${t.id}] when ${formatCondition(t)}: ${t.prompt}"
        }
    }

    private fun formatCondition(t: QueuedTask): String = when (t.condition) {
        "wifi" -> "Wi-Fi connects"
        "charging" -> "charging"
        "battery_above" -> "battery >= ${t.threshold}%"
        "battery_below" -> "battery <= ${t.threshold}%"
        "time" -> {
            val mins = ((t.triggerAtMs - System.currentTimeMillis()) / 60_000L).coerceAtLeast(0L)
            "in ~${mins}m"
        }
        else -> t.condition
    }
}
