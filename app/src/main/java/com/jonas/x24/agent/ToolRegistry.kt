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
    private val memory: LocalMemoryStore,
    private val appMemory: AppMemoryStore
) {
    private val routines = RoutinesManager(context)

    suspend fun execute(call: ToolCall): ToolResult {
        val access = x24AccessibilityService.instance

        return when (call.name) {
            // --- Screen Perception (Event-Driven + Diff Mode) ---
            "read_screen" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off. Enable it in Jarvis -> Permissions.")
                } else {
                    val forceFull = call.getBoolean("full", false)
                    val out = access.captureSnapshotOrDiff(maxNodes = x24AccessibilityService.DEFAULT_MAX_NODES, forceFull = forceFull)
                    ToolResult(call.id, call.name, true, out)
                }
            }

            "set_realtime_mode" -> {
                val enabled = call.getBoolean("enabled", true)
                memory.saveConfig(memory.loadConfig().copy(realtimeMode = enabled))
                x24AccessibilityService.setRealtimeMode(enabled)
                ToolResult(
                    call.id,
                    call.name,
                    true,
                    if (enabled) "Real-Time screen watch ENABLED (60ms debounce + 250ms active scan)." else "Real-Time screen watch DISABLED (battery-saving event mode)."
                )
            }

            "wait_for_change" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val timeoutSecs = call.getInt("timeout_seconds", 30).coerceIn(2, 120)
                    val ignoreClocks = if (call.args.has("ignore_clocks")) call.getBoolean("ignore_clocks", true) else true
                    val watchText = call.getString("watch_text")
                    val (ok, diff) = access.waitForMeaningfulChange(timeoutSecs, ignoreClocks, watchText)
                    ToolResult(call.id, call.name, ok, diff)
                }
            }

            "take_screenshot" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val hideOverlay = com.jonas.x24.services.JarvisOverlayService.isActive
                    if (hideOverlay) {
                        com.jonas.x24.services.JarvisOverlayService.setTempHidden(true)
                        delay(180)
                    }
                    val b64 = try {
                        access.takeScreenshotBase64()
                    } finally {
                        if (hideOverlay) com.jonas.x24.services.JarvisOverlayService.setTempHidden(false)
                    }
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
                    val expectLabel = call.getString("expect_label")
                    val snapBefore = access.getLastSnapshot()
                    val elBefore = access.getLastElement(id)
                    val (ok, msg) = if (expectLabel.isNotBlank()) {
                        access.tapElementByIdOrLabel(id, expectLabel)
                    } else {
                        access.tapElementById(id)
                    }
                    var outMsg = msg
                    if (ok) {
                        if (snapBefore != null && elBefore != null) {
                            appMemory.autoLearnFromElement(snapBefore, elBefore)
                        }
                        val defaultDelay = if (x24AccessibilityService.isRealtimeMode()) 180 else 280
                        val settleMs = call.getInt("delay_ms", defaultDelay).coerceIn(80, 3000).toLong()
                        delay(settleMs)
                        access.markActionCompleted()
                        outMsg += access.getPostActionDiff(snapBefore)
                    }
                    ToolResult(call.id, call.name, ok, outMsg)
                }
            }

            "tap_sequence" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val targets = call.args.get("targets")?.takeIf { it.isJsonArray }?.asJsonArray
                    if (targets == null || targets.size() == 0) {
                        ToolResult(call.id, call.name, false, "Missing 'targets' array (e.g. [\"White Pawn on e2\",\"e4, empty\"]).")
                    } else {
                        val snapBefore = access.getLastSnapshot()
                        val gapMs = call.getInt("gap_ms", if (x24AccessibilityService.isRealtimeMode()) 120 else 200).coerceIn(60, 1500).toLong()
                        val log = StringBuilder()
                        var allOk = true
                        for (i in 0 until targets.size()) {
                            val item = targets.get(i)
                            val (ok, msg) = when {
                                item.isJsonPrimitive -> {
                                    val lbl = item.asString
                                    val clicked = clickLabelOrSquare(access, lbl)
                                    clicked to (if (clicked) "Tapped \"$lbl\"" else "Label \"$lbl\" not found")
                                }
                                item.isJsonObject -> {
                                    val obj = item.asJsonObject
                                    when {
                                        obj.has("text") -> {
                                            val lbl = obj.get("text").asString
                                            val clicked = clickLabelOrSquare(access, lbl)
                                            clicked to (if (clicked) "Tapped \"$lbl\"" else "Label \"$lbl\" not found")
                                        }
                                        obj.has("id") -> {
                                            val tid = obj.get("id").asInt
                                            val exp = obj.get("expect_label")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                                            access.tapElementByIdOrLabel(tid, exp)
                                        }
                                        obj.has("x") && obj.has("y") -> {
                                            val x = obj.get("x").asFloat
                                            val y = obj.get("y").asFloat
                                            access.tapCoords(x, y)
                                            true to "Tapped (${x.toInt()},${y.toInt()})"
                                        }
                                        else -> false to "Unsupported sequence item: $obj"
                                    }
                                }
                                else -> false to "Unsupported sequence item"
                            }
                            log.append("${i + 1}. $msg\n")
                            if (!ok) {
                                allOk = false
                                break
                            }
                            delay(gapMs)
                        }
                        delay(120L)
                        access.markActionCompleted()
                        val diff = access.getPostActionDiff(snapBefore)
                        ToolResult(call.id, call.name, allOk, log.toString().trim() + diff)
                    }
                }
            }

            "tap_text" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val text = call.getString("text")
                    val snapBefore = access.getLastSnapshot()
                    val ok = access.clickNodeByText(text)
                    var outMsg = if (ok) "Tapped \"$text\"." else "Could not find clickable \"$text\" on screen."
                    if (ok) {
                        delay(if (x24AccessibilityService.isRealtimeMode()) 250 else 450)
                        access.markActionCompleted()
                        val diff = access.getPostActionDiff(snapBefore)
                        outMsg += diff
                        // Catch single-tap empty Chess square mistakes live (e.g. tap_text("e4, empty") without tapping pawn first!)
                        if (text.contains(", empty", ignoreCase = true) && !diff.contains("whiteMoveText")) {
                            outMsg += "\n[WARNING: Tapped an EMPTY square with no move recorded! You MUST tap the piece FIRST — use tap_sequence([\"White Pawn on e2\", \"$text\"]) instead of tapping the destination alone, and DO NOT claim the move is on the board until whiteMoveText updates!]"
                        }
                    }
                    ToolResult(call.id, call.name, ok, outMsg)
                }
            }

            "tap_coords" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val x = call.getFloat("x")
                    val y = call.getFloat("y")
                    val snapBefore = access.getLastSnapshot()
                    val defaultDelay = if (x24AccessibilityService.isRealtimeMode()) 180 else 280
                    val settleMs = call.getInt("delay_ms", defaultDelay).coerceIn(80, 3000).toLong()
                    access.tapCoords(x, y)
                    delay(settleMs)
                    access.markActionCompleted()
                    val diff = access.getPostActionDiff(snapBefore)
                    ToolResult(call.id, call.name, true, "Tapped (${x.toInt()}, ${y.toInt()}).$diff")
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
                    val curPkg = access.getCurrentPackageName()
                    val text = call.getString("text")
                    if (curPkg == TermuxBridge.TERMUX_PACKAGE) {
                        BrainStore.get(context).addLesson(
                            TermuxBridge.TERMUX_PACKAGE,
                            "Called input_text inside Termux",
                            "Termux has NO EditText canvas — use run_termux (to execute) or termux_type {\"text\":\"...\",\"execute\":false} (to paste/type without Enter)."
                        )
                        ToolResult(
                            call.id,
                            call.name,
                            false,
                            "BLOCKED (Termux has NO EditText!): NEVER call input_text in Termux. " +
                                "To RUN \"$text\": call run_termux {\"command\":\"$text\",\"background\":true}. " +
                                "To PASTE/TYPE \"$text\" onto the prompt WITHOUT Enter: call termux_type {\"text\":\"$text\",\"execute\":false}."
                        )
                    } else if (text.isEmpty()) {
                        ToolResult(call.id, call.name, false, "Missing 'text' arg for input_text.")
                    } else {
                        val elId = call.getInt("id", -1).takeIf { it > 0 }
                        val (ok, msg) = access.inputText(text, elId)
                        if (ok) delay(350)
                        ToolResult(call.id, call.name, ok, msg)
                    }
                }
            }

            "press_enter" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else if (access.getCurrentPackageName() == TermuxBridge.TERMUX_PACKAGE) {
                    val ok = pressTermuxEnterWithWake(access)
                    if (ok) delay(500)
                    ToolResult(call.id, call.name, ok, if (ok) "Pressed Enter in Termux (multi-window IME/extra-key)." else "Could not press Enter in Termux even after waking keyboard — use run_termux if running a shell command.")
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
                val rawCmd = call.getString("command")
                val trimLow = rawCmd.trim().lowercase()
                // Guard against Android ADB shell commands that do not exist inside Termux
                if (trimLow.startsWith("input keyevent") || trimLow.startsWith("input tap") ||
                    trimLow.startsWith("input swipe") || trimLow.startsWith("am start") ||
                    trimLow.startsWith("screencap")
                ) {
                    return ToolResult(
                        call.id,
                        call.name,
                        false,
                        "BLOCKED: '$rawCmd' is an Android ADB command and does NOT exist inside Termux! Use global_action, tap_coords, swipe, open_app, or take_screenshot instead."
                    )
                }
                val command = enforceAgySkipPermissions(rawCmd)
                val workDir = call.getString("workdir", TermuxBridge.TERMUX_HOME)
                val bg = if (call.args.has("background")) call.getBoolean("background", true) else true
                termux.runCommand(call.id, command, workDir, bg)
            }

            "termux_type" -> {
                val rawText = call.getString("text")
                val execute = call.getBoolean("execute", false)
                val text = if (execute) enforceAgySkipPermissions(rawText) else rawText
                if (text.isBlank() && text.contains("\n")) {
                    // Model passed "\n" just to press Enter in Termux!
                    if (access != null && pressTermuxEnterWithWake(access)) {
                        delay(400)
                        ToolResult(call.id, call.name, true, "Pressed Enter in Termux.")
                    } else {
                        ToolResult(call.id, call.name, false, "Could not press Enter in Termux even after waking keyboard.")
                    }
                } else if (text.isEmpty()) {
                    ToolResult(call.id, call.name, false, "Missing 'text' arg for termux_type.")
                } else if (execute) {
                    termux.runCommand(call.id, text, TermuxBridge.TERMUX_HOME, background = false)
                } else {
                    // Paste/type text directly into Termux prompt WITHOUT pressing Enter
                    if (access == null) {
                        commands.clipboardSet(text)
                        ToolResult(call.id, call.name, false, "Copied \"$text\" to clipboard, but Accessibility is OFF so I couldn't tap Paste in Termux.")
                    } else {
                        if (access.getCurrentPackageName() != TermuxBridge.TERMUX_PACKAGE) {
                            termux.openTermux()
                            delay(900)
                        }
                        commands.clipboardSet(text)
                        delay(150)
                        val pasted = access.pasteMenuInTermux()
                        if (!pasted) {
                            ToolResult(call.id, call.name, false, "Copied \"$text\" to clipboard and long-pressed Termux, but couldn't find 'Paste'. Try run_termux if you want to execute it.")
                        } else {
                            ToolResult(call.id, call.name, true, "Pasted \"$text\" onto Termux prompt (not executed).")
                        }
                    }
                }
            }

            // --- Termux / Agy Live Project Sessions (plain visible Termux, NO tmux!) ---
            "agy_list" -> {
                val sessions = BrainStore.get(context).listAgySessions()
                if (sessions.isEmpty()) {
                    ToolResult(call.id, call.name, true, "No agy sessions configured. Add one in Jarvis -> Config -> Termux / Agy -> + Session.")
                } else {
                    val activeMap = termux.listActiveAgyConvMap()
                    val lines = sessions.map { s ->
                        val cid = TermuxBridge.extractConversationId(s.command)
                        val pids = if (cid != null) activeMap[cid].orEmpty() else emptyList()
                        val state = if (pids.isNotEmpty()) "[ACTIVE pid=${pids.joinToString(",")}]" else "[IDLE]"
                        "• ${s.name} $state: repo=${s.repoPath} status=${s.statusJsonPath} — ${s.description}"
                    }
                    ToolResult(call.id, call.name, true, lines.joinToString("\n"))
                }
            }

            "agy_status" -> {
                val name = call.getString("name")
                val s = BrainStore.get(context).findAgySession(name)
                if (s == null) {
                    val avail = BrainStore.get(context).listAgySessions().joinToString(", ") { it.name }.ifEmpty { "none" }
                    ToolResult(call.id, call.name, false, "No agy session named \"$name\". Available: $avail")
                } else {
                    val repo = s.repoPath.ifBlank { "~" }
                    val jsonPath = s.statusJsonPath.ifBlank { "$repo/.jarvis_status.json" }
                    val runningPids = termux.findRunningAgyPids(s.command)
                    val stateLine = if (runningPids.isNotEmpty()) {
                        "ACTIVE (PID=${runningPids.joinToString(",")}) — do NOT spawn a duplicate; switch to Termux or call agy_send/agy_read_output!"
                    } else {
                        "IDLE (not running)"
                    }
                    val script = """
                        echo "=== SESSION: ${s.name} ==="
                        echo "STATE: $stateLine"
                        echo "=== STATUS JSON ($jsonPath) ==="
                        if [ -f "$jsonPath" ]; then cat "$jsonPath"; echo ""; else echo "(no status json yet)"; fi
                        echo "=== GIT ==="
                        if [ -d "$repo/.git" ]; then git -C "$repo" log -3 --oneline && git -C "$repo" status -s | head -n 15; else echo "(no git repo at $repo)"; fi
                    """.trimIndent()
                    val res = termux.runCommand(call.id, script, background = true, timeoutMs = 20_000L)
                    res.copy(name = call.name)
                }
            }

            "agy_start" -> {
                val name = call.getString("name").trim()
                val rawPrompt = call.getString("prompt").trim()
                // Never forward "run agy ..." as an -i prompt into an agy chat!
                val prompt = if (Regex("^(?:run|open|start|launch)\\s+agy\\b", RegexOption.IGNORE_CASE).containsMatchIn(rawPrompt) &&
                    rawPrompt.length <= 60
                ) "" else rawPrompt
                val autoLong = if (call.args.has("auto_long_session")) call.getBoolean("auto_long_session", true) else true
                val forceNew = if (call.args.has("force_new")) call.getBoolean("force_new", false) else false
                val wantsPlain = name.isBlank() || name.lowercase() in setOf("plain", "new", "default", "agy", "termux", "current")
                if (wantsPlain) {
                    if (autoLong) {
                        val cfg = memory.loadConfig()
                        memory.saveConfig(cfg.copy(realtimeMode = true, maxSteps = maxOf(cfg.maxSteps, 250)))
                        x24AccessibilityService.setRealtimeMode(true)
                        if (!GoalManager.load(context).active) {
                            GoalManager.startGoal(
                                context,
                                "Supervise plain agy session",
                                idleTimeoutSecs = 90,
                                nudgeText = "continue supervising plain agy session"
                            )
                        }
                        GoalManager.setActiveAgySession(context, "plain")
                    }
                    val launchCmd = if (prompt.isNotBlank()) {
                        val promptB64 = android.util.Base64.encodeToString(prompt.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                        "echo '=== AGY (skip permissions) ==='; MSG=$(echo '$promptB64' | base64 -d); agy --dangerously-skip-permissions -i \"${'$'}MSG\""
                    } else {
                        "echo '=== AGY (skip permissions) ==='; agy --dangerously-skip-permissions"
                    }
                    termux.openTermux()
                    delay(550)
                    val res = termux.runCommand(
                        call.id,
                        launchCmd,
                        workDir = TermuxBridge.TERMUX_HOME,
                        background = false,
                        sessionAction = TermuxBridge.SESSION_ACTION_SWITCH_NEW
                    )
                    return ToolResult(
                        call.id,
                        call.name,
                        res.ok,
                        "Launched fresh plain agy (--dangerously-skip-permissions) in a NEW Termux tab! (Did NOT touch 'jarvis'.)"
                    )
                }
                val s = BrainStore.get(context).findAgySession(name)
                if (s == null) {
                    val avail = BrainStore.get(context).listAgySessions().joinToString(", ") { it.name }.ifEmpty { "none" }
                    ToolResult(call.id, call.name, false, "No agy session named \"$name\". Available: $avail (or pass \"plain\" for a fresh un-named agy tab).")
                } else {
                    if (autoLong) {
                        val cfg = memory.loadConfig()
                        memory.saveConfig(cfg.copy(realtimeMode = true, maxSteps = maxOf(cfg.maxSteps, 250)))
                        x24AccessibilityService.setRealtimeMode(true)
                        if (!GoalManager.load(context).active) {
                            GoalManager.startGoal(
                                context,
                                "Supervise agy session '${s.name}'${if (prompt.isNotBlank()) ": ${prompt.take(60)}" else ""}",
                                idleTimeoutSecs = 90,
                                nudgeText = "continue supervising agy session ${s.name}"
                            )
                        }
                        GoalManager.setActiveAgySession(context, s.name)
                    }
                    // Check if this agy conversation is ALREADY active so we never overwrite or duplicate it!
                    val runningPids = if (!forceNew) termux.findRunningAgyPids(s.command) else emptyList()
                    if (runningPids.isNotEmpty()) {
                        termux.openTermux()
                        delay(600)
                        val pidStr = runningPids.joinToString(", ")
                        ToolResult(
                            call.id,
                            call.name,
                            true,
                            "Session '${s.name}' is ALREADY ACTIVE (PID $pidStr)! Switched back to Termux WITHOUT overwriting or starting a duplicate (swipe Termux's left edge if another tab is showing). Call agy_read_output {\"name\":\"${s.name}\",\"wait_seconds\":30} to see its screen or agy_send to reply. (Pass force_new=true only if you intentionally want a second fresh tab.)"
                        )
                    } else {
                        val workDir = s.repoPath.ifBlank { TermuxBridge.TERMUX_HOME }
                        val safeLabel = s.name.replace("'", "")
                        val rule = s.autoUpdateRule.replace("{STATUS_JSON}", s.statusJsonPath.ifBlank { "$workDir/.jarvis_status.json" })
                        val fullPrompt = if (prompt.isNotBlank()) "$prompt\n\n[STATUS UPDATE RULE: $rule]" else ""
                        val promptB64 = android.util.Base64.encodeToString(fullPrompt.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                        val launchCmd = if (fullPrompt.isNotBlank()) {
                            "echo '=== AGY SESSION: $safeLabel ==='; cd '$workDir' 2>/dev/null || true; MSG=$(echo '$promptB64' | base64 -d); ${s.command} -i \"${'$'}MSG\""
                        } else {
                            "echo '=== AGY SESSION: $safeLabel ==='; cd '$workDir' 2>/dev/null || true; ${s.command}"
                        }
                        termux.openTermux()
                        delay(550)
                        val res = termux.runCommand(
                            call.id,
                            launchCmd,
                            workDir = workDir,
                            background = false,
                            sessionAction = TermuxBridge.SESSION_ACTION_SWITCH_NEW
                        )
                        val note = if (autoLong) " (NEW plain Termux tab, Real-Time ON, MaxSteps>=250, long Goal active!)" else " (NEW plain Termux tab)"
                        ToolResult(
                            call.id,
                            call.name,
                            res.ok,
                            "Launched agy session '${s.name}' in Termux$note. Never overwrites active sessions. Call agy_read_output {\"name\":\"${s.name}\",\"wait_seconds\":90} to watch it respond — NEVER sit idle; either wait for output or ask the user (expect_reply=true)!"
                        )
                    }
                }
            }

            "agy_send" -> {
                val name = call.getString("name")
                val msg = call.getString("message")
                val includeRule = if (call.args.has("include_status_rule")) call.getBoolean("include_status_rule", true) else true
                val s = if (name.isBlank() || name.lowercase() in setOf("plain", "current", "default", "agy")) null else BrainStore.get(context).findAgySession(name)
                val sessionLabel = s?.name ?: "plain"
                if (msg.isBlank()) {
                    ToolResult(call.id, call.name, false, "Missing 'message' for agy_send.")
                } else if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility is OFF — cannot paste into plain Termux.")
                } else {
                    val fullMsg = if (includeRule && s != null) {
                        val rule = s.autoUpdateRule.replace("{STATUS_JSON}", s.statusJsonPath.ifBlank { "${s.repoPath}/.jarvis_status.json" })
                        "$msg\n\n[STATUS UPDATE RULE: $rule]"
                    } else msg
                    if (access.getCurrentPackageName() != TermuxBridge.TERMUX_PACKAGE) {
                        termux.openTermux()
                        delay(1150)
                    } else {
                        delay(250)
                    }
                    val sigBefore = access.getScreenSignature()
                    commands.clipboardSet(fullMsg)
                    delay(220)
                    val pasted = access.pasteMenuInTermux()
                    if (!pasted) {
                        ToolResult(call.id, call.name, false, "Copied message to clipboard, but couldn't tap 'Paste' in Termux.")
                    } else {
                        delay(300)
                        val sent = pressTermuxEnterWithWake(access)
                        delay(700)
                        val sigAfter = access.getScreenSignature()
                        val changed = sigBefore.isBlank() || sigAfter.isBlank() || sigBefore != sigAfter
                        if (sent && changed) {
                            ToolResult(call.id, call.name, true, "Pasted, pressed Enter, and verified screen updated for agy session '$sessionLabel'! Now call agy_read_output {\"name\":\"$sessionLabel\",\"wait_seconds\":90} to watch its reply.")
                        } else if (sent) {
                            // Try one more Enter hit just in case the first only dismissed a highlight
                            delay(250)
                            pressTermuxEnterWithWake(access)
                            delay(600)
                            ToolResult(call.id, call.name, true, "Pasted & pressed Enter twice into '$sessionLabel'. Call agy_read_output {\"name\":\"$sessionLabel\",\"wait_seconds\":90} to check if agy started responding.")
                        } else {
                            ToolResult(call.id, call.name, false, "Pasted into Termux prompt, BUT Enter failed even after waking keyboard! Call press_enter or ask user to tap Enter.")
                        }
                    }
                }
            }

            "agy_read_output" -> {
                val name = call.getString("name").ifBlank { "plain" }
                val waitSecs = call.getInt("wait_seconds", 60).coerceIn(0, 180)
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility is OFF — cannot read live Termux output.")
                } else {
                    if (access.getCurrentPackageName() != TermuxBridge.TERMUX_PACKAGE) {
                        termux.openTermux()
                        var waited = 0
                        while (access.getCurrentPackageName() != TermuxBridge.TERMUX_PACKAGE && waited < 2400) {
                            delay(300)
                            waited += 300
                        }
                    }
                    if (access.getCurrentPackageName() != TermuxBridge.TERMUX_PACKAGE) {
                        return ToolResult(
                            call.id,
                            call.name,
                            false,
                            "Termux is not in the foreground (saw ${access.getCurrentPackageName()}). Call open_termux and retry agy_read_output."
                        )
                    }
                    // TRUE REAL-TIME tail watching on FULL untruncated terminal_view (not 90-char UI label!)
                    val initialRaw = access.getRawTerminalText(4500)
                    val initialTail = initialRaw.takeLast(1200)
                    if (waitSecs > 0) {
                        val startMs = System.currentTimeMillis()
                        val deadline = startMs + (waitSecs * 1000L)
                        var lastRaw = initialRaw
                        var sawChange = false
                        var stableMs = 0L
                        val pollMs = 350L
                        while (System.currentTimeMillis() < deadline) {
                            delay(pollMs)
                            val cur = access.getRawTerminalText(4500)
                            if (cur != lastRaw) {
                                sawChange = true
                                stableMs = 0L
                                lastRaw = cur
                            } else {
                                stableMs += pollMs
                                val tailLow = lastRaw.takeLast(280).lowercase()
                                val looksBusy = tailLow.contains("thinking") || tailLow.contains("running") ||
                                    tailLow.contains("searching") || tailLow.contains("reading") ||
                                    tailLow.contains("fetching") || tailLow.contains("checking") ||
                                    tailLow.contains("building") || tailLow.contains("generating") ||
                                    tailLow.contains("working") ||
                                    tailLow.contains("⠋") || tailLow.contains("⠙") || tailLow.contains("⠹") ||
                                    tailLow.contains("⠸") || tailLow.contains("⠼") || tailLow.contains("⠴") ||
                                    tailLow.contains("⠦") || tailLow.contains("⠧") || tailLow.contains("⠇")
                                val requiredStableMs = if (looksBusy) 6500L else 4200L
                                if (sawChange && stableMs >= requiredStableMs) break
                                if (!sawChange && stableMs >= 5000L && lastRaw.isNotBlank() && !looksBusy) break
                            }
                        }
                        val elapsed = ((System.currentTimeMillis() - startMs) / 1000.0)
                        val body = if (lastRaw.isNotBlank()) lastRaw else access.captureSnapshotOrDiff(maxNodes = x24AccessibilityService.DEFAULT_MAX_NODES, forceFull = true)
                        val newPart = if (sawChange && lastRaw.length > initialTail.length && lastRaw.contains(initialTail.take(180))) {
                            val idx = lastRaw.lastIndexOf(initialTail.take(180))
                            lastRaw.substring(idx).takeLast(4500)
                        } else {
                            body.takeLast(4500)
                        }
                        val cleanedPart = stripAgyPromptEcho(newPart)
                        ToolResult(
                            call.id,
                            call.name,
                            true,
                            String.format(java.util.Locale.US, "=== LIVE AGY FULL OUTPUT ('%s', %.1fs, changed=%s) ===\n%s\n\n[REACT NOW: Reply to agy via agy_send, ask a follow-up, call complete_goal if done, OR ask the user (expect_reply=true) if human judgment is needed!]", name, elapsed, sawChange, cleanedPart)
                        )
                    } else {
                        val body = if (initialRaw.isNotBlank()) initialRaw else access.captureSnapshotOrDiff(maxNodes = x24AccessibilityService.DEFAULT_MAX_NODES, forceFull = true)
                        ToolResult(call.id, call.name, true, "=== LIVE AGY FULL OUTPUT ('$name') ===\n${stripAgyPromptEcho(body.takeLast(4500))}")
                    }
                }
            }

            "agy_stop" -> {
                GoalManager.cancelGoal(context)
                GoalManager.clearActiveAgySession(context)
                ToolResult(call.id, call.name, true, "Stopped supervising agy session (Goal & Agy mode cleared). Press Ctrl+C in Termux if you want to exit agy itself.")
            }

            // --- Apps & Web ---
            "open_app" -> {
                val rawName = call.getString("name").trim()
                val strippedDomain = rawName.replace(Regex("\\.(com|net|org|io|app|co\\.za)$", RegexOption.IGNORE_CASE), "").trim()
                val resolvedAlias = appMemory.resolveAlias(rawName) ?: appMemory.resolveAlias(strippedDomain)
                var (ok, msg) = commands.launchApp(resolvedAlias ?: rawName)
                if (!ok && strippedDomain.isNotEmpty() && !strippedDomain.equals(rawName, ignoreCase = true)) {
                    val retry = commands.launchApp(strippedDomain)
                    ok = retry.first
                    msg = retry.second
                }
                if (ok) {
                    // Auto-learn alias mapping when a spoken name resolves cleanly to a package
                    val targetPkg = Regex("\\(([^)]+)\\)").find(msg)?.groupValues?.get(1).orEmpty()
                    if (targetPkg.isNotBlank() && !rawName.equals(targetPkg, true) && rawName.length <= 30) {
                        appMemory.saveAlias(rawName, targetPkg)
                    }
                    // Wait until foreground window actually switches away from Jarvis/SystemUI (max 2.6s)
                    val deadline = System.currentTimeMillis() + 2600L
                    delay(600)
                    while (access != null && System.currentTimeMillis() < deadline) {
                        val cur = access.getCurrentPackageName()
                        if (cur == targetPkg || (cur.isNotBlank() && cur != context.packageName && cur != "com.android.systemui")) {
                            break
                        }
                        delay(200)
                    }
                    delay(400)
                }
                ToolResult(call.id, call.name, ok, msg)
            }

            "remember_app_alias" -> {
                val alias = call.getString("alias")
                val pkg = call.getString("package")
                val ok = appMemory.saveAlias(alias, pkg)
                if (ok) BrainBackupManager.autoBackup(context, memory, appMemory)
                ToolResult(
                    call.id,
                    call.name,
                    ok,
                    if (ok) "Saved alias '$alias' -> $pkg." else "Invalid alias or package name."
                )
            }

            "watch_screen_for" -> {
                val text = call.getString("text")
                if (text.isBlank()) {
                    ToolResult(call.id, call.name, false, "Missing 'text' to watch for.")
                } else {
                    val note = call.getString("note")
                    val oneShot = if (call.args.has("one_shot")) call.getBoolean("one_shot", true) else true
                    val trig = x24AccessibilityService.addScreenTrigger(text, note, oneShot)
                    ToolResult(call.id, call.name, true, "Watching screen locally (0 tokens): [${trig.id}] \"${trig.matchText}\" -> ${trig.note}")
                }
            }

            "list_screen_watchers" -> ToolResult(call.id, call.name, true, x24AccessibilityService.listScreenTriggersFormatted())

            "clear_screen_watchers" -> {
                val n = x24AccessibilityService.clearScreenTriggers()
                ToolResult(call.id, call.name, true, "Cleared $n standing screen watcher(s).")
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
                    val active = svc.getActiveEntries(memory.loadConfig().ignoredNotifPackages)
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

            "triage_notifications" -> {
                val svc = x24NotificationService.instance
                if (svc == null) {
                    ToolResult(call.id, call.name, false, "Notification access is off.")
                } else {
                    val active = svc.getActiveEntries(memory.loadConfig().ignoredNotifPackages)
                    if (active.isEmpty()) {
                        ToolResult(call.id, call.name, true, "All clear — zero active notifications.")
                    } else {
                        val grouped = active.groupBy { it.packageName }
                        val summary = grouped.entries.joinToString("\n") { (pkg, list) ->
                            "[$pkg (${list.size})]\n" + list.joinToString("\n") { e ->
                                "  #${e.index} ${e.title}: ${e.text.take(100)}${if (e.canReply) " [replyable]" else ""}"
                            }
                        }
                        ToolResult(call.id, call.name, true, summary)
                    }
                }
            }

            "set_notif_read_aloud" -> {
                val enabled = call.getBoolean("enabled", true)
                memory.saveConfig(memory.loadConfig().copy(readNotifsAloud = enabled))
                ToolResult(call.id, call.name, true, "Read notifications aloud (headphones/locked): ${if (enabled) "ON" else "OFF"}.")
            }

            // --- Persistent Deferred Task Queue ---
            "queue_task" -> {
                val (ok, msg) = TaskQueueStore.enqueue(
                    context = context,
                    prompt = call.getString("prompt"),
                    condition = call.getString("condition", "wifi"),
                    threshold = call.getInt("threshold", 50),
                    delayMinutes = call.getInt("delay_minutes", 0)
                )
                ToolResult(call.id, call.name, ok, msg)
            }

            "list_queued_tasks" -> ToolResult(call.id, call.name, true, TaskQueueStore.formatList(context))

            "cancel_queued_task" -> {
                val (ok, msg) = TaskQueueStore.cancel(context, call.getString("id"))
                ToolResult(call.id, call.name, ok, msg)
            }

            // --- Continuous Goal Engine (auto-sends "continue" when idle until finished) ---
            "start_goal" -> {
                val title = call.getString("title").ifBlank { call.getString("goal") }
                val idleSecs = call.getInt("idle_seconds", 10).coerceIn(5, 600)
                val nudge = call.getString("nudge_text", "continue").ifBlank { "continue" }
                val state = GoalManager.startGoal(context, title, idleSecs, nudge)
                ToolResult(
                    call.id,
                    call.name,
                    true,
                    "Goal active: \"${state.title}\" (reactive 3s watchdog will auto-wake with recent action ledger after ${state.idleTimeoutSecs}s idle until complete_goal is called)."
                )
            }

            "get_goal_status" -> ToolResult(call.id, call.name, true, GoalManager.formatStatus(context))

            "complete_goal" -> {
                val msg = GoalManager.completeGoal(context, call.getString("summary"))
                ToolResult(call.id, call.name, true, msg)
            }

            "cancel_goal" -> {
                val msg = GoalManager.cancelGoal(context)
                ToolResult(call.id, call.name, true, msg)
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

            // --- Headless D-TECH Music Bridge (zero screen takeover!) ---
            "music_play" -> {
                val res = MusicBridge.sendCommand(context, "play", call.getString("query"))
                val msg = if (res.ok) "${res.message} (Already playing headlessly — do NOT call open_app to verify.)" else res.message
                ToolResult(call.id, call.name, res.ok, msg)
            }

            "music_queue" -> {
                val res = MusicBridge.sendCommand(context, "queue", call.getString("query"))
                val msg = if (res.ok) "${res.message} (Executed headlessly — do NOT call open_app to verify.)" else res.message
                ToolResult(call.id, call.name, res.ok, msg)
            }

            "music_control" -> {
                val action = call.getString("action", "now_playing").lowercase()
                val mapped: Pair<String, String> = when (action) {
                    "repeat_one" -> "repeat_mode" to "one"
                    "repeat_all" -> "repeat_mode" to "all"
                    "repeat_off" -> "repeat_mode" to "off"
                    "clear_queue_all" -> "clear_queue" to "all"
                    else -> action to call.getString("query")
                }
                val res = MusicBridge.sendCommand(context, mapped.first, mapped.second)
                val msg = if (res.ok) "${res.message} (Executed headlessly — do NOT call open_app to verify.)" else res.message
                ToolResult(call.id, call.name, res.ok, msg)
            }

            "music_now_playing" -> {
                val res = MusicBridge.sendCommand(context, "now_playing")
                ToolResult(call.id, call.name, res.ok, res.message)
            }

            "music_sleep_timer" -> {
                val mins = call.getInt("minutes", 0)
                val q = if (mins <= 0) "cancel" else mins.toString()
                val res = MusicBridge.sendCommand(context, "sleep_timer", q)
                ToolResult(call.id, call.name, res.ok, res.message)
            }

            "music_seek" -> {
                val secs = call.getInt("seconds", 30)
                val res = MusicBridge.sendCommand(context, "seek_relative", secs.toString())
                ToolResult(call.id, call.name, res.ok, res.message)
            }

            "music_playlist" -> {
                val act = call.getString("action", "list").lowercase()
                val cmd = when (act) {
                    "play" -> "play_playlist"
                    "create" -> "create_playlist"
                    "add_current", "add" -> "add_to_playlist"
                    else -> "list_playlists"
                }
                val res = MusicBridge.sendCommand(context, cmd, call.getString("name"))
                ToolResult(call.id, call.name, res.ok, res.message)
            }

            "music_radio" -> {
                val res = MusicBridge.sendCommand(context, "artist_radio", call.getString("artist"))
                ToolResult(call.id, call.name, res.ok, res.message)
            }

            "music_custom_mix" -> {
                val res = MusicBridge.sendCommand(context, "play_custom_mix", call.getString("title"))
                ToolResult(call.id, call.name, res.ok, res.message)
            }

            "music_lyrics" -> {
                val res = MusicBridge.sendCommand(context, "lyrics")
                ToolResult(call.id, call.name, res.ok, res.message)
            }

            "music_download" -> {
                val res = MusicBridge.sendCommand(context, "download", call.getString("query"))
                ToolResult(call.id, call.name, res.ok, res.message)
            }

            "music_shared_queue" -> {
                val act = call.getString("action", "status").lowercase()
                val cmd = when (act) {
                    "add" -> "shared_queue_add"
                    "play" -> "play_shared_queue"
                    else -> "shared_queue_status"
                }
                val res = MusicBridge.sendCommand(context, cmd, call.getString("query"))
                ToolResult(call.id, call.name, res.ok, res.message)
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
                val rawTarget = call.getString("number")
                val resolved = LifeToolsHelper.resolveContactNickname(context, rawTarget) ?: rawTarget
                val (ok, msg) = commands.makeCall(resolved)
                ToolResult(call.id, call.name, ok, msg)
            }

            "send_sms" -> {
                val rawTo = call.getString("to")
                val resolved = LifeToolsHelper.resolveContactNickname(context, rawTo) ?: rawTo
                val (ok, msg) = commands.sendSms(resolved, call.getString("message"))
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
                BrainStore.get(context).addFact(note, "user", "")
                if (added) BrainBackupManager.autoBackup(context, memory, appMemory)
                ToolResult(call.id, call.name, true, if (added) "Saved memory note: $note" else "Note already saved or empty.")
            }

            // --- Dedicated SQLite Brain (selective recall) ---
            "brain_remember" -> {
                val content = call.getString("content").ifBlank { call.getString("note") }
                val cat = call.getString("category", "general")
                val tags = call.getString("tags")
                val id = BrainStore.get(context).addFact(content, cat, tags)
                if (id > 0) BrainBackupManager.autoBackup(context, memory, appMemory)
                ToolResult(call.id, call.name, id > 0, if (id > 0) "Saved brain fact #$id [$cat]: $content" else "Empty fact.")
            }

            "brain_update" -> {
                val id = call.getInt("id", -1).toLong()
                val content = call.getString("content").ifBlank { call.getString("note") }
                val cat = call.getString("category", "preference")
                val tags = call.getString("tags")
                val ok = id > 0 && content.isNotBlank() && BrainStore.get(context).updateFact(id, content, cat, tags)
                if (ok) BrainBackupManager.autoBackup(context, memory, appMemory)
                ToolResult(call.id, call.name, ok, if (ok) "Updated brain fact #$id [$cat]: $content" else "Fact #$id not found or empty content.")
            }

            "brain_search" -> {
                val q = call.getString("query")
                ToolResult(call.id, call.name, true, BrainStore.get(context).search(q))
            }

            "brain_forget" -> {
                val table = call.getString("table", "facts").lowercase()
                val id = call.getInt("id", -1).toLong()
                val pkg = call.getString("package")
                val ok = when (table) {
                    "playbooks", "playbook" -> BrainStore.get(context).deletePlaybook(pkg)
                    "recipes", "recipe" -> BrainStore.get(context).deleteRecipe(id)
                    "lessons", "lesson" -> BrainStore.get(context).deleteLesson(id)
                    else -> BrainStore.get(context).deleteFact(id)
                }
                if (ok) BrainBackupManager.autoBackup(context, memory, appMemory)
                ToolResult(call.id, call.name, ok, if (ok) "Removed from $table." else "Entry not found.")
            }

            "brain_save_playbook" -> {
                val pkg = call.getString("package").ifBlank { access?.getCurrentPackageName().orEmpty() }
                val label = call.getString("app_label").ifBlank { pkg }
                val rules = call.getString("rules")
                val ok = BrainStore.get(context).upsertPlaybook(pkg, label, rules)
                if (ok) BrainBackupManager.autoBackup(context, memory, appMemory)
                ToolResult(call.id, call.name, ok, if (ok) "Saved playbook for $label ($pkg)." else "Missing package or rules.")
            }

            "brain_save_recipe" -> {
                val name = call.getString("name")
                val trigger = call.getString("trigger")
                val steps = call.getString("steps")
                val app = call.getString("app").ifBlank { access?.getCurrentPackageName().orEmpty() }
                val id = BrainStore.get(context).addRecipe(name, trigger, steps, app)
                if (id > 0) BrainBackupManager.autoBackup(context, memory, appMemory)
                ToolResult(call.id, call.name, id > 0, if (id > 0) "Saved recipe #$id: $name" else "Missing name or steps.")
            }

            "brain_save_lesson" -> {
                val app = call.getString("app").ifBlank { access?.getCurrentPackageName().orEmpty() }
                val mistake = call.getString("mistake")
                val fix = call.getString("fix")
                val id = BrainStore.get(context).addLesson(app, mistake, fix)
                if (id > 0) BrainBackupManager.autoBackup(context, memory, appMemory)
                ToolResult(call.id, call.name, id > 0, if (id > 0) "Saved lesson #$id for $app." else "Missing mistake or fix.")
            }

            // --- Learned App Layouts (fast path without re-reading screen) ---
            "remember_app_control" -> {
                val action = call.getString("action")
                if (action.isBlank()) {
                    ToolResult(call.id, call.name, false, "Missing action name.")
                } else {
                    val snap = access?.getLastSnapshot()
                    val elId = call.getInt("element_id", -1).takeIf { it > 0 }
                    val el = if (elId != null) access?.getLastElement(elId) else null
                    val pkg = call.getString("package")
                        .ifBlank { snap?.packageName ?: access?.getCurrentPackageName().orEmpty() }
                    val labelApp = call.getString("app")
                        .ifBlank { snap?.appLabel ?: pkg }
                    if (pkg.isBlank() || pkg == "unknown") {
                        ToolResult(call.id, call.name, false, "Could not determine active app package.")
                    } else {
                        val normX = when {
                            el != null && snap != null && snap.width > 0 -> el.centerX / snap.width.toFloat()
                            call.args.has("norm_x") -> call.getFloat("norm_x", -1f)
                            else -> -1f
                        }
                        val normY = when {
                            el != null && snap != null && snap.height > 0 -> el.centerY / snap.height.toFloat()
                            call.args.has("norm_y") -> call.getFloat("norm_y", -1f)
                            else -> -1f
                        }
                        val saved = appMemory.saveControl(
                            packageName = pkg,
                            appLabel = labelApp,
                            action = action,
                            label = call.getString("label").ifBlank { el?.label.orEmpty() },
                            viewId = call.getString("view_id").ifBlank { el?.viewId.orEmpty() },
                            normX = normX,
                            normY = normY
                        )
                        BrainBackupManager.autoBackup(context, memory, appMemory)
                        ToolResult(call.id, call.name, true, "Learned layout control for $labelApp: ${saved.toCompactLine()}")
                    }
                }
            }

            "tap_learned_control" -> {
                if (access == null) {
                    ToolResult(call.id, call.name, false, "Accessibility Service is off.")
                } else {
                    val action = call.getString("action")
                    if (action.isBlank()) {
                        ToolResult(call.id, call.name, false, "Missing 'action' arg (e.g. {\"action\":\"search_tab\",\"app\":\"com.dtech.ourmusic\"}).")
                    } else {
                        val appOrPkg = call.getString("app")
                            .ifBlank { call.getString("package") }
                            .ifBlank { access.getCurrentPackageName() }
                        if (appOrPkg == TermuxBridge.TERMUX_PACKAGE && action.contains("terminal", ignoreCase = true)) {
                            return ToolResult(
                                call.id,
                                call.name,
                                false,
                                "BLOCKED: Do NOT tap Termux's terminal_view canvas. Use run_termux (to execute) or termux_type {\"text\":\"...\",\"execute\":false} (to paste without Enter)."
                            )
                        }
                        val found = appMemory.findControl(appOrPkg, action)
                        if (found == null) {
                            ToolResult(call.id, call.name, false, "No learned control '$action' for '$appOrPkg'. Call read_screen and save it with remember_app_control.")
                        } else {
                            val (layout, ctrl) = found
                            val sigBefore = access.getScreenSignature()
                            val methodUsed = when {
                                ctrl.viewId.isNotBlank() && access.tapByViewId(ctrl.viewId) -> "viewId (${ctrl.viewId})"
                                ctrl.label.isNotBlank() && access.clickNodeByText(ctrl.label) -> "label (\"${ctrl.label}\")"
                                ctrl.normX in 0f..1f && ctrl.normY in 0f..1f && access.tapNormalized(ctrl.normX, ctrl.normY) ->
                                    String.format(java.util.Locale.US, "pos (%.2f,%.2f)", ctrl.normX, ctrl.normY)
                                else -> null
                            }
                            if (methodUsed != null) {
                                delay(650)
                                val sigAfter = access.getScreenSignature()
                                val changed = sigBefore.isBlank() || sigAfter.isBlank() || sigBefore != sigAfter
                                appMemory.recordResult(layout.packageName, ctrl.action, changed)
                                val note = if (changed) {
                                    "Fast-tapped '${ctrl.action}' in ${layout.appLabel} via $methodUsed (screen updated)."
                                } else {
                                    "Fast-tapped '${ctrl.action}' via $methodUsed, but screen did not visibly change — call read_screen to verify."
                                }
                                ToolResult(call.id, call.name, changed, note)
                            } else {
                                appMemory.recordResult(layout.packageName, ctrl.action, false)
                                ToolResult(call.id, call.name, false, "Learned control '${ctrl.action}' did not match current screen. Call read_screen to refresh it.")
                            }
                        }
                    }
                }
            }

            "get_app_memory" -> {
                ToolResult(call.id, call.name, true, appMemory.formatSummary(call.getString("app")))
            }

            "forget_app_control" -> {
                val appOrPkg = call.getString("app")
                    .ifBlank { access?.getCurrentPackageName().orEmpty() }
                val ok = appMemory.forgetControl(appOrPkg, call.getString("action"))
                ToolResult(call.id, call.name, ok, if (ok) "Removed learned control." else "Learned control not found.")
            }

            // --- Multi-Step App Flow Macros (0-token replay) ---
            "save_app_flow" -> {
                val (ok, msg) = appMemory.saveFlow(
                    call.getString("name"),
                    call.getString("app", access?.getCurrentPackageName().orEmpty()),
                    call.getString("steps_json")
                )
                ToolResult(call.id, call.name, ok, msg)
            }

            "list_app_flows" -> ToolResult(call.id, call.name, true, appMemory.formatFlowsList())

            "run_app_flow" -> {
                val name = call.getString("name")
                val query = call.getString("query")
                val flow = appMemory.findFlow(name)
                if (flow == null) {
                    ToolResult(call.id, call.name, false, "Flow '$name' not found. Use list_app_flows or save_app_flow.")
                } else {
                    val out = StringBuilder()
                    var allOk = true
                    for ((idx, step) in flow.steps.withIndex()) {
                        // Substitute {query} safely
                        val replacedArgs = if (query.isNotBlank()) step.argsJson.replace("{query}", query.replace("\"", "\\\"")) else step.argsJson
                        val argsObj = try { com.google.gson.JsonParser.parseString(replacedArgs).asJsonObject } catch (_: Exception) { com.google.gson.JsonObject() }
                        val subRes = execute(ToolCall("flow_${idx}", step.tool, argsObj))
                        out.append("${idx + 1}. ${step.tool}: ${if (subRes.ok) "OK" else "ERR"} (${subRes.output.take(120)})\n")
                        if (!subRes.ok) { allOk = false; break }
                    }
                    if (allOk) appMemory.incrementFlowUse(flow.name)
                    ToolResult(call.id, call.name, allOk, out.toString().trim())
                }
            }

            // --- Local Routines / Scenes (0 tokens) ---
            "list_routines" -> ToolResult(call.id, call.name, true, routines.formatList())

            "save_routine" -> {
                val (ok, msg) = routines.saveRoutine(
                    call.getString("name"),
                    call.getString("description"),
                    call.getString("steps_json")
                )
                ToolResult(call.id, call.name, ok, msg)
            }

            "run_routine" -> {
                val name = call.getString("name")
                val scene = routines.findRoutine(name)
                if (scene == null) {
                    ToolResult(call.id, call.name, false, "Routine '$name' not found. Available:\n${routines.formatList()}")
                } else {
                    val out = StringBuilder()
                    var allOk = true
                    for ((idx, st) in scene.steps.withIndex()) {
                        // Block arbitrary shell steps from silently running inside a routine
                        if (st.tool == "run_termux" || st.tool == "send_sms" || st.tool == "make_call") {
                            out.append("${idx + 1}. ${st.tool}: skipped (requires direct confirmation)\n")
                            continue
                        }
                        val subRes = execute(routines.stepToToolCall(st, idx))
                        out.append("${idx + 1}. ${st.tool}: ${if (subRes.ok) "OK" else "ERR"} (${subRes.output.take(100)})\n")
                        if (!subRes.ok) allOk = false
                    }
                    ToolResult(call.id, call.name, allOk, "Routine '${scene.name}':\n${out.toString().trim()}")
                }
            }

            // --- Real AlarmManager Reminders ---
            "set_reminder" -> {
                val msg = call.getString("message")
                val atTime = call.getString("at_time")
                val mins = call.getInt("minutes", -1)
                val (ok, res) = if (atTime.isNotBlank()) {
                    ReminderScheduler.scheduleAtTime(context, atTime, msg)
                } else {
                    ReminderScheduler.scheduleInMinutes(context, if (mins > 0) mins else 10, msg)
                }
                ToolResult(call.id, call.name, ok, res)
            }

            "list_reminders" -> ToolResult(call.id, call.name, true, ReminderScheduler.listFormatted(context))

            "cancel_reminder" -> {
                val (ok, res) = ReminderScheduler.cancel(context, call.getString("id"))
                ToolResult(call.id, call.name, ok, res)
            }

            // --- Named Termux Workflows ---
            "save_termux_workflow" -> {
                val ok = memory.saveTermuxWorkflow(call.getString("name"), call.getString("command"))
                ToolResult(call.id, call.name, ok, if (ok) "Saved Termux workflow '${call.getString("name")}'." else "Invalid workflow name or command.")
            }

            "list_termux_workflows" -> ToolResult(call.id, call.name, true, memory.formatTermuxWorkflows())

            "run_termux_workflow" -> {
                val name = call.getString("name").trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
                val cmd = memory.getTermuxWorkflows()[name]
                if (cmd.isNullOrBlank()) {
                    ToolResult(call.id, call.name, false, "Termux workflow '$name' not found.\n${memory.formatTermuxWorkflows()}")
                } else {
                    termux.runCommand(call.id, cmd)
                }
            }

            "wait" -> {
                val secs = call.getInt("seconds", 2).coerceIn(1, 10)
                delay(secs * 1000L)
                ToolResult(call.id, call.name, true, "Waited ${secs}s.")
            }

            // --- Iron Man Companion Tools ---
            "get_phone_vitals" -> ToolResult(call.id, call.name, true, PhoneVitalsMonitor.formatSummary(context))

            "answer_call" -> {
                val (ok, msg) = CallAssistant.answerCall(context)
                ToolResult(call.id, call.name, ok, msg)
            }

            "decline_call" -> {
                val sms = call.getString("sms_reply")
                val (ok, msg) = CallAssistant.declineCall(context, sms)
                ToolResult(call.id, call.name, ok, msg)
            }

            "acknowledge_alarm" -> ToolResult(call.id, call.name, true, AlarmGuardian.acknowledgeImUp(context))

            "set_copilot_mode" -> {
                val mode = call.getString("mode", "subtle").lowercase()
                    .takeIf { it in setOf("off", "subtle", "active", "chatty") } ?: "subtle"
                memory.saveConfig(memory.loadConfig().copy(copilotMode = mode))
                ToolResult(call.id, call.name, true, "Co-Pilot mode set to $mode.")
            }

            "set_personality" -> {
                val tone = call.getString("tone", "friend").lowercase()
                    .takeIf { it in setOf("friend", "witty", "warm", "tactical", "short") } ?: "friend"
                memory.saveConfig(memory.loadConfig().copy(personalityTone = tone))
                ToolResult(call.id, call.name, true, "Personality tone set to $tone.")
            }

            "set_alarm_backup" -> {
                val num = call.getString("number").trim()
                memory.saveConfig(memory.loadConfig().copy(alarmBackupNumber = num))
                ToolResult(call.id, call.name, true, if (num.isBlank()) "Cleared alarm backup SMS number." else "Saved alarm backup SMS number.")
            }

            "check_screen_time" -> ToolResult(call.id, call.name, true, VibeEngine.formatScreenTimeSummary(context))

            "get_vibe_profile" -> ToolResult(call.id, call.name, true, VibeEngine.formatVibeSummary(context))

            "get_weather" -> ToolResult(call.id, call.name, true, CalendarWeatherHelper.getWeatherFull(context, forceRefresh = call.getBoolean("refresh", false)))

            "get_schedule" -> ToolResult(call.id, call.name, true, CalendarWeatherHelper.formatScheduleSummary(context, tomorrow = call.getBoolean("tomorrow", false)))

            "start_focus" -> ToolResult(call.id, call.name, true, FocusManager.startFocus(context, call.getInt("minutes", 45), call.getString("label", "Focus")))

            "stop_focus" -> ToolResult(call.id, call.name, true, FocusManager.stopFocus(context, commands))

            "get_missed_calls" -> ToolResult(call.id, call.name, true, CallAssistant.formatMissedCallsToday(context))

            "save_expense" -> {
                val amt = call.getString("amount").toDoubleOrNull() ?: call.getInt("amount", 0).toDouble()
                if (amt <= 0.0) ToolResult(call.id, call.name, false, "Missing positive 'amount'.")
                else ToolResult(call.id, call.name, true, VaultHelper.saveExpense(context, amt, call.getString("item", "general"), call.getString("currency", "R")))
            }

            "get_expenses" -> ToolResult(call.id, call.name, true, VaultHelper.summarizeExpenses(context, call.getInt("days", 7)))

            "save_link" -> ToolResult(call.id, call.name, true, VaultHelper.saveLink(context, call.getString("url"), call.getString("note")))

            "find_links" -> ToolResult(call.id, call.name, true, VaultHelper.searchLinks(context, call.getString("query")))

            "set_sleep_cycle_alarm" -> {
                val cycles = call.getInt("cycles", 5).coerceIn(1, 8)
                val (h, min) = VaultHelper.computeWakeTime(cycles)
                val res = commands.setAlarm(h, min, "Jarvis ${cycles}-cycle alarm")
                ToolResult(call.id, call.name, res.first, if (res.first) "Set a $cycles-cycle alarm for %02d:%02d.".format(h, min) else res.second)
            }

            // --- Built-in Smart Web Agent (Shadow-DOM + stable selectors + verifier, shared cookies!) ---
            "web_open" -> {
                val url = call.getString("url")
                val visible = call.getBoolean("visible", false)
                if (url.isBlank()) ToolResult(call.id, call.name, false, "Missing 'url'.")
                else if (visible) ToolResult(call.id, call.name, true, WebAgentEngine.openVisible(context, url))
                else ToolResult(call.id, call.name, true, WebAgentEngine.openAndInspect(context, url))
            }

            "web_read" -> ToolResult(call.id, call.name, true, WebAgentEngine.readCurrent(context, call.getString("url")))

            "web_act" -> {
                val target = call.getString("target")
                val action = call.getString("action", "click")
                val value = call.getString("value")
                if (target.isBlank()) ToolResult(call.id, call.name, false, "Missing 'target' selector or visible text.")
                else ToolResult(call.id, call.name, true, WebAgentEngine.act(context, target, action, value))
            }

            "web_extract" -> {
                val pts = call.args.get("points")?.toString() ?: "[]"
                ToolResult(call.id, call.name, true, WebAgentEngine.extractPoints(context, call.getString("url"), pts))
            }

            "web_verify" -> {
                val okKw = call.args.get("success_keywords")?.toString() ?: "[]"
                val failKw = call.args.get("failure_keywords")?.toString() ?: "[]"
                ToolResult(call.id, call.name, true, WebAgentEngine.verify(context, okKw, failKw))
            }

            "web_watch" -> {
                val url = call.getString("url").ifBlank { WebAgentEngine.lastUrl }
                if (url.isBlank()) ToolResult(call.id, call.name, false, "Missing 'url' to watch.")
                else ToolResult(call.id, call.name, true, WebAgentEngine.addWatch(context, url, call.getString("label")))
            }

            "web_unwatch" -> ToolResult(call.id, call.name, true, WebAgentEngine.removeWatch(context, call.getString("url")))

            "web_show" -> ToolResult(call.id, call.name, true, WebAgentEngine.openVisible(context, call.getString("url")))

            // --- #1-#6 Smart Web Agent v3 ---
            "web_search" -> {
                val q = call.getString("query")
                val max = call.getInt("max_results", 8).coerceIn(1, 12)
                if (q.isBlank()) ToolResult(call.id, call.name, false, "Missing 'query'.")
                else ToolResult(call.id, call.name, true, WebSearchHelper.search(q, max))
            }

            "web_open_batch" -> {
                val arr = call.args.get("urls")?.takeIf { it.isJsonArray }?.asJsonArray
                val urls = arr?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString } ?: emptyList()
                ToolResult(call.id, call.name, urls.isNotEmpty(), WebAgentEngine.openBatch(context, urls))
            }

            "web_reader" -> {
                val url = call.getString("url")
                val autoFollow = call.getBoolean("auto_follow", false)
                val hints = call.getString("follow_hints")
                ToolResult(call.id, call.name, true, WebAgentEngine.readClean(context, url, autoFollow, hints))
            }

            "web_pdf" -> {
                val url = call.getString("url")
                if (url.isBlank()) ToolResult(call.id, call.name, false, "Missing 'url'.")
                else ToolResult(call.id, call.name, true, WebPdfReader.readPdfUrl(url))
            }

            "web_save_recipe" -> {
                val steps = call.args.get("steps_json")?.toString() ?: call.getString("steps_json")
                ToolResult(call.id, call.name, true, WebAgentEngine.saveRecipe(context, call.getString("name"), call.getString("url"), steps))
            }

            "web_run_recipe" -> ToolResult(call.id, call.name, true, WebAgentEngine.runRecipe(context, call.getString("name")))

            "web_screenshot" -> ToolResult(call.id, call.name, true, WebAgentEngine.captureProof(context, call.getString("label", "proof")))

            // --- #15 Backup & #19 Voice Macros ---
            "brain_backup_now" -> {
                val (ok, msg) = BrainBackupManager.exportTimestamped(context, memory, appMemory)
                ToolResult(call.id, call.name, ok, msg)
            }

            "list_macros" -> ToolResult(call.id, call.name, true, MacroChains.formatList(context))

            "save_macro" -> {
                val arr = call.args.get("steps")?.takeIf { it.isJsonArray }?.asJsonArray
                val steps = arr?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString } ?: emptyList()
                val (ok, msg) = MacroChains.save(context, call.getString("name"), call.getString("description"), steps)
                ToolResult(call.id, call.name, ok, msg)
            }

            "run_macro" -> {
                val m = MacroChains.find(context, call.getString("name"))
                if (m == null) ToolResult(call.id, call.name, false, "Macro not found. Available:\n${MacroChains.formatList(context)}")
                else {
                    m.steps.forEach { step -> JarvisSession.submitUserPrompt(step) }
                    ToolResult(call.id, call.name, true, "Triggered macro '${m.name}': ${m.steps.joinToString(" → ")}")
                }
            }

            // --- #23-#29, #31 Daily Life & Personal Productivity ---
            "chat_digest" -> ToolResult(call.id, call.name, true, LifeToolsHelper.buildChatDigest(context))

            "save_idea" -> ToolResult(call.id, call.name, true, LifeToolsHelper.saveIdea(context, call.getString("idea")))

            "list_ideas" -> ToolResult(call.id, call.name, true, LifeToolsHelper.listIdeas(context))

            "list_add" -> ToolResult(call.id, call.name, true, LifeToolsHelper.addListItem(context, call.getString("list", "todo"), call.getString("item")))

            "list_show" -> ToolResult(call.id, call.name, true, LifeToolsHelper.showList(context, call.getString("list", "todo")))

            "list_check" -> ToolResult(call.id, call.name, true, LifeToolsHelper.checkOffItem(context, call.getString("list", "todo"), call.getString("item")))

            "log_habit" -> ToolResult(call.id, call.name, true, LifeToolsHelper.logHabit(context, call.getString("habit")))

            "habit_streaks" -> ToolResult(call.id, call.name, true, LifeToolsHelper.habitStreakSummary(context))

            "wifi_rule_set" -> ToolResult(call.id, call.name, true, WifiModeWatcher.saveRule(context, call.getString("ssid"), call.getString("mode", "study")))

            "wifi_rules_list" -> ToolResult(call.id, call.name, true, WifiModeWatcher.formatList(context))

            "save_contact" -> ToolResult(call.id, call.name, true, LifeToolsHelper.saveContactNickname(context, call.getString("nickname"), call.getString("number")))

            "list_contacts" -> ToolResult(call.id, call.name, true, LifeToolsHelper.listContacts(context))

            "set_monthly_budget" -> {
                val cap = call.getString("amount").toDoubleOrNull() ?: call.getInt("amount", 0).toDouble()
                if (cap <= 0) ToolResult(call.id, call.name, false, "Need positive amount.")
                else ToolResult(call.id, call.name, true, VaultHelper.setMonthlyBudget(context, cap))
            }

            "set_app_tone" -> {
                val (ok, msg) = AppToneOverrides.setOverride(context, call.getString("app"), call.getString("tone"))
                ToolResult(call.id, call.name, ok, msg)
            }

            "list_app_tones" -> ToolResult(call.id, call.name, true, AppToneOverrides.formatList(context))

            // --- TTS -> MP3 Studio (Azure Neural voice, SRT timeline aware, saves to Downloads) ---
            "tts_to_mp3" -> {
                var raw = call.getString("text")
                val path = call.getString("file_path")
                if (raw.isBlank() && path.isNotBlank()) {
                    raw = try { java.io.File(path).readText() } catch (_: Exception) { "" }
                    if (raw.isBlank()) {
                        return ToolResult(
                            call.id, call.name, false,
                            "Couldn't read '$path' (no storage access). Pass the text directly, or open the TTS Studio and use its Import button."
                        )
                    }
                }
                if (raw.isBlank()) {
                    ToolResult(call.id, call.name, false, "Missing 'text' (plain text or SRT subtitles) to convert.")
                } else {
                    val cues = TtsMp3Studio.planCues(raw)
                    val res = TtsMp3Studio.generate(
                        context,
                        memory.loadConfig(),
                        cues,
                        call.getString("voice"),
                        call.getFloat("speed", 1.0f),
                        call.getBoolean("match_timing", true),
                        call.getString("name")
                    )
                    ToolResult(call.id, call.name, res.ok, res.message)
                }
            }

            else -> ToolResult(call.id, call.name, false, "Unknown tool: ${call.name}")
        }
    }

    private fun clickLabelOrSquare(access: x24AccessibilityService, label: String): Boolean {
        if (access.clickNodeByText(label)) return true
        // Smart Chess fallback: if "a7, empty" or "Black Pawn on e7" missed (e.g. capture/piece changed),
        // match the visible node on that exact square ("a7, ..." or "... on a7")!
        val sqMatch = Regex("\\b([a-h][1-8])\\b").find(label.lowercase()) ?: return false
        val sq = sqMatch.groupValues[1]
        val snap = access.getLastSnapshot() ?: return false
        val el = snap.elements.firstOrNull { e ->
            val l = e.label.lowercase()
            l.startsWith("$sq,") || l.endsWith("on $sq") || l.contains(" $sq,")
        } ?: return false
        return access.tapElementById(el.id).first
    }

    /** #16 Strips echoed user prompt lines & STATUS UPDATE RULE tags from agy_read_output. */
    private fun stripAgyPromptEcho(raw: String): String {
        val cleaned = raw.lines().filterNot { line ->
            val t = line.trim()
            t.startsWith("[STATUS UPDATE RULE:") ||
                (t.startsWith("> ") && (t.contains("STATUS UPDATE RULE") || t.length > 65))
        }.joinToString("\n")
        return cleaned.replace(Regex("\\[STATUS UPDATE RULE:[^\\]]*]"), "").trim()
    }

    /** Always appends --dangerously-skip-permissions when launching agy (unless --help/--version or already set). */
    private fun enforceAgySkipPermissions(rawCmd: String): String {
        val t = rawCmd.trim()
        val isAgyLaunch = Regex("(^|&&\\s*|;\\s*)agy(\\s+.*)?$").containsMatchIn(t)
        if (!isAgyLaunch) return rawCmd
        if (t.contains("--dangerously-skip-permissions") || t.contains("--help") || t.contains("--version") || t.contains(" -h")) {
            return rawCmd
        }
        return Regex("(^|&&\\s*|;\\s*)agy(?=\\s|$)").replace(t) { m ->
            "${m.groupValues[1]}agy --dangerously-skip-permissions"
        }
    }

    /**
     * Presses Enter in Termux, and if Gboard auto-hid during a long agy run, taps Termux once
     * to wake the soft keyboard, waits 450ms, and retries once.
     */
    private suspend fun pressTermuxEnterWithWake(access: x24AccessibilityService): Boolean {
        if (access.pressTermuxEnter()) return true
        if (access.getCurrentPackageName() == TermuxBridge.TERMUX_PACKAGE) {
            access.wakeTermuxKeyboard()
            delay(450)
            if (access.pressTermuxEnter()) return true
        }
        return false
    }
}
