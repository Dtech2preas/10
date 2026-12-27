package com.jonas.x24.agent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.BatteryManager
import com.jonas.x24.commands.CommandManager
import com.jonas.x24.services.x24AccessibilityService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Instant zero-token local voice/text shortcuts executed in <50ms
 * without waiting for an LLM round trip.
 */
object QuickCommands {

    fun tryHandle(
        context: Context,
        rawText: String,
        commands: CommandManager,
        appMemory: AppMemoryStore,
        isRunning: Boolean,
        onCancel: () -> Unit
    ): String? {
        val norm = rawText.trim().lowercase(Locale.US)
            .replace(Regex("[.!?,'\"]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (norm.isEmpty() || norm.length > 42) return null

        // Stop / Cancel — ALWAYS handle locally for $0 (even if a turn just finished)
        if (norm in setOf("stop", "cancel", "abort", "halt", "quiet", "shut up")) {
            if (isRunning) onCancel()
            return "Stopped."
        }

        // Continuous Goal shortcuts ($0, instant)
        when (norm) {
            "goal status", "whats my goal", "what is my goal", "check goal" -> {
                return GoalManager.formatStatus(context)
            }
            "stop goal", "cancel goal", "clear goal", "end goal" -> {
                onCancel()
                return GoalManager.cancelGoal(context)
            }
            "finish goal", "goal done", "goal complete", "complete goal" -> {
                onCancel()
                return GoalManager.completeGoal(context)
            }
        }

        // Media controls
        when (norm) {
            "pause", "pause music", "stop music" -> {
                commands.mediaControl("PAUSE")
                return "Paused."
            }
            "play music", "resume", "resume music" -> {
                commands.mediaControl("PLAY")
                return "Resumed."
            }
            "next", "next song", "skip", "skip song" -> {
                commands.mediaControl("NEXT")
                return "Skipped."
            }
            "previous", "previous song", "last song" -> {
                commands.mediaControl("PREVIOUS")
                return "Going back a track."
            }
        }

        // Volume controls
        when (norm) {
            "volume up", "louder", "turn it up" -> {
                commands.setVolume("UP")
                return "Volume up."
            }
            "volume down", "quieter", "turn it down" -> {
                commands.setVolume("DOWN")
                return "Volume down."
            }
            "mute", "mute volume" -> {
                commands.setVolume("MUTE")
                return "Muted."
            }
            "max volume", "full volume" -> {
                commands.setVolume("MAX")
                return "Volume maxed."
            }
        }

        // Flashlight
        when (norm) {
            "flashlight on", "torch on", "turn on flashlight", "turn on the flashlight" -> {
                return commands.setFlashlight(true).second
            }
            "flashlight off", "torch off", "turn off flashlight", "turn off the flashlight" -> {
                return commands.setFlashlight(false).second
            }
        }

        // Simple navigation
        val access = x24AccessibilityService.instance
        if (access != null) {
            when (norm) {
                "go home", "home screen" -> {
                    access.performGlobal(AccessibilityService.GLOBAL_ACTION_HOME)
                    return "Home."
                }
                "go back" -> {
                    access.performGlobal(AccessibilityService.GLOBAL_ACTION_BACK)
                    return "Back."
                }
            }
        }

        // Instant clock & battery checks
        if (norm in setOf("what time is it", "whats the time", "what is the time", "time")) {
            val t = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            return "It's $t."
        }
        if (norm in setOf("battery", "battery level", "whats my battery", "check battery")) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val charging = bm?.isCharging == true
            return if (pct >= 0) "Battery is at $pct%${if (charging) " and charging" else ""}." else null
        }

        // Simple one-shot app launch ("open chess", "open termux") — never intercept multi-step prompts!
        if (norm.startsWith("open ") && !norm.contains(" and ") && !norm.contains(" to ") &&
            !norm.contains(" play ") && !norm.contains(" search ") && !norm.contains(" then ") &&
            !norm.contains(" settings") && !norm.contains(" url ")
        ) {
            val appQuery = norm.removePrefix("open ").trim()
            if (appQuery.isNotEmpty() && appQuery.split(" ").size <= 2) {
                val aliasPkg = appMemory.resolveAlias(appQuery)
                val res = commands.launchApp(aliasPkg ?: appQuery)
                if (res.first) {
                    return res.second
                }
            }
        }

        return null
    }
}
