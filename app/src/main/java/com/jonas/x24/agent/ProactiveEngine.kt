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
        // Instant $0 local greeting on app open (avoids 2-5s startup LLM latency!)
        if (!force) return fallback
        if (!cfg.isConfigured()) return fallback

        return try {
            val brainNote = try {
                BrainStore.get(context).buildContextForTurn("", "greeting")
            } catch (_: Exception) {
                ""
            }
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
                memoryNotes = listOf(memory.formatMemoryForPrompt(), brainNote).filter { it.isNotBlank() }.joinToString("\n\n"),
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
     * Combines PhoneVitalsMonitor (thermal/charge/storage), Unfinished Loops, and notifications.
     */
    fun checkBackgroundNudge(): String? {
        val cfg = memory.loadConfig()
        if (!cfg.proactiveEnabled) return null
        val now = System.currentTimeMillis()

        // 1. Phone Vitals & Thermal Awareness (urgent alerts bypass quiet mode!)
        PhoneVitalsMonitor.checkAlert(context)?.let { (msg, urgent) ->
            if (urgent || (!CompanionEngine.isQuietTime(context) && !CompanionEngine.isMusicPlayingLoud(context))) {
                return msg
            }
        }

        if (CompanionEngine.isQuietTime(context) || CompanionEngine.isMusicPlayingLoud(context)) return null

        // 2. Unfinished quick-note loop check-in (idle > 8 min)
        val idleMs = now - JarvisSession.lastInteractionAt
        if (idleMs > 8 * 60_000L) {
            VibeEngine.checkUnfinishedLoop(context)?.let { return it }
        }

        // 3. Unread notification check-in (once per 35 min, only if idle > 10 min)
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
        val vitals = PhoneVitalsMonitor.read(context)
        val extra = when {
            vitals.tempCelsius >= 40f -> String.format(java.util.Locale.US, " Heads up, phone's warm at %.1f°C.", vitals.tempCelsius)
            notifCount > 0 -> " You have $notifCount unread notification${if (notifCount == 1) "" else "s"}."
            battery in 1..20 -> " Also, battery's at $battery%."
            else -> ""
        }
        return "$lead$extra"
    }
}
