package com.jonas.x24.agent

import android.content.Context
import android.os.BatteryManager
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.jonas.x24.commands.CommandManager
import com.jonas.x24.services.x24NotificationService
import java.util.Calendar

/**
 * Gives Jarvis initiative to greet the user warmly, notice battery/notifications,
 * and occasionally spark a conversation without being spammy.
 */
class ProactiveEngine(
    private val context: Context,
    private val memory: LocalMemoryStore,
    private val client: AgentClient,
    private val commands: CommandManager
) {
    @Volatile
    private var lastGreetingAt = 0L

    @Volatile
    private var lastLowBatteryNudgeAt = 0L

    @Volatile
    private var lastNotifNudgeAt = 0L

    suspend fun maybeGenerateGreeting(force: Boolean = false): String? {
        val cfg = memory.loadConfig()
        if (!force && !cfg.proactiveEnabled) return null

        val now = System.currentTimeMillis()
        // Avoid greeting more than once every 20 minutes unless forced
        if (!force && (now - lastGreetingAt) < 20 * 60 * 1000L) return null
        lastGreetingAt = now

        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val partOfDay = when (hour) {
            in 5..11 -> "morning"
            in 12..16 -> "afternoon"
            in 17..21 -> "evening"
            else -> "late night"
        }

        val battery = getBatteryPercent()
        val notifCount = try {
            x24NotificationService.instance?.getActiveEntries(cfg.ignoredNotifPackages)?.size ?: 0
        } catch (_: Exception) { 0 }

        val fallback = buildLocalGreeting(partOfDay, battery, notifCount)
        if (!cfg.isConfigured()) return fallback

        return try {
            val prompt = JsonArray().apply {
                add(JsonObject().apply {
                    addProperty(
                        "role",
                        "user"
                    )
                    addProperty(
                        "content",
                        "Start a brief, natural conversation with the user right now ($partOfDay, battery $battery%, $notifCount unread notifications). Keep it to 1-2 short casual sentences like a sharp friend/companion, maybe ask a helpful question. Do NOT call any tools."
                    )
                })
            }
            val resp = client.step(
                config = cfg,
                history = prompt,
                screenSummary = "(proactive greeting — no screen needed)",
                deviceSummary = commands.getDeviceStatusSummary(),
                memoryNotes = memory.formatMemoryForPrompt(),
                appLayoutMemory = "",
                screenshotBase64 = null
            )
            resp.reply.takeIf { it.isNotBlank() && it.length <= 220 } ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    /**
     * Lightweight, zero-API-cost check-in run by the floating bubble timer.
     * Returns a short message only when something genuinely interesting happens.
     */
    fun checkBackgroundNudge(): String? {
        val cfg = memory.loadConfig()
        if (!cfg.proactiveEnabled) return null
        val now = System.currentTimeMillis()
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.isCharging ?: false

        // Low battery heads-up (once per 45 min)
        if (pct in 1..15 && !charging && (now - lastLowBatteryNudgeAt) > 45 * 60 * 1000L) {
            lastLowBatteryNudgeAt = now
            return "Heads up — battery's at $pct%. Want me to dim the screen or plug in soon?"
        }

        // Unread notification check-in (once per 35 min, only if idle > 10 min)
        val idleMs = now - JarvisSession.lastInteractionAt
        val unread = try {
            x24NotificationService.instance?.getActiveEntries(cfg.ignoredNotifPackages)?.size ?: 0
        } catch (_: Exception) { 0 }
        if (unread >= 3 && idleMs > 10 * 60 * 1000L && (now - lastNotifNudgeAt) > 35 * 60 * 1000L) {
            lastNotifNudgeAt = now
            return "You've got $unread notifications waiting — tap me if you want the quick rundown."
        }

        return null
    }

    private fun getBatteryPercent(): Int {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        return bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    }

    private fun buildLocalGreeting(partOfDay: String, battery: Int, notifCount: Int): String {
        val lead = when (partOfDay) {
            "morning" -> "Morning! Ready when you are."
            "afternoon" -> "Hey — how's your afternoon going?"
            "evening" -> "Good evening! What are we tackling tonight?"
            else -> "Still up? I'm here if you need anything."
        }
        val extra = when {
            notifCount > 0 -> " You have $notifCount unread notification${if (notifCount == 1) "" else "s"}."
            battery in 1..20 -> " Also, battery's at $battery%."
            else -> ""
        }
        return "$lead$extra"
    }
}
