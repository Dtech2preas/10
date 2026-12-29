package com.jonas.x24.agent

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.jonas.x24.commands.CommandManager
import com.jonas.x24.services.AgentForegroundService
import com.jonas.x24.services.x24AccessibilityService
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

interface AgentListener {
    fun onStatus(status: String, running: Boolean)
    fun onAddItem(item: TimelineItem)
    fun onUpdateItem(item: TimelineItem)
    suspend fun onRequestConfirmation(cardId: String, request: ConfirmationRequest): Boolean
    fun onSpeak(text: String, expectReply: Boolean = false)
}

/**
 * Multi-step Observe -> Think -> Confirm -> Act -> Re-observe agent loop.
 * Transparent, cancellable, and bound to a visible foreground notification.
 */
class AgentOrchestrator(
    private val context: Context,
    private val memory: LocalMemoryStore,
    private val appMemory: AppMemoryStore,
    private val client: AgentClient,
    private val commands: CommandManager,
    private val termux: TermuxBridge,
    private val listener: AgentListener
) {
    private val tools = ToolRegistry(context, commands, termux, memory, appMemory)
    private val conversationHistory = JsonArray()

    @Volatile
    private var activeJob: Job? = null

    fun clearHistory() {
        while (conversationHistory.size() > 0) conversationHistory.remove(0)
    }

    fun cancelActiveRun(stopService: Boolean = true) {
        client.cancelInFlight()
        activeJob?.cancel()
        if (stopService) {
            AgentForegroundService.stop(context)
            listener.onStatus("Stopped", false)
        }
    }

    suspend fun runTurn(
        userText: String,
        attachScreenshot: Boolean = false,
        preloadedScreenshotBase64: String? = null
    ) = coroutineScope {
        val myJob = currentCoroutineContext()[Job]
        activeJob = myJob
        AgentForegroundService.onStopRequested = { cancelActiveRun(stopService = true) }

        val config = memory.loadConfig()
        val msgId = UUID.randomUUID().toString()
        val hasShot = attachScreenshot || !preloadedScreenshotBase64.isNullOrBlank()
        listener.onAddItem(TimelineItem.UserMessage(msgId, userText, hasShot))
        DiagnosticLog.log("USER", "$userText${if (hasShot) " [image]" else ""}")
        VibeEngine.observeUserMessage(context, userText)
        if (CompanionEngine.lastCopilotPkg.isNotEmpty() && (System.currentTimeMillis() - CompanionEngine.lastCopilotOfferAt) < 90_000L) {
            val lowU = userText.lowercase()
            val engaged = !(lowU in setOf("no", "nope", "nah", "ignore", "shut up", "stop", "nevermind"))
            VibeEngine.recordCopilotFeedback(context, CompanionEngine.lastCopilotPkg, engaged)
        }

        // Append user message to short-term conversation
        conversationHistory.add(JsonObject().apply {
            addProperty("role", "user")
            addProperty("content", userText)
        })
        trimHistory(8)

        var pendingScreenshot: String? = preloadedScreenshotBase64
        if (pendingScreenshot == null && attachScreenshot) {
            listener.onStatus("Capturing screen...", true)
            pendingScreenshot = x24AccessibilityService.instance?.takeScreenshotBase64()
        }

        fun effectiveLimit(cfg: AgentConfig): Int = when {
            cfg.maxSteps == 0 -> 500
            cfg.realtimeMode -> maxOf(cfg.maxSteps.coerceIn(1, 250), 250)
            else -> cfg.maxSteps.coerceIn(1, 250)
        }

        var step = 1
        var hitLimit = false
        var lastSnapshot: ScreenSnapshot? = null
        var ghostNudgeCount = 0
        var agyNudgeCount = 0
        var lastToolWasAgySend = false
        val ghostActionRegex = Regex(
            "(let(?:'s|\\s+me)\\s+(?:read|check|wait|watch|play|tap|open|grab|take|start|verify)|" +
                "i(?:'ll|\\s+will|\\s+am|'m)\\s+(?:also\\s+|just\\s+|now\\s+)?(?:read|check|wait|watch|play|tap|open|grab|take|start|re-?enter|reopen|resum|verif|mov|run|send|pull|let\\s+it\\s+finish|report\\s+back|install)|" +
                "\\b(?:waiting\\s+for|watching\\s+for|capturing|opening\\s+\\w+|re-?reading|starting\\s+the|checking\\s+the|resuming\\s+the|installing\\s+now|updating\\s+the|going\\s+to\\s+re-?enter|going\\s+to\\s+open|going\\s+to\\s+check|going\\s+to\\s+play|is\\s+on\\s+the\\s+board)\\b|" +
                "\\bplaying\\s+[a-hKQRNBO1-8])",
            RegexOption.IGNORE_CASE
        )
        val ghostFalsePositiveRegex = Regex(
            "(is\\s+now\\s+playing|is\\s+playing\\s+now|it(?:'|’)?s\\s+playing|playing\\s+now|done\\s+[—–-]|now\\s+playing\\s+on|enjoy\\s+the|queued\\s+in|i\\s+can\\s+reopen|if\\s+you\\s+want|tell\\s+me\\s+the)",
            RegexOption.IGNORE_CASE
        )

        try {
            while (true) {
                currentCoroutineContext().ensureActive()

                // Always read fresh config so tool updates like set_realtime_mode take effect immediately!
                val stepConfig = memory.loadConfig()
                val maxSteps = effectiveLimit(stepConfig)
                if (step > maxSteps) {
                    hitLimit = true
                    break
                }
                GoalManager.markProgress(context)

                val statusMsg = "Step $step/$maxSteps — Observing..."
                listener.onStatus(statusMsg, true)
                AgentForegroundService.startOrUpdate(context, statusMsg)

                val access = x24AccessibilityService.instance
                if (access != null) {
                    x24AccessibilityService.setRealtimeMode(stepConfig.realtimeMode)
                }
                val recentChanges = access?.peekRecentChangesForPrompt(maxItems = 3).orEmpty()
                val screenSummary = when {
                    access == null -> "(Accessibility Service is disabled — screen layout unavailable.)"
                    stepConfig.autoReadScreen -> access.captureSnapshotOrDiff(
                        maxNodes = x24AccessibilityService.DEFAULT_MAX_NODES,
                        forceFull = (step == 1)
                    )
                    else -> "(Screen auto-read is turned off.)"
                }
                lastSnapshot = access?.getLastSnapshot()

                val thinkingMsg = "Step $step/$maxSteps — Thinking..."
                listener.onStatus(thinkingMsg, true)
                AgentForegroundService.startOrUpdate(context, thinkingMsg)

                val activePkg = lastSnapshot?.packageName
                    ?: access?.getCurrentPackageName().orEmpty()
                val appLayoutMemory = if (activePkg.isNotBlank() && activePkg != "unknown") {
                    appMemory.formatForAppPrompt(activePkg)
                } else ""

                // #20 + #21 Dedicated Chess board state parser & auto game-over completion
                val chessSnapshot = access?.getLastSnapshot()
                val gameOverReason = ChessBoardParser.detectGameOver(chessSnapshot)
                if (gameOverReason != null && stepConfig.realtimeMode) {
                    memory.saveConfig(stepConfig.copy(realtimeMode = false))
                    x24AccessibilityService.setRealtimeMode(false)
                    if (GoalManager.load(context).active) {
                        GoalManager.completeGoal(context, "Chess game ended: $gameOverReason")
                    }
                    DiagnosticLog.log("CHESS", "Auto-paused Real-Time & completed Goal (game over: $gameOverReason)")
                }
                val chessExtra = ChessBoardParser.formatForPrompt(chessSnapshot)
                val effectiveScreenSummary = if (chessExtra.isNotEmpty()) "$screenSummary\n$chessExtra" else screenSummary

                val goalPrompt = GoalManager.formatForPrompt(context)
                val agyModePrompt = GoalManager.formatAgyModePrompt(context, activePkg)
                val confirmModeLine = if (!stepConfig.confirmSensitive) {
                    "CONFIRM_MODE=AUTO (important confirmations are OFF — execute ALL actions, installs, and missing-package fixes automatically to completion without asking permission!)"
                } else {
                    "CONFIRM_MODE=ASK (confirm sensitive actions before running)."
                }
                // #31 Per-app & headphones personality tone override
                val resolvedTone = AppToneOverrides.resolveTone(context, activePkg, stepConfig.personalityTone)
                val toneLine = when (resolvedTone) {
                    "friend" -> "PERSONALITY=BEST_FRIEND (talk like a real, unfiltered, funny, loyal best friend — natural banter, light teasing, playful mock-threats when appropriate, zero corporate stiffness!)."
                    "warm" -> "PERSONALITY=WARM (friendly, human, relaxed companion tone — natural contractions, genuine care)."
                    "tactical" -> "PERSONALITY=TACTICAL (crisp, sharp, composed like Iron Man's Jarvis — still witty, never robotic)."
                    "short" -> "PERSONALITY=SHORT (ultra-brief, punchy, minimum words)."
                    else -> "PERSONALITY=WITTY_FRIEND (alive, sharp, lightly sassy best-friend energy — playful teasing & banter, zero robotic filler)."
                }
                val brain = BrainStore.get(context)
                brain.migrateLegacyNotesIfNeeded(memory)
                val brainContext = brain.buildContextForTurn(activePkg, userText)
                val mergedNotes = listOf(confirmModeLine, toneLine, agyModePrompt, brainContext, goalPrompt)
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n")

                // #7 Streaming LLM -> Azure Neural TTS (SSE) when Azure Speech is active
                val useStreamingSpeech = stepConfig.voiceOut &&
                    stepConfig.provider == AiProvider.AZURE &&
                    stepConfig.ttsEngine == TtsEngine.AZURE_TTS &&
                    stepConfig.workerUrl.contains("/openai/v1")
                var streamedAnySentence = false
                var pendingStreamEnd = useStreamingSpeech
                if (useStreamingSpeech) {
                    JarvisSession.voice.beginStream(stepConfig, activePkg)
                }

                val response = client.step(
                    config = stepConfig,
                    history = conversationHistory,
                    screenSummary = effectiveScreenSummary,
                    deviceSummary = commands.getDeviceStatusSummary(),
                    memoryNotes = mergedNotes,
                    appLayoutMemory = appLayoutMemory,
                    screenshotBase64 = pendingScreenshot,
                    recentChanges = recentChanges,
                    onReplySentence = if (useStreamingSpeech) {
                        { sentence ->
                            streamedAnySentence = true
                            JarvisSession.voice.pushStreamSentence(sentence)
                        }
                    } else null
                )
                if (pendingStreamEnd) {
                    val expects = response.expectReply && (response.done || response.toolCalls.isEmpty())
                    JarvisSession.voice.endStream(
                        onFinished = if (expects) {
                            { if (!JarvisSession.isRunning) JarvisSession.requestAutoListen(false) }
                        } else null
                    )
                    pendingStreamEnd = false
                }
                pendingScreenshot = null

                // Dedicated Active Agy Session Mode enforcement:
                // Prevent Jarvis from chatting directly with the user instead of calling agy_send / agy_read_output!
                val activeAgyName = GoalManager.getActiveAgySession(context)
                val userLowTrim = userText.trim().lowercase()
                val looksNonAgy = userLowTrim in setOf("stop", "cancel", "nevermind", "never mind", "pause", "exit", "quit", "done", "bye", "ok", "okay") ||
                    userLowTrim.contains("stop agy") || userLowTrim.contains("exit agy") || userLowTrim.contains("leave session") ||
                    userLowTrim.startsWith("play ") || userLowTrim == "play" || userLowTrim.contains("volume") || userLowTrim.contains("brightness") ||
                    userLowTrim.contains("flashlight") || userLowTrim.contains("torch") || userLowTrim.contains("battery") || userLowTrim.contains("timer")
                val needsAgyEnforce = agyNudgeCount < 1 &&
                    step < maxSteps &&
                    activeAgyName.isNotEmpty() &&
                    activePkg == TermuxBridge.TERMUX_PACKAGE &&
                    response.toolCalls.isEmpty() &&
                    response.rawError == null &&
                    !looksNonAgy &&
                    (lastToolWasAgySend || !response.reply.contains("exited agy", ignoreCase = true))

                if (needsAgyEnforce) {
                    agyNudgeCount++
                    val reason = if (lastToolWasAgySend) {
                        "SYSTEM [AGY SESSION MODE '$activeAgyName']: You just ran agy_send, so DO NOT stop! Call agy_read_output {\"name\":\"$activeAgyName\",\"wait_seconds\":90} RIGHT NOW with done=false to watch agy's reply."
                    } else {
                        "SYSTEM [AGY SESSION MODE '$activeAgyName']: You just spoke to the user in plain text (tools=[]) instead of acting inside Termux! Remember: 'agy' is ANOTHER AI running in Termux. If the user asked you to tell/ask/chat/follow up/keep going or supervise, call agy_send {\"name\":\"$activeAgyName\",\"message\":\"...\"} or agy_read_output {\"name\":\"$activeAgyName\",\"wait_seconds\":90} RIGHT NOW (done=false)!"
                    }
                    DiagnosticLog.log("AGY", "Enforcing Agy Session Mode '$activeAgyName' (lastSend=$lastToolWasAgySend, reply=\"${response.reply.take(80)}\")")
                    conversationHistory.add(JsonObject().apply {
                        addProperty("role", "assistant")
                        addProperty("content", response.reply)
                    })
                    conversationHistory.add(JsonObject().apply {
                        addProperty("role", "user")
                        addProperty("content", reason)
                    })
                    trimHistory(8)
                    continue
                }

                // Hard enforcement: NEVER let Jarvis say it's acting/waiting/moving without emitting tool_calls,
                // and NEVER let it sit idle under an active continuous Goal!
                val activeGoal = GoalManager.load(context).active
                val asksUser = response.expectReply || response.reply.trimEnd().endsWith("?")
                val maxGhostNudges = if (activeGoal) 3 else 2
                val looksLikeGhostAction = ghostNudgeCount < maxGhostNudges &&
                    step < maxSteps &&
                    response.toolCalls.isEmpty() &&
                    !asksUser &&
                    response.rawError == null &&
                    !ghostFalsePositiveRegex.containsMatchIn(response.reply) &&
                    (ghostActionRegex.containsMatchIn(response.reply) || activeGoal)

                if (looksLikeGhostAction) {
                    ghostNudgeCount++
                    val nudgeReason = if (activeGoal && !ghostActionRegex.containsMatchIn(response.reply)) {
                        "SYSTEM: Your continuous Goal is STILL ACTIVE, so do NOT stop with tools=[] (even if waiting!). Emit the actual next tool_call NOW with done=false (e.g. wait_for_change if waiting for an opponent's turn, or tap_sequence to move), or call complete_goal ONLY if genuinely finished."
                    } else {
                        "SYSTEM: You claimed to act, wait, or move (\"${response.reply.take(120)}\"), but returned empty tool_calls! NEVER say without executing. Emit the actual tool_calls NOW with done=false (e.g. tap_sequence, open_app, read_screen, or wait_for_change), or state honestly if finished/blocked."
                    }
                    DiagnosticLog.log("AGENT", "Enforcing execution (empty tool_calls, nudge #$ghostNudgeCount): \"${response.reply.take(100)}\"")
                    conversationHistory.add(JsonObject().apply {
                        addProperty("role", "assistant")
                        addProperty("content", response.reply)
                    })
                    conversationHistory.add(JsonObject().apply {
                        addProperty("role", "user")
                        addProperty("content", nudgeReason)
                    })
                    trimHistory(8)
                    continue
                }

                if (response.reply.isNotBlank()) {
                    listener.onAddItem(TimelineItem.AssistantMessage(UUID.randomUUID().toString(), response.reply))
                    if (stepConfig.voiceOut && (response.done || response.toolCalls.isEmpty()) && !streamedAnySentence) {
                        listener.onSpeak(response.reply, response.expectReply)
                    }
                    conversationHistory.add(JsonObject().apply {
                        addProperty("role", "assistant")
                        addProperty("content", response.reply)
                    })
                }

                // Always execute returned tool_calls BEFORE checking done=true (fixes skipped complete_goal / cleanup tools!)
                if (response.toolCalls.isEmpty()) {
                    break
                }
                ghostNudgeCount = 0
                lastToolWasAgySend = false

                val resultSummary = StringBuilder()
                val batchHasHeadlessMusic = response.toolCalls.any { it.name.startsWith("music_") }
                val batchHasBgTermux = response.toolCalls.any {
                    it.name == "run_termux" && (!it.args.has("background") || it.getBoolean("background", true))
                }
                val batchHasAgy = response.toolCalls.any { it.name.startsWith("agy_") }
                val userAskedOpenTermux = userText.contains("open termux", true) ||
                    userText.contains("show termux", true) ||
                    userText.contains("launch termux", true)
                var priorTapFailed = false
                for (call in response.toolCalls) {
                    currentCoroutineContext().ensureActive()
                    // Short-circuit: if an earlier tap in this batch FAILED (e.g. missed quiz answer option),
                    // NEVER blindly click next_question / submit / send afterwards!
                    val isAdvancingAction = call.name == "tap_learned_control" && call.getString("action").lowercase().let {
                        it.contains("next") || it.contains("submit") || it.contains("send") || it.contains("finish")
                    } || call.name == "tap_element" && call.getString("expect_label").lowercase().let {
                        it.contains("next") || it.contains("submit") || it.contains("send") || it.contains("finish")
                    } || call.name == "tap_text" && call.getString("text").lowercase().let {
                        it.contains("next") || it.contains("submit") || it.contains("send") || it.contains("finish")
                    }
                    if (priorTapFailed && isAdvancingAction) {
                        DiagnosticLog.log("AGENT", "Skipped ${call.name} (${call.args}) because prior tap in batch FAILED!")
                        resultSummary.append("[${call.name} SKIPPED]: Aborted advancing because the previous tap in this batch failed — read_screen / retry the failed selection first!\n")
                        continue
                    }
                    // Skip redundant open_app("com.dtech.ourmusic") when a headless music_* tool is in the same batch!
                    if (batchHasHeadlessMusic && call.name == "open_app") {
                        val n = call.getString("name").lowercase()
                        if (n.contains("ourmusic") || n == "music" || n.contains("d-tech music")) {
                            DiagnosticLog.log("MUSIC", "Skipped redundant open_app('$n') alongside headless music_* call")
                            resultSummary.append("[open_app SKIPPED]: Music is already controlled headlessly — no need to open the app.\n")
                            continue
                        }
                    }
                    // Skip redundant open_termux() for silent background run_termux commands (keep visible for agy_* or explicit requests!)
                    if (batchHasBgTermux && !batchHasAgy && !userAskedOpenTermux && call.name == "open_termux") {
                        DiagnosticLog.log("TERMUX", "Skipped open_termux() for silent background command")
                        resultSummary.append("[open_termux SKIPPED]: Running silently in background without interrupting user's screen.\n")
                        continue
                    }
                    val argsText = call.args.toString().take(160)
                    val cardId = UUID.randomUUID().toString()

                    // Safety confirmation check
                    val confirmReq = SafetyGate.checkConfirmation(call, lastSnapshot, stepConfig.confirmSensitive)
                    if (confirmReq != null) {
                        listener.onStatus("Waiting for approval...", true)
                        AgentForegroundService.startOrUpdate(context, "Waiting for approval: ${confirmReq.title}")
                        val confirmId = UUID.randomUUID().toString()
                        val approved = listener.onRequestConfirmation(confirmId, confirmReq)
                        if (!approved) {
                            listener.onAddItem(
                                TimelineItem.ToolCard(cardId, call.name, argsText, "DENIED", "Cancelled by user.")
                            )
                            resultSummary.append("[${call.name}] DENIED by user. Do not retry this action unless asked.\n")
                            continue
                        }
                    }

                    val runningCard = TimelineItem.ToolCard(cardId, call.name, argsText, "RUNNING", "Executing...")
                    listener.onAddItem(runningCard)
                    listener.onStatus("Running ${call.name}...", true)
                    AgentForegroundService.startOrUpdate(context, "Running ${call.name}...")

                    val toolStart = System.currentTimeMillis()
                    val res = tools.execute(call)
                    if (!res.ok && call.name in setOf("tap_element", "tap_text", "tap_sequence", "tap_coords")) {
                        priorTapFailed = true
                    }
                    if (call.name == "agy_send" && res.ok) lastToolWasAgySend = true
                    if (call.name == "agy_read_output" || call.name == "agy_stop") lastToolWasAgySend = false
                    GoalManager.recordAction(context, activePkg, call.name, res.output.take(90), res.ok)
                    val toolMs = System.currentTimeMillis() - toolStart
                    DiagnosticLog.log(
                        if (call.name.contains("termux")) "TERMUX" else "TOOL",
                        "${call.name} ${call.args} -> ${if (res.ok) "OK" else "ERROR"} (${toolMs}ms): ${res.output.take(400)}"
                    )
                    listener.onUpdateItem(
                        runningCard.copy(
                            status = if (res.ok) "OK" else "ERROR",
                            output = res.output.take(1200)
                        )
                    )

                    if (res.screenshotBase64 != null) {
                        pendingScreenshot = res.screenshotBase64
                    }
                    val outLimit = if (call.name in setOf("read_screen", "wait_for_change", "list_apps", "agy_read_output", "agy_status")) 8000 else 3500
                    resultSummary.append("[${call.name} ${if (res.ok) "OK" else "ERROR"}]: ${res.output.take(outLimit)}\n")
                }

                if (response.done) {
                    break
                }
                if (resultSummary.isNotBlank()) {
                    // Compact older TOOL_RESULTS before adding the fresh one (saves ~70% input tokens!)
                    compactOldToolResults()
                    conversationHistory.add(JsonObject().apply {
                        addProperty("role", "user")
                        addProperty("content", "TOOL_RESULTS:\n${resultSummary.toString().trim()}\n\nContinue if more steps are needed, or reply concisely with no tool_calls when done.")
                    })
                    trimHistory(8)
                }
                step++
            }
            if (hitLimit) {
                val cfgNow = memory.loadConfig()
                val limitMsg = "Paused at step limit (${effectiveLimit(cfgNow)}). Say 'continue' if you want me to keep going!"
                listener.onAddItem(TimelineItem.AssistantMessage(UUID.randomUUID().toString(), limitMsg))
                if (cfgNow.voiceOut) listener.onSpeak(limitMsg, true)
            }
        } catch (_: CancellationException) {
            listener.onAddItem(TimelineItem.AssistantMessage(UUID.randomUUID().toString(), "Stopped."))
        } finally {
            // Only stop foreground service if we are still the latest run (prevents rapid-restart crash!)
            if (activeJob === myJob) {
                activeJob = null
                AgentForegroundService.stop(context)
                listener.onStatus("Ready", false)
            }
        }
    }

    private fun compactOldToolResults() {
        var lastToolIdx = -1
        for (i in 0 until conversationHistory.size()) {
            val el = conversationHistory.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val role = el.get("role")?.asString ?: continue
            val txt = el.get("content")?.asString.orEmpty()
            if (role == "user" && txt.startsWith("TOOL_RESULTS:")) lastToolIdx = i
        }
        for (i in 0 until conversationHistory.size()) {
            if (i == lastToolIdx) continue // Keep the most recent TOOL_RESULTS intact!
            val el = conversationHistory.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val role = el.get("role")?.asString ?: continue
            val txt = el.get("content")?.asString.orEmpty()
            if (role == "user" && txt.startsWith("TOOL_RESULTS:") && txt.length > 260) {
                el.addProperty("content", "TOOL_RESULTS: [previous step screen/tool output omitted to save tokens]")
            }
        }
    }

    private fun trimHistory(maxItems: Int) {
        while (conversationHistory.size() > maxItems) {
            conversationHistory.remove(0)
        }
    }
}
