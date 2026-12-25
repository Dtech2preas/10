package com.jonas.x24.agent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import com.jonas.x24.commands.CommandManager
import com.jonas.x24.services.x24AccessibilityService
import com.jonas.x24.services.x24NotificationService
import kotlinx.coroutines.delay

/**
 * Executes typed tool calls from the Jarvis AI brain using official,
 * user-granted Android APIs and the official Termux RUN_COMMAND bridge.
 */
class ToolRegistry(
    private val context: Context,
    private val commands: CommandManager,
    private val termux: TermuxBridge,
    private val memory: LocalMemoryStore
) {

    suspend fun execute(call: ToolCall): ToolResult {
        val access = x24AccessibilityService.instance

        return when (call.name) {
            // --- Screen Perception ---
            "read_screen" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off. Enable it in Jarvis -> Permissions.")
                } else {
                    val snap = access.captureSnapshot()
                    ToolResult(call.id, call.name, true, snap.toPromptSummary())
                }
            }

            "take_screenshot" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val b64 = access.takeScreenshotBase64()
                    if (b64 != null) {
                        ToolResult(call.id, call.name, true, "Captured current screen image for analysis.", b64)
                    } else {
                        ToolResult(call.id, call.name, false, "Screenshot capture unavailable (requires Android 11+ and Accessibility enabled).")
                    }
                }
            }

            // --- Screen Interaction ---
            "tap_element" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val id = call.getInt("id", -1)
                    val (ok, msg) = access.tapElementById(id)
                    if (ok) delay(700)
                    ToolResult(call.id, call.name, ok, msg)
                }
            }

            "tap_text" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val text = call.getString("text")
                    val ok = access.clickNodeByText(text)
                    if (ok) delay(700)
                    ToolResult(call.id, call.name, ok, if (ok) "Tapped \"$text\"." else "Could not find clickable \"$text\" on screen.")
                }
            }

            "tap_coords" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val x = call.getFloat("x")
                    val y = call.getFloat("y")
                    access.tapCoords(x, y)
                    delay(700)
                    ToolResult(call.id, call.name, true, "Tapped (${x.toInt()}, ${y.toInt()}).")
                }
            }

            "long_press" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val id = call.getInt("id", -1)
                    val text = call.getString("text")
                    val result = when {
                        id > 0 -> access.longPressElementById(id)
                        text.isNotBlank() -> access.longClickText(text) to "Long-pressed \"$text\"."
                        else -> {
                            access.longClick(call.getFloat("x"), call.getFloat("y"))
                            true to "Long-pressed coordinates."
                        }
                    }
                    delay(600)
                    ToolResult(call.id, call.name, result.first, result.second)
                }
            }

            "input_text" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val text = call.getString("text")
                    val elId = call.getInt("id", -1).takeIf { it > 0 }
                    val (ok, msg) = access.inputText(text, elId)
                    if (ok) delay(350)
                    ToolResult(call.id, call.name, ok, msg)
                }
            }

            "press_enter" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val ok = access.pressEnterOrSubmit()
                    if (ok) delay(700)
                    ToolResult(call.id, call.name, ok, if (ok) "Pressed Enter/Submit." else "Could not trigger Enter/Submit.")
                }
            }

            "scroll" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val dir = call.getString("direction", "DOWN")
                    val ok = access.scroll(dir)
                    delay(600)
                    ToolResult(call.id, call.name, ok, "Scrolled $dir.")
                }
            }

            "swipe" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val dir = call.getString("direction", "UP")
                    val ok = access.swipe(dir)
                    delay(600)
                    ToolResult(call.id, call.name, ok, "Swiped $dir.")
                }
            }

            "global_action" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val name = call.getString("action").uppercase()
                    val code = when (name) {
                        "HOME" -> AccessibilityService.GLOBAL_ACTION_HOME
                        "BACK" -> AccessibilityService.GLOBAL_ACTION_BACK
                        "RECENTS" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                        "NOTIFICATIONS" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                        "QUICK_SETTINGS" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                        "LOCK", "LOCK_SCREEN" -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
                        else -> return ToolResult(call.id, call.name, false, "Unknown global action: $name")
                    }
                    val ok = access.performGlobal(code)
                    delay(650)
                    ToolResult(call.id, call.name, ok, "Global action $name: ${if (ok) "done" else "failed"}.")
                }
            }

            // --- Termux ---
            "open_termux" -> {
                val res = termux.openTermux()
                if (res.ok) delay(1200)
                res.copy(toolCallId = call.id)
            }

            "run_termux" -> {
                val command = call.getString("command")
                val workDir = call.getString("workdir", TermuxBridge.TERMUX_HOME)
                val bg = if (call.args.has("background")) call.getBoolean("background", true) else true
                termux.runCommand(call.id, command, workDir, bg)
            }

            // --- Apps & Web ---
            "open_app" -> {
                val (ok, msg) = commands.launchApp(call.getString("name"))
                if (ok) delay(1500)
                ToolResult(call.id, call.name, ok, msg)
            }

            "list_apps" -> ToolResult(call.id, call.name, true, commands.listLaunchableApps())

            "search_app" -> {
                val (ok, msg) = commands.searchApp(call.getString("app"), call.getString("query"))
                if (ok) delay(1200)
                ToolResult(call.id, call.name, ok, msg)
            }

            "open_url" -> {
                val (ok, msg) = commands.openUrl(call.getString("url"))
                if (ok) delay(1000)
                ToolResult(call.id, call.name, ok, msg)
            }

            // --- Notifications ---
            "read_notifications" -> {
                val svc = x24NotificationService.instance
                if (svc == null) {
                    ToolResult(call.id, call.name, false, "Notification access is off. Enable it in Jarvis -> Permissions.")
                } else {
                    val active = svc.getActiveEntries()
                    if (active.isNotEmpty()) {
                        val text = active.joinToString("\n") { e ->
                            "#${e.index} [${e.packageName}] ${e.title}: ${e.text}${if (e.canReply) " (replyable)" else ""}"
                        }
                        ToolResult(call.id, call.name, true, text)
                    } else if (x24NotificationService.recentNotifications.isNotEmpty()) {
                        ToolResult(
                            call.id, call.name, true,
                            "No active notifications. Recent:\n" + x24NotificationService.recentNotifications.take(8).joinToString("\n")
                        )
                    } else {
                        ToolResult(call.id, call.name, true, "No active or recent notifications.")
                    }
                }
            }

            "reply_notification" -> {
                val svc = x24NotificationService.instance
                if (svc == null) {
                    ToolResult(call.id, call.name, false, "Notification access is off.")
                } else {
                    val (ok, msg) = svc.replyToNotification(call.getInt("index", 1), call.getString("text"))
                    ToolResult(call.id, call.name, ok, msg)
                }
            }

            // --- Hardware & System ---
            "set_flashlight" -> {
                val (ok, msg) = commands.setFlashlight(call.getBoolean("on", true))
                ToolResult(call.id, call.name, ok, msg)
            }

            "set_volume" -> {
                val pct = if (call.args.has("percent")) call.getInt("percent", -1).takeIf { it in 0..100 } else null
                val (ok, msg) = commands.setVolume(call.getString("action", "UP"), pct)
                ToolResult(call.id, call.name, ok, msg)
            }

            "set_brightness" -> {
                val pct = if (call.args.has("percent")) call.getInt("percent", -1).takeIf { it in 0..100 } else null
                val (ok, msg) = commands.setBrightness(call.getString("action", "UP"), pct)
                ToolResult(call.id, call.name, ok, msg)
            }

            "toggle_dnd" -> {
                val (ok, msg) = commands.toggleDnd(call.getBoolean("on", true))
                ToolResult(call.id, call.name, ok, msg)
            }

            "toggle_rotate" -> {
                val (ok, msg) = commands.toggleAutoRotate(call.getBoolean("on", true))
                ToolResult(call.id, call.name, ok, msg)
            }

            "open_settings" -> {
                val (ok, msg) = commands.openSettings(call.getString("panel", "main"))
                if (ok) delay(800)
                ToolResult(call.id, call.name, ok, msg)
            }

            "media_control" -> {
                val (ok, msg) = commands.mediaControl(call.getString("action", "PLAY_PAUSE"))
                ToolResult(call.id, call.name, ok, msg)
            }

            "set_alarm" -> {
                val (ok, msg) = commands.setAlarm(call.getInt("hour", 7), call.getInt("minute", 0), call.getString("message", "Jarvis alarm"))
                ToolResult(call.id, call.name, ok, msg)
            }

            "set_timer" -> {
                val (ok, msg) = commands.setTimer(call.getInt("seconds", 60), call.getString("message", "Jarvis timer"))
                ToolResult(call.id, call.name, ok, msg)
            }

            "create_calendar_event" -> {
                val (ok, msg) = commands.createCalendarEvent(call.getString("title"), call.getString("description"))
                ToolResult(call.id, call.name, ok, msg)
            }

            "open_camera" -> {
                val (ok, msg) = commands.openCamera()
                ToolResult(call.id, call.name, ok, msg)
            }

            "clipboard_get" -> {
                val (ok, msg) = commands.clipboardGet()
                ToolResult(call.id, call.name, ok, msg)
            }

            "clipboard_set" -> {
                val (ok, msg) = commands.clipboardSet(call.getString("text"))
                ToolResult(call.id, call.name, ok, msg)
            }

            "make_call" -> {
                val (ok, msg) = commands.makeCall(call.getString("number"))
                ToolResult(call.id, call.name, ok, msg)
            }

            "send_sms" -> {
                val (ok, msg) = commands.sendSms(call.getString("to"), call.getString("message"))
                ToolResult(call.id, call.name, ok, msg)
            }

            "get_device_status" -> {
                val status = commands.getDeviceStatusSummary() +
                    " | WiFi: ${if (commands.isWifiEnabled()) "on" else "off"}" +
                    " | BT: ${if (commands.isBluetoothEnabled()) "on" else "off"}" +
                    " | Accessibility: ${if (access != null) "connected" else "off"}" +
                    " | Notifications: ${if (x24NotificationService.instance != null) "connected" else "off"}" +
                    " | Termux: ${if (termux.isTermuxInstalled()) (if (termux.hasRunCommandPermission()) "ready" else "needs permission") else "not installed"}"
                ToolResult(call.id, call.name, true, status)
            }

            "get_location" -> {
                val (ok, msg) = commands.getLocation()
                ToolResult(call.id, call.name, ok, msg)
            }

            "remember_note" -> {
                val note = call.getString("note")
                val added = memory.addMemoryNote(note)
                ToolResult(call.id, call.name, true, if (added) "Saved memory note: $note" else "Note already saved or empty.")
            }

            "wait" -> {
                val secs = call.getInt("seconds", 2).coerceIn(1, 10)
                delay(secs * 1000L)
                ToolResult(call.id, call.name, true, "Waited ${secs}s.")
            }

            else -> ToolResult(call.id, call.name, false, "Unknown tool: ${call.name}")
        }
    }
}
