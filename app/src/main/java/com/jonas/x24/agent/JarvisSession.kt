package com.jonas.x24.agent

import android.content.Context
import com.jonas.x24.commands.CommandManager
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Shared singleton session connecting MainActivity and JarvisOverlayService
 * to the exact same live brain, conversation timeline, voice engine, and
 * voice-confirmation / auto-follow-up mic callbacks.
 */
object JarvisSession : AgentListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var initialized = false

    @Volatile
    private var appContextRef: Context? = null

    lateinit var memory: LocalMemoryStore
        private set
    lateinit var appMemory: AppMemoryStore
        private set
    lateinit var commands: CommandManager
        private set
    lateinit var termux: TermuxBridge
        private set
    lateinit var client: AgentClient
        private set
    lateinit var voice: VoiceEngine
        private set
    lateinit var orchestrator: AgentOrchestrator
        private set
    lateinit var proactive: ProactiveEngine
        private set

    val items = CopyOnWriteArrayList<TimelineItem>()
    private val uiListeners = CopyOnWriteArrayList<AgentListener>()

    /** Callback fired on the main thread when Jarvis finishes speaking a question or confirmation prompt. */
    @Volatile
    var onAutoListenRequested: ((forConfirmation: Boolean) -> Unit)? = null

    @Volatile
    var onOverlayAutoListenRequested: ((forConfirmation: Boolean) -> Unit)? = null

    fun requestAutoListen(forConfirmation: Boolean = false) = triggerAutoListen(forConfirmation)

    private fun triggerAutoListen(forConfirmation: Boolean) {
        val uiCb = onAutoListenRequested
        if (uiCb != null) {
            uiCb(forConfirmation)
        } else {
            onOverlayAutoListenRequested?.invoke(forConfirmation)
        }
    }

    @Volatile
    var currentStatus: String = "Ready"
        private set

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var lastInteractionAt: Long = 0L
        private set

    @Volatile
    var lastAssistantReply: String = ""
        private set

    private var pendingConfirmId: String? = null
    private var pendingConfirmDeferred: CompletableDeferred<Boolean>? = null
    private var pendingConfirmCard: TimelineItem.ConfirmCard? = null

    fun ensureInit(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            appContextRef = appCtx
            DiagnosticLog.init(appCtx)
            memory = LocalMemoryStore(appCtx)
            appMemory = AppMemoryStore(appCtx)
            commands = CommandManager(appCtx)
            termux = TermuxBridge(appCtx)
            client = AgentClient(appCtx)
            voice = VoiceEngine(appCtx).apply {
                onStatusNote = { note ->
                    if (!isRunning) {
                        currentStatus = note
                        uiListeners.forEach { it.onStatus(note, false) }
                    }
                }
            }
            orchestrator = AgentOrchestrator(appCtx, memory, appMemory, client, commands, termux, this)
            proactive = ProactiveEngine(appCtx, memory, client, commands)
            com.jonas.x24.services.x24AccessibilityService.onScreenTriggerMatched = { note, appLabel ->
                scope.launch {
                    postLocalAssistantMessage("Heads up ($appLabel): $note", speakIfEnabled = true)
                }
            }
            com.jonas.x24.services.x24NotificationService.onMessageToReadAloud = { sender, preview ->
                scope.launch {
                    if (!isRunning) {
                        val line = "New message from $sender: $preview"
                        postLocalAssistantMessage(line, speakIfEnabled = true)
                    }
                }
            }
            val (apps, ctrls) = appMemory.getStats()
            DiagnosticLog.log("SYS", "Session ready | learned=$apps apps/$ctrls buttons | notes=${memory.getMemoryNotes().size}")
            startGoalWatchdog(appCtx)
            initialized = true
        }
    }

    private val goalHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var goalWatchdogStarted = false
    private var pendingAgyMemoRunnable: Runnable? = null

    private fun cancelPendingAgyMemo() {
        pendingAgyMemoRunnable?.let { goalHandler.removeCallbacks(it) }
        pendingAgyMemoRunnable = null
    }

    private fun formatAgyBriefing(name: String, rawOut: String): String {
        return try {
            val jsonPart = rawOut.substringAfter("===JSON===").substringBefore("===GIT===").trim()
            val gitPart = rawOut.substringAfter("===GIT===").trim()
            if (jsonPart.startsWith("{")) {
                val o = com.google.gson.JsonParser.parseString(jsonPart).asJsonObject
                val ver = o.get("version")?.asString.orEmpty()
                val commit = o.get("latest_commit")?.asString.orEmpty()
                val ci = o.get("ci_status")?.asString.orEmpty()
                val goal = o.get("current_goal")?.asString.orEmpty()
                val nextArr = o.getAsJsonArray("next_steps")
                val nextStr = if (nextArr != null && nextArr.size() > 0) nextArr.take(2).joinToString(", ") { it.asString } else ""
                buildString {
                    append("Session $name memo: ")
                    if (ver.isNotBlank()) append("latest build $ver")
                    if (commit.isNotBlank()) append(" at commit $commit")
                    if (ci.isNotBlank()) append(" ($ci)")
                    append(". ")
                    if (goal.isNotBlank()) append("Goal: $goal ")
                    if (nextStr.isNotBlank()) append("Next: $nextStr. ")
                    append("What do you want me to do?")
                }.trim()
            } else if (gitPart.isNotBlank()) {
                "Session $name has no status memo yet. Latest git commit: ${gitPart.lines().firstOrNull().orEmpty()}. What do you want me to do?"
            } else {
                "Session $name is open, with no status memo saved yet. What should we work on?"
            }
        } catch (_: Exception) {
            "Session $name is open. What should we work on?"
        }
    }

    private fun startGoalWatchdog(appCtx: Context) {
        if (goalWatchdogStarted) return
        goalWatchdogStarted = true
        val tick = object : Runnable {
            override fun run() {
                try {
                    if (GoalManager.shouldNudge(appCtx, isRunning)) {
                        val wasStuckRunning = isRunning
                        val g = GoalManager.recordNudge(appCtx)
                        val wakePrompt = GoalManager.buildWakePrompt(appCtx)
                        if (wasStuckRunning) {
                            DiagnosticLog.log("GOAL", "Watchdog: active turn stuck with no progress -> cancelling and waking (nudge #${g.nudgeCount})")
                            cancelRun()
                        } else {
                            DiagnosticLog.log(
                                "GOAL",
                                "Idle ${g.idleTimeoutSecs}s -> auto-waking with live action ledger (nudge #${g.nudgeCount})"
                            )
                        }
                        // Never block wake indefinitely behind slow TTS!
                        if (!voice.isSpeaking() || wasStuckRunning) {
                            submitUserPrompt(wakePrompt)
                        } else {
                            DiagnosticLog.log("GOAL", "Waiting briefly for TTS to finish before waking (nudge #${g.nudgeCount})")
                            goalHandler.postDelayed({
                                if (GoalManager.load(appCtx).active && !isRunning) {
                                    submitUserPrompt(wakePrompt)
                                }
                            }, 2_500L)
                        }
                    }
                } catch (_: Exception) {
                }
                goalHandler.postDelayed(this, 3_000L)
            }
        }
        goalHandler.postDelayed(tick, 3_000L)
    }

    fun addUiListener(listener: AgentListener) {
        if (!uiListeners.contains(listener)) {
            uiListeners.add(listener)
        }
    }

    fun removeUiListener(listener: AgentListener) {
        uiListeners.remove(listener)
    }

    fun submitUserPrompt(
        text: String,
        attachScreenshot: Boolean = false,
        preloadedScreenshotBase64: String? = null
    ) {
        if (!initialized || text.isBlank()) return
        val clean = text.trim()

        // If awaiting confirmation, handle natural voice yes/no right away!
        if (pendingConfirmId != null) {
            val handled = tryHandleVoiceConfirmation(clean)
            if (handled) return
        }

        lastInteractionAt = System.currentTimeMillis()
        cancelPendingAgyMemo()
        com.jonas.x24.services.x24AccessibilityService.touchActivity()
        appContextRef?.let { GoalManager.markProgress(it) }
        voice.stop()

        // Fast zero-token local voice shortcuts (<50ms, $0) when no screenshot is attached
        if (!attachScreenshot && preloadedScreenshotBase64.isNullOrBlank()) {
            val ctx = appContextRef
            if (ctx != null) {
                val lowerAgy = clean.lowercase().replace(Regex("[.!?,'\"]+"), "").trim()
                if (lowerAgy in setOf("list agy sessions", "agy sessions", "my agy sessions")) {
                    val list = BrainStore.get(ctx).listAgySessions()
                    val msg = if (list.isEmpty()) "No agy sessions saved yet." else "Agy sessions: ${list.joinToString(", ") { it.name }}."
                    items.add(TimelineItem.UserMessage(UUID.randomUUID().toString(), clean, false))
                    uiListeners.forEach { it.onAddItem(items.last()) }
                    postLocalAssistantMessage(msg, speakIfEnabled = true)
                    return
                }
                val exitAgyClean = lowerAgy.replace(Regex("[.!?,'\"]+"), "").trim()
                // Open searchable Help & Commands Guide
                if (exitAgyClean in setOf("help", "commands", "list commands", "what can you do", "jarvis help", "show help", "open help", "help page", "guide")) {
                    val intent = android.content.Intent(ctx, com.jonas.x24.HelpActivity::class.java).apply {
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(intent)
                    postLocalAssistantMessage("Opened the Jarvis Help & Commands guide.", speakIfEnabled = true)
                    return
                }
                // Async Weather shortcut (fetches live Open-Meteo if cache stale)
                if (exitAgyClean in setOf("weather", "whats the weather", "what is the weather", "weather today", "will it rain", "is it going to rain")) {
                    items.add(TimelineItem.UserMessage(UUID.randomUUID().toString(), clean, false))
                    uiListeners.forEach { it.onAddItem(items.last()) }
                    scope.launch {
                        val w = CalendarWeatherHelper.getWeatherFull(ctx)
                        postLocalAssistantMessage(w, speakIfEnabled = true)
                    }
                    return
                }
                // One-command Summarize / TL;DR current visible screen!
                if (exitAgyClean in setOf("summarize this", "tldr", "tl dr", "summarize page", "summarize screen", "explain this page", "read this page", "whats on this page")) {
                    val access = com.jonas.x24.services.x24AccessibilityService.instance
                    if (access != null) {
                        val rawScreen = access.getRawTerminalText(4500).ifBlank {
                            access.captureSnapshotOrDiff(maxNodes = com.jonas.x24.services.x24AccessibilityService.DEFAULT_MAX_NODES, forceFull = true)
                        }
                        if (rawScreen.isNotBlank()) {
                            items.add(TimelineItem.UserMessage(UUID.randomUUID().toString(), clean, false))
                            uiListeners.forEach { it.onAddItem(items.last()) }
                            scope.launch {
                                orchestrator.runTurn(
                                    "Summarize the main points of this screen in 2-3 short spoken sentences. Do NOT call any tools:\n\n${rawScreen.take(4000)}",
                                    attachScreenshot = false,
                                    preloadedScreenshotBase64 = null
                                )
                            }
                            return
                        }
                    }
                }
                if (exitAgyClean in setOf("exit agy", "exit agy mode", "stop agy", "stop agy mode", "leave session", "done with termux", "exit termux mode", "stop termux session")) {
                    GoalManager.cancelGoal(ctx)
                    GoalManager.clearActiveAgySession(ctx)
                    items.add(TimelineItem.UserMessage(UUID.randomUUID().toString(), clean, false))
                    uiListeners.forEach { it.onAddItem(items.last()) }
                    postLocalAssistantMessage("Exited Agy session mode.", speakIfEnabled = true)
                    return
                }
                // Default "run agy" (no specific session named) -> ALWAYS launch plain Termux with --dangerously-skip-permissions!
                val normAgyPlain = lowerAgy
                    .replace(Regex("\\b(a\\s*g\\s*y|aggie|antigravity|anti\\s*gravity|auntie\\s*gravity)\\b"), "agy")
                    .replace(Regex("\\b(watermarks|termarks|termex|teenux)\\b"), "termux")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                val wantsPlainAgy = normAgyPlain in setOf(
                    "run agy", "open agy", "start agy", "launch agy",
                    "open termux agy", "run plain agy", "agy",
                    "open termux and run agy", "open termux n run agy",
                    "open a new termux and run agy", "open a new tab and run agy",
                    "new termux and run agy", "open a new termux run agy"
                ) || (Regex("^open (?:a )?(?:new )?(?:termux|tab).*\\brun agy$").matches(normAgyPlain))
                if (wantsPlainAgy) {
                    DiagnosticLog.log("AGY", "Plain 'run agy' -> launching agy --dangerously-skip-permissions in new Termux tab")
                    cancelPendingAgyMemo()
                    if (isRunning) orchestrator.cancelActiveRun(stopService = false)
                    items.add(TimelineItem.UserMessage(UUID.randomUUID().toString(), clean, false))
                    uiListeners.forEach { it.onAddItem(items.last()) }
                    scope.launch {
                        val cfg = memory.loadConfig()
                        memory.saveConfig(cfg.copy(realtimeMode = true, maxSteps = maxOf(cfg.maxSteps, 250)))
                        com.jonas.x24.services.x24AccessibilityService.setRealtimeMode(true)
                        GoalManager.startGoal(
                            ctx,
                            "Supervise plain agy session",
                            idleTimeoutSecs = 90,
                            nudgeText = "continue supervising plain agy session"
                        )
                        GoalManager.setActiveAgySession(ctx, "plain")
                        val tBridge = TermuxBridge(ctx)
                        tBridge.openTermux()
                        kotlinx.coroutines.delay(550)
                        tBridge.runCommand(
                            "agy_plain",
                            "echo '=== AGY (skip permissions) ==='; agy --dangerously-skip-permissions",
                            workDir = TermuxBridge.TERMUX_HOME,
                            background = false,
                            sessionAction = TermuxBridge.SESSION_ACTION_SWITCH_NEW
                        )
                        postLocalAssistantMessage("Opened plain agy with --dangerously-skip-permissions. Ready for your instructions.", speakIfEnabled = false)
                        if (memory.loadConfig().voiceOut) {
                            onSpeak("Opened agy. Ready.", true)
                        } else {
                            triggerAutoListen(false)
                        }
                    }
                    return
                }

                val shortAgyMap = mapOf(
                    "j" to "jarvis",
                    "jay" to "jarvis",
                    "t" to "test",
                    "tee" to "test",
                    "qa" to "quiz n api",
                    "q a" to "quiz n api",
                    "qna" to "quiz n api",
                    "q n a" to "quiz n api",
                    "q and a" to "quiz n api",
                    "quiz" to "quiz n api",
                    "quiz la" to "quiz n api",
                    "quiz api" to "quiz n api",
                    "quiz n api" to "quiz n api",
                    "quiz and api" to "quiz n api"
                )
                val normShortAgy = lowerAgy
                    .replace("&", " and ")
                    .replace(Regex("[.!?,'\"-]+"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                val shortAgyMatch = Regex("^(?:run|open|start|launch)\\s+(j|jay|t|tee|qa|q a|qna|q n a|q and a|quiz la|quiz api|quiz n api|quiz and api)$").find(normShortAgy)
                val runQuizMatch = Regex("^run\\s+quiz$").find(normShortAgy)
                val agyLaunchRegex = Regex("^(?:run|open|start|launch)\\s+(?:the\\s+)?(?:termux|teenux|termex|agy)\\s+(?:session\\s+)?(.+)$")
                val agyMatch = agyLaunchRegex.find(lowerAgy)
                val resolvedTarget = (shortAgyMatch ?: runQuizMatch)?.groupValues?.get(1)?.let { shortAgyMap[it] }
                    ?: agyMatch?.groupValues?.get(1)?.trim()
                if (resolvedTarget != null) {
                    val s = BrainStore.get(ctx).findAgySession(resolvedTarget)
                    if (s != null) {
                        DiagnosticLog.log("AGY", "Fast plain Termux launch '${s.name}' (trigger='$clean')")
                        cancelPendingAgyMemo()
                        // #17 Cleanly cancel any prior session watcher/loop before switching tabs!
                        if (isRunning) orchestrator.cancelActiveRun(stopService = false)
                        val prevAgy = GoalManager.getActiveAgySession(ctx)
                        if (prevAgy.isNotBlank() && !prevAgy.equals(s.name, true)) {
                            GoalManager.cancelGoal(ctx)
                            GoalManager.clearActiveAgySession(ctx)
                        }
                        items.add(TimelineItem.UserMessage(UUID.randomUUID().toString(), clean, false))
                        uiListeners.forEach { it.onAddItem(items.last()) }
                        scope.launch {
                            // Auto long session: Real-Time ON, MaxSteps >= 250, continuous Goal + dedicated Agy Mode ON!
                            val cfg = memory.loadConfig()
                            memory.saveConfig(cfg.copy(realtimeMode = true, maxSteps = maxOf(cfg.maxSteps, 250)))
                            com.jonas.x24.services.x24AccessibilityService.setRealtimeMode(true)
                            GoalManager.startGoal(
                                ctx,
                                "Supervise agy session '${s.name}'",
                                idleTimeoutSecs = 90,
                                nudgeText = "continue supervising agy session ${s.name}"
                            )
                            GoalManager.setActiveAgySession(ctx, s.name)

                            val tBridge = TermuxBridge(ctx)
                            val workDir = s.repoPath.ifBlank { TermuxBridge.TERMUX_HOME }

                            // Check if this agy conversation is ALREADY running so we never overwrite or duplicate it!
                            val runningPids = tBridge.findRunningAgyPids(s.command)
                            val alreadyActive = runningPids.isNotEmpty()
                            if (alreadyActive) {
                                DiagnosticLog.log("AGY", "Session '${s.name}' already active (PID=${runningPids.joinToString(",")}) — returning to Termux")
                                tBridge.openTermux()
                                val pidStr = runningPids.joinToString(", ")
                                postLocalAssistantMessage("'${s.name}' is already active (PID $pidStr). Switched back to Termux.", speakIfEnabled = false)
                                if (memory.loadConfig().voiceOut) {
                                    onSpeak("${s.name} is active. Ready.", true)
                                } else {
                                    triggerAutoListen(false)
                                }
                            } else {
                                // Open a BRAND-NEW plain Termux session tab (NO tmux, never overwrites active sessions!)
                                tBridge.openTermux()
                                kotlinx.coroutines.delay(550)
                                val safeLabel = s.name.replace("'", "")
                                val plainCmd = "echo '=== AGY SESSION: $safeLabel ==='; cd '$workDir' 2>/dev/null || true; ${s.command}"
                                tBridge.runCommand(
                                    "agy_fast",
                                    plainCmd,
                                    workDir = workDir,
                                    background = false,
                                    sessionAction = TermuxBridge.SESSION_ACTION_SWITCH_NEW
                                )
                                postLocalAssistantMessage("Opened '${s.name}' in a new Termux tab. Ready for your instructions.", speakIfEnabled = false)
                                if (memory.loadConfig().voiceOut) {
                                    onSpeak("Opened ${s.name}. Ready.", true)
                                } else {
                                    triggerAutoListen(false)
                                }
                            }
                        }
                        return
                    }
                }
                // Headless D-TECH Music shortcut ($0 tokens, zero screen takeover!)
                val lower = clean.lowercase().replace(Regex("[.!?,'\"]+"), "").trim()
                val headlessCmd: Pair<String, String>? = when {
                    lower in setOf("whats playing", "what is playing", "now playing", "what song is this") ->
                        "now_playing" to ""
                    lower in setOf("like this song", "love this song", "favorite this song", "add to favorites", "add this to favorites") ->
                        "like_current" to ""
                    lower in setOf("unlike this song", "remove from favorites", "unfavorite this song") ->
                        "unlike_current" to ""
                    lower in setOf("lyrics", "show lyrics", "what are the lyrics", "song lyrics") ->
                        "lyrics" to ""
                    lower in setOf("whats up next", "what is up next", "show queue", "music queue", "whats in the queue", "list queue") ->
                        "queue_list" to ""
                    lower in setOf("clear queue", "clear music queue") ->
                        "clear_queue" to ""
                    lower in setOf("repeat this song", "repeat one", "loop this song", "loop song") ->
                        "repeat_mode" to "one"
                    lower in setOf("repeat all", "loop queue", "loop all") ->
                        "repeat_mode" to "all"
                    lower in setOf("repeat off", "stop repeating", "no repeat") ->
                        "repeat_mode" to "off"
                    lower in setOf("cancel sleep timer", "stop sleep timer", "sleep timer off") ->
                        "sleep_timer" to "cancel"
                    lower in setOf("sleep timer status", "how long on sleep timer") ->
                        "sleep_timer" to "status"
                    Regex("^(?:stop music in|sleep timer(?: for)?)\\s+(\\d+)\\s*(?:min|mins|minutes)?$").matches(lower) -> {
                        val mins = Regex("(\\d+)").find(lower)?.groupValues?.get(1).orEmpty()
                        "sleep_timer" to mins
                    }
                    Regex("^(?:skip ahead|skip forward|fast forward)\\s+(\\d+)\\s*(?:s|sec|secs|seconds)?$").matches(lower) -> {
                        val secs = Regex("(\\d+)").find(lower)?.groupValues?.get(1).orEmpty()
                        "seek_relative" to secs
                    }
                    Regex("^(?:rewind|go back|skip back)\\s+(\\d+)\\s*(?:s|sec|secs|seconds)?$").matches(lower) -> {
                        val secs = Regex("(\\d+)").find(lower)?.groupValues?.get(1).orEmpty()
                        "seek_relative" to "-$secs"
                    }
                    lower in setOf("play next song", "play the next song", "play next track", "play the next track", "next track", "next song", "skip song") ->
                        "next" to ""
                    lower in setOf("play previous song", "play the previous song", "play last song", "previous song", "previous track") ->
                        "previous" to ""
                    lower in setOf("play my favorites", "play favorites", "play favourites", "play liked songs", "play liked tracks", "shuffle my favorites", "shuffle favorites", "shuffle liked songs", "my favorites", "my liked songs") ||
                        Regex("^(?:play|put on|shuffle)\\s+(?:any|a|some|one)?\\s*(?:song|songs|music|track|tracks)?\\s*(?:in|from|of)?\\s*(?:my\\s+)?(?:favorites?|favourites?|liked\\s+(?:songs?|tracks?|music))$").matches(lower) ->
                        "play_favorites" to ""
                    lower in setOf("toggle shuffle", "shuffle on", "shuffle off", "shuffle mode", "shuffle") ->
                        "toggle_shuffle" to ""
                    lower in setOf("play offline", "play offline songs", "play offline music", "play downloaded songs", "play downloads", "offline songs") ->
                        "play_offline" to ""
                    lower in setOf("play my most played", "play most played", "most played songs", "most played", "play my top songs", "top songs") ->
                        "play_most_played" to ""
                    lower in setOf("play shared queue", "play ldr queue", "open shared queue") ->
                        "play_shared_queue" to ""
                    lower in setOf("add this to shared queue", "add to shared queue", "add to ldr queue") ->
                        "shared_queue_add" to ""
                    lower in setOf("shared queue status", "whats on the shared queue", "whats my partner listening to", "ldr status") ->
                        "shared_queue_status" to ""
                    lower in setOf("download this song", "save this song offline", "download current song", "download this", "save offline") ->
                        "download" to ""
                    Regex("^download\\s+(?:the\\s+)?(?:song\\s+)?(.+)$").matches(lower) ->
                        "download" to clean.replace(Regex("^download\\s+(?:the\\s+)?(?:song\\s+)?", RegexOption.IGNORE_CASE), "").trim()
                    lower in setOf("list playlists", "list my playlists", "my playlists", "show playlists", "show my playlists", "what playlists do i have", "what are my playlists", "playlists") ->
                        "list_playlists" to ""
                    lower in setOf("music history", "what did i play earlier", "recent songs", "recently played", "listening history") ->
                        "history" to "8"
                    lower in setOf("artist radio", "start artist radio", "play artist radio") ->
                        "artist_radio" to ""
                    Regex("^(?:create|make|new)\\s+(?:a\\s+)?playlist\\s+(?:called\\s+|named\\s+)?(.+)$").matches(lower) ->
                        "create_playlist" to clean.replace(Regex("^(?:create|make|new)\\s+(?:a\\s+)?playlist\\s+(?:called\\s+|named\\s+)?", RegexOption.IGNORE_CASE), "").trim()
                    Regex("^(?:play|put on)\\s+(?:from\\s+)?(?:the\\s+|my\\s+)?playlist\\s+(.+)$").matches(lower) ->
                        "play_playlist" to clean.replace(Regex("^(?:play|put on)\\s+(?:from\\s+)?(?:the\\s+|my\\s+)?playlist\\s+", RegexOption.IGNORE_CASE), "").trim()
                    lower.startsWith("play my ") && lower.endsWith(" playlist") ->
                        "play_playlist" to lower.removePrefix("play my ").removeSuffix(" playlist").trim()
                    lower.startsWith("play my ") && lower.endsWith(" mix") ->
                        "play_custom_mix" to lower.removePrefix("play my ").removeSuffix(" mix").trim()
                    lower.startsWith("play mix ") && lower.length > 9 ->
                        "play_custom_mix" to clean.substringAfter("mix ").trim()
                    lower.startsWith("play custom mix ") && lower.length > 16 ->
                        "play_custom_mix" to clean.substringAfter("mix ").trim()
                    Regex("^(?:play|put on)\\s+(?:songs?|music|tracks?)\\s+by\\s+(.+)$").matches(lower) ->
                        "artist_radio" to clean.replace(Regex("^(?:play|put on)\\s+(?:songs?|music|tracks?)\\s+by\\s+", RegexOption.IGNORE_CASE), "").trim()
                    Regex("^(?:play|start)\\s+(.+)\\s+radio$").matches(lower) ->
                        "artist_radio" to lower.replace(Regex("^(?:play|start)\\s+"), "").removeSuffix(" radio").trim()
                    Regex("^play\\s+(.+)\\s+(?:songs?|tracks?|music)$").matches(lower) &&
                        !lower.contains("favorite") && !lower.contains("favourite") && !lower.contains("liked") &&
                        !lower.contains("offline") && !lower.contains("most played") && !lower.contains("top") &&
                        !Regex("^play\\s+(?:the\\s+)?(?:next|previous|last|other|another|random|first|same|this|that|a|an|some|any|my)\\s+").containsMatchIn(lower) ->
                        "artist_radio" to clean.replace(Regex("^play\\s+", RegexOption.IGNORE_CASE), "").replace(Regex("\\s+(?:songs?|tracks?|music)$", RegexOption.IGNORE_CASE), "").trim()
                    Regex("^(?:add|save)\\s+(?:this|this song|current song)?\\s*(?:to\\s+)?(?:my\\s+)?playlist\\s+(.+)$").matches(lower) ->
                        "add_to_playlist" to clean.replace(Regex("^(?:add|save)\\s+(?:this|this song|current song)?\\s*(?:to\\s+)?(?:my\\s+)?playlist\\s+", RegexOption.IGNORE_CASE), "").trim()
                    lower.startsWith("add this to ") && lower.endsWith(" playlist") ->
                        "add_to_playlist" to lower.removePrefix("add this to ").removeSuffix(" playlist").trim()
                    Regex("^(?:queue|play next|add)\\s+(.+?)(?:\\s+to\\s+(?:the\\s+)?queue)?$").matches(lower) &&
                        (lower.startsWith("queue ") || lower.startsWith("play next ") || lower.endsWith("to queue") || lower.endsWith("to the queue")) ->
                        "queue" to clean.replace(Regex("^(?:queue|play next|add)\\s+", RegexOption.IGNORE_CASE), "").replace(Regex("\\s+to\\s+(?:the\\s+)?queue$", RegexOption.IGNORE_CASE), "").trim()
                    lower.startsWith("play ") && lower.length > 6 &&
                        !lower.contains("chess") && !lower.contains("game") &&
                        !lower.contains("the next") && !lower.contains("next move") &&
                        !lower.contains("move") &&
                        lower !in setOf("play music", "play", "play again", "play on", "play it", "play now") &&
                        !Regex("^play\\s+[a-hkqrnb][a-h1-8x+=#-]{1,5}$").matches(lower) ->
                        "play" to clean.replace(Regex("^(?:play\\s+)+", RegexOption.IGNORE_CASE), "").trim()
                    else -> null
                }
                if (headlessCmd != null && MusicBridge.isInstalled(ctx)) {
                    val (mCmd, mQuery) = headlessCmd
                    DiagnosticLog.log("FAST", "Headless Music: $mCmd '$mQuery'")
                    items.add(TimelineItem.UserMessage(UUID.randomUUID().toString(), clean, false))
                    uiListeners.forEach { it.onAddItem(items.last()) }
                    scope.launch {
                        val res = MusicBridge.sendCommand(ctx, mCmd, mQuery)
                        if (res.ok) {
                            // Keep full song info in chat/logs, but speak short natural confirmations!
                            val shortSpoken = when (mCmd) {
                                "play", "play_favorites", "play_offline", "play_most_played", "play_playlist", "play_shared_queue", "play_custom_mix", "artist_radio" -> "Sure thing."
                                "queue", "shared_queue_add" -> "Queued."
                                "like_current" -> "Liked."
                                "unlike_current" -> "Removed."
                                "download" -> "Downloading."
                                "clear_queue" -> "Cleared."
                                "sleep_timer" -> if (mQuery == "cancel") "Timer cancelled." else if (mQuery == "status") res.message else "Timer set."
                                "repeat_mode" -> "Done."
                                "seek_relative" -> "Done."
                                else -> res.message
                            }
                            postLocalAssistantMessage(res.message, speakIfEnabled = false)
                            if (memory.loadConfig().voiceOut) {
                                onSpeak(shortSpoken, false)
                            }
                        } else {
                            // Graceful fallback to normal agent if older Music APK doesn't support bridge yet
                            DiagnosticLog.log("MUSIC", "Bridge failed (${res.message}) -> falling back to agent")
                            orchestrator.runTurn(clean, attachScreenshot = false, preloadedScreenshotBase64 = null)
                        }
                    }
                    return
                }

                // #19 Voice Macro Chains ("morning dev", "end of day", "deep work")
                val macro = MacroChains.find(ctx, clean)
                if (macro != null) {
                    DiagnosticLog.log("MACRO", "Running voice macro '${macro.name}' (${macro.steps.size} steps)")
                    items.add(TimelineItem.UserMessage(UUID.randomUUID().toString(), clean, false))
                    uiListeners.forEach { it.onAddItem(items.last()) }
                    postLocalAssistantMessage("Running '${macro.name}': ${macro.steps.joinToString(" → ")}.", speakIfEnabled = true)
                    scope.launch {
                        macro.steps.forEachIndexed { idx, step ->
                            if (idx > 0) kotlinx.coroutines.delay(900L)
                            submitUserPrompt(step)
                        }
                    }
                    return
                }

                val quickReply = QuickCommands.tryHandle(
                    context = ctx,
                    rawText = clean,
                    commands = commands,
                    appMemory = appMemory,
                    isRunning = isRunning,
                    onCancel = { cancelRun() }
                )
                if (quickReply != null) {
                    DiagnosticLog.log("FAST", "\"$clean\" -> $quickReply")
                    items.add(TimelineItem.UserMessage(UUID.randomUUID().toString(), clean, false))
                    uiListeners.forEach { it.onAddItem(items.last()) }
                    postLocalAssistantMessage(quickReply, speakIfEnabled = true)
                    return
                }
            }
        }

        // Prevent two turns from fighting over the screen at the same time
        // Keep foreground service alive while replacing the job to avoid ForegroundServiceDidNotStartInTimeException
        if (isRunning) {
            orchestrator.cancelActiveRun(stopService = false)
        }
        scope.launch {
            orchestrator.runTurn(
                clean,
                attachScreenshot = attachScreenshot,
                preloadedScreenshotBase64 = preloadedScreenshotBase64
            )
        }
    }

    fun tryHandleVoiceConfirmation(spoken: String): Boolean {
        val norm = spoken.trim().lowercase().replace(Regex("[^a-z\\s]"), "").trim()
        val approveWords = setOf(
            "yes", "yeah", "yep", "sure", "ok", "okay", "approve",
            "approved", "go ahead", "do it", "run it", "confirm", "please"
        )
        val denyWords = setOf(
            "no", "nope", "nah", "cancel", "deny", "denied", "stop", "dont", "do not", "abort", "skip"
        )
        return when {
            approveWords.any { norm == it || norm.startsWith("$it ") } -> {
                resolveConfirmation(pendingConfirmId, true)
                true
            }
            denyWords.any { norm == it || norm.startsWith("$it ") } -> {
                resolveConfirmation(pendingConfirmId, false)
                true
            }
            else -> false
        }
    }

    fun cancelRun() {
        if (!initialized) return
        voice.stop()
        resolveConfirmation(pendingConfirmId, false)
        orchestrator.cancelActiveRun()
    }

    fun clearAll() {
        if (!initialized) return
        cancelRun()
        orchestrator.clearHistory()
        items.clear()
        lastAssistantReply = ""
        postLocalAssistantMessage("Fresh slate. What are we getting into?")
    }

    fun postLocalAssistantMessage(
        text: String,
        speakIfEnabled: Boolean = false,
        expectReply: Boolean = false
    ) {
        if (!initialized || text.isBlank()) return
        val item = TimelineItem.AssistantMessage(UUID.randomUUID().toString(), text)
        lastAssistantReply = text
        items.add(item)
        uiListeners.forEach { it.onAddItem(item) }
        if (speakIfEnabled && memory.loadConfig().voiceOut) {
            onSpeak(text, expectReply)
        } else if (expectReply) {
            triggerAutoListen(false)
        }
    }

    fun resolveConfirmation(cardId: String?, approved: Boolean) {
        val targetId = cardId ?: pendingConfirmId ?: return
        if (targetId != pendingConfirmId) return
        val card = pendingConfirmCard
        val deferred = pendingConfirmDeferred
        pendingConfirmId = null
        pendingConfirmCard = null
        pendingConfirmDeferred = null

        if (card != null) {
            val updated = card.copy(resolved = true, approved = approved)
            replaceItem(updated)
            uiListeners.forEach { it.onUpdateItem(updated) }
        }
        deferred?.complete(approved)
    }

    fun hasPendingConfirmation(): Boolean = pendingConfirmId != null
    fun getPendingConfirmation(): TimelineItem.ConfirmCard? = pendingConfirmCard

    private fun replaceItem(updated: TimelineItem) {
        val idx = items.indexOfFirst { it.id == updated.id }
        if (idx >= 0) items[idx] = updated
    }

    // --- AgentListener ---

    override fun onStatus(status: String, running: Boolean) {
        currentStatus = status
        isRunning = running
        uiListeners.forEach { it.onStatus(status, running) }
    }

    override fun onAddItem(item: TimelineItem) {
        if (item is TimelineItem.AssistantMessage) {
            lastAssistantReply = item.text
            appContextRef?.let { com.jonas.x24.ui.JarvisWidgetProvider.updateAll(it) }
        }
        items.add(item)
        while (items.size > 160) {
            try { items.removeAt(0) } catch (_: Exception) { break }
        }
        uiListeners.forEach { it.onAddItem(item) }
    }

    override fun onUpdateItem(item: TimelineItem) {
        replaceItem(item)
        uiListeners.forEach { it.onUpdateItem(item) }
    }

    override suspend fun onRequestConfirmation(cardId: String, request: ConfirmationRequest): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val card = TimelineItem.ConfirmCard(cardId, request)
        pendingConfirmId = cardId
        pendingConfirmCard = card
        pendingConfirmDeferred = deferred
        items.add(card)
        uiListeners.forEach { it.onAddItem(card) }

        // Ask verbally if Voice Out is enabled, then auto-open mic for yes/no!
        val cfg = memory.loadConfig()
        if (cfg.voiceOut) {
            val spokenPrompt = "${request.title} ${request.summary}. Say yes to approve or no to cancel."
            voice.speak(spokenPrompt, cfg) {
                if (pendingConfirmId == cardId) {
                    triggerAutoListen(true)
                }
            }
        }

        return try {
            deferred.await()
        } finally {
            if (pendingConfirmId == cardId) {
                pendingConfirmId = null
                pendingConfirmCard = null
                pendingConfirmDeferred = null
            }
        }
    }

    override fun onSpeak(text: String, expectReply: Boolean) {
        if (!initialized) return
        lastAssistantReply = text
        val cfg = memory.loadConfig()
        voice.speak(text, cfg) {
            if (expectReply && !isRunning) {
                triggerAutoListen(false)
            }
        }
    }
}
