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

    private fun startGoalWatchdog(appCtx: Context) {
        if (goalWatchdogStarted) return
        goalWatchdogStarted = true
        val tick = object : Runnable {
            override fun run() {
                try {
                    if (GoalManager.shouldNudge(appCtx, isRunning)) {
                        val g = GoalManager.recordNudge(appCtx)
                        DiagnosticLog.log(
                            "GOAL",
                            "Idle ${g.idleTimeoutSecs}s -> auto-waking with \"${g.nudgeText}\" (nudge #${g.nudgeCount})"
                        )
                        submitUserPrompt(g.nudgeText)
                    }
                } catch (_: Exception) {
                }
                goalHandler.postDelayed(this, 10_000L)
            }
        }
        goalHandler.postDelayed(tick, 10_000L)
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
        com.jonas.x24.services.x24AccessibilityService.touchActivity()
        appContextRef?.let { GoalManager.markProgress(it) }
        voice.stop()

        // Fast zero-token local voice shortcuts (<50ms, $0) when no screenshot is attached
        if (!attachScreenshot && preloadedScreenshotBase64.isNullOrBlank()) {
            val ctx = appContextRef
            if (ctx != null) {
                // Headless D-TECH Music shortcut ("play robbery", "queue ...", "play my favorites", "whats playing")
                val lower = clean.lowercase().replace(Regex("[.!?,'\"]+"), "").trim()
                val headlessCmd: Pair<String, String>? = when {
                    lower in setOf("whats playing", "what is playing", "now playing", "what song is this") ->
                        "now_playing" to ""
                    lower in setOf("play my favorites", "play favorites", "play liked songs") ->
                        "play_favorites" to ""
                    lower in setOf("play shared queue", "play ldr queue", "open shared queue") ->
                        "play_shared_queue" to ""
                    lower.startsWith("queue ") && lower.length > 7 ->
                        "queue" to clean.substringAfter(" ").trim()
                    lower.startsWith("play ") && lower.length > 6 &&
                        !lower.contains("chess") && !lower.contains("game") &&
                        !lower.contains("the next") && !lower.contains("next move") &&
                        !lower.contains("move") &&
                        lower !in setOf("play music", "play", "play again", "play on", "play it", "play now") &&
                        !Regex("^play\\s+[a-hkqrnb][a-h1-8x+=#-]{1,5}$").matches(lower) ->
                        "play" to clean.substringAfter(" ").trim()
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
                            postLocalAssistantMessage(res.message, speakIfEnabled = true)
                        } else {
                            // Graceful fallback to normal agent if older Music APK doesn't support bridge yet
                            DiagnosticLog.log("MUSIC", "Bridge failed (${res.message}) -> falling back to agent")
                            orchestrator.runTurn(clean, attachScreenshot = false, preloadedScreenshotBase64 = null)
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
