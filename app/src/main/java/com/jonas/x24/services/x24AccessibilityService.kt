package com.jonas.x24.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.jonas.x24.agent.DiagnosticLog
import com.jonas.x24.agent.ScreenElement
import com.jonas.x24.agent.ScreenSnapshot
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * User-enabled AccessibilityService used strictly for user-initiated
 * screen perception (layout tree + on-demand screenshot) and UI control.
 * No background tracking, no Firebase, no hidden uploads.
 */
class x24AccessibilityService : AccessibilityService() {

    companion object {
        const val DEFAULT_MAX_NODES = 140

        @Volatile
        var instance: x24AccessibilityService? = null

        @Volatile
        var lastPackageName: String = ""

        @Volatile
        private var realtimeEnabled: Boolean = false

        @Volatile
        var lastActivityMs: Long = System.currentTimeMillis()

        fun touchActivity() {
            lastActivityMs = System.currentTimeMillis()
        }

        @Volatile
        var onScreenTriggerMatched: ((label: String, appLabel: String) -> Unit)? = null

        data class ScreenTrigger(
            val id: String,
            val matchText: String,
            val note: String,
            val oneShot: Boolean = true
        )

        private val screenTriggers = java.util.concurrent.CopyOnWriteArrayList<ScreenTrigger>()

        fun addScreenTrigger(matchText: String, note: String = "", oneShot: Boolean = true): ScreenTrigger {
            val trig = ScreenTrigger(
                id = java.util.UUID.randomUUID().toString().take(8),
                matchText = matchText.trim(),
                note = note.trim().ifEmpty { "\"${matchText.trim()}\" appeared on screen" },
                oneShot = oneShot
            )
            screenTriggers.add(trig)
            return trig
        }

        fun listScreenTriggersFormatted(): String {
            if (screenTriggers.isEmpty()) return "(No active standing screen watchers.)"
            return screenTriggers.joinToString("\n") { t ->
                "- [${t.id}] watch \"${t.matchText}\" -> ${t.note}${if (t.oneShot) " (one-shot)" else " (repeating)"}"
            }
        }

        fun clearScreenTriggers(): Int {
            val n = screenTriggers.size
            screenTriggers.clear()
            return n
        }

        fun isRealtimeMode(): Boolean = realtimeEnabled

        fun setRealtimeMode(enabled: Boolean) {
            if (realtimeEnabled == enabled) return
            realtimeEnabled = enabled
            DiagnosticLog.log("ACCESS", "Real-Time screen watch -> ${if (enabled) "ON (60ms debounce + 250ms poll)" else "OFF (battery-saving)"}")
            instance?.updateRealtimeLoop(enabled)
        }
    }

    data class ScreenChangeEvent(
        val seq: Long,
        val timestampMs: Long,
        val appLabel: String,
        val packageName: String,
        val diff: String,
        val isAppSwitch: Boolean
    )

    @Volatile
    private var lastSnapshot: ScreenSnapshot? = null
    @Volatile
    private var prevSnapshotForDiff: ScreenSnapshot? = null
    @Volatile
    private var lastWatcherSnapshot: ScreenSnapshot? = null
    @Volatile
    private var lastObservedRevision: Long = 0L
    @Volatile
    private var lastActionTimeMs: Long = 0L

    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val watchExecutor = Executors.newSingleThreadScheduledExecutor()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val recentChanges = ArrayDeque<ScreenChangeEvent>()
    private val changesLock = Any()
    private val screenRevision = AtomicLong(0L)
    private var pendingWatchFuture: ScheduledFuture<*>? = null
    private var realtimePollFuture: ScheduledFuture<*>? = null
    private var companionFuture: ScheduledFuture<*>? = null
    private var companionTickCount: Int = 0

    private val eventCounter = AtomicLong(0L)
    private val changeSignal = Channel<Long>(Channel.CONFLATED)

    private val clockRegex = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\.\\d+)?$")

    private fun isIgnoredPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        if (pkg == packageName || pkg == "com.android.systemui" || pkg == "unknown") return true
        val low = pkg.lowercase()
        // Never treat soft keyboards (Gboard, Xiaomi IME, Samsung Honeyboard) as an app switch!
        return low.contains("inputmethod") || low.contains("gboard") || low.contains("honeyboard") || low.contains("swiftkey")
    }

    fun markActionCompleted() {
        lastActionTimeMs = System.currentTimeMillis()
        touchActivity()
    }

    /**
     * Inline post-tap verification diff so the AI immediately sees if its tap worked
     * (without spending an extra LLM round trip calling read_screen!).
     */
    fun getPostActionDiff(before: ScreenSnapshot?): String {
        val cur = captureSnapshotInternal(maxNodes = DEFAULT_MAX_NODES, updateLastSnapshot = true)
        if (!isIgnoredPackage(cur.packageName)) {
            lastWatcherSnapshot = cur
            lastObservedRevision = screenRevision.get()
        }
        if (before == null) return ""
        if (before.packageName != cur.packageName && !isIgnoredPackage(cur.packageName)) {
            return "\n[Screen switched -> ${cur.appLabel} (${cur.packageName}), ${cur.elements.size} elements]"
        }
        val diff = computeCompactDiff(before, cur, true)
        return if (diff.isEmpty()) {
            "\n[Post-tap diff: no visible change yet]"
        } else {
            val shortLines = diff.lines().take(8).joinToString("\n").take(360)
            "\n[Post-tap diff — live #ids updated]:\n$shortLines"
        }
    }

    private fun updateRealtimeLoop(enabled: Boolean) {
        try {
            realtimePollFuture?.cancel(false)
            realtimePollFuture = null
            if (enabled && !watchExecutor.isShutdown) {
                realtimePollFuture = watchExecutor.scheduleWithFixedDelay({
                    try {
                        recordWatcherSnapshotIfChanged()
                    } catch (_: Exception) {
                    }
                }, 120L, 250L, TimeUnit.MILLISECONDS)
            }
        } catch (_: Exception) {
        }
    }

    private var lastVolUpDownMs = 0L
    private var swallowNextVolUpRelease = false

    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val now = android.os.SystemClock.uptimeMillis()
                val gap = now - lastVolUpDownMs
                if (gap in 40L..420L) {
                    lastVolUpDownMs = 0L
                    swallowNextVolUpRelease = true
                    DiagnosticLog.log("KEY", "Volume-Up double-tap (${gap}ms) -> barge-in / opening Jarvis mic!")
                    try {
                        // #10 True barge-in: silence Azure/Android TTS immediately before opening mic
                        com.jonas.x24.agent.JarvisSession.voice.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        val vib = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                            getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
                        } else {
                            @Suppress("DEPRECATION")
                            getSystemService(android.os.Vibrator::class.java)
                        }
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            vib?.vibrate(android.os.VibrationEffect.createOneShot(45L, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
                        } else {
                            @Suppress("DEPRECATION")
                            vib?.vibrate(45L)
                        }
                    } catch (_: Exception) {
                    }
                    try {
                        // Respect the Bubble OFF toggle: open stealth mic without popping the bubble back alive!
                        val bubbleOn = com.jonas.x24.agent.LocalMemoryStore(this).loadConfig().overlayEnabled
                        JarvisOverlayService.start(this, openAndListen = true, keepHidden = !bubbleOn)
                    } catch (e: Exception) {
                        DiagnosticLog.err("KEY", "Failed to start Jarvis mic on Volume double-tap", e)
                    }
                    return true
                }
                lastVolUpDownMs = now
            } else if (event.action == android.view.KeyEvent.ACTION_UP && swallowNextVolUpRelease) {
                swallowNextVolUpRelease = false
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            val info = serviceInfo
            if (info != null) {
                info.flags = info.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                serviceInfo = info
            }
        } catch (_: Exception) {
        }
        DiagnosticLog.init(this)
        val rt = try {
            val cfg = com.jonas.x24.agent.LocalMemoryStore(this).loadConfig()
            if (cfg.wakeWordEnabled && cfg.picovoiceAccessKey.isNotBlank()) {
                com.jonas.x24.agent.WakeWordEngine.start(this, cfg.picovoiceAccessKey) {
                    mainHandler.post {
                        val intent = android.content.Intent(this, JarvisOverlayService::class.java).apply {
                            action = JarvisOverlayService.ACTION_OPEN_AND_LISTEN
                            putExtra(JarvisOverlayService.EXTRA_KEEP_HIDDEN, !cfg.overlayEnabled)
                            putExtra(JarvisOverlayService.EXTRA_SINGLE_SHOT, true)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
                    }
                }
            }
            cfg.realtimeMode
        } catch (_: Exception) {
            false
        }
        realtimeEnabled = rt
        DiagnosticLog.log("ACCESS", "onServiceConnected (service ACTIVE + watcher ON, realtime=$rt)")
        scheduleWatcherScan(if (rt) 80L else 300L)
        if (rt) updateRealtimeLoop(true)
        startAlwaysOnCompanion()
    }

    private fun startAlwaysOnCompanion() {
        companionFuture?.cancel(false)
        com.jonas.x24.agent.CompanionEngine.startWatchers(this) { hint ->
            deliverProactiveHint(hint)
        }
        companionFuture = watchExecutor.scheduleWithFixedDelay({
            try {
                val ctx = this@x24AccessibilityService
                companionTickCount++
                // #14 Battery & Thermal auto-throttling (turns Real-Time OFF, slows web_watch, pauses Chatty)
                com.jonas.x24.agent.BatteryThrottle.maybeApplyThrottle(ctx)?.let { deliverProactiveHint(it) }
                // #27 Wi-Fi SSID auto-mode switch (campus/study vs home)
                com.jonas.x24.agent.WifiModeWatcher.maybeApply(ctx)?.let { deliverProactiveHint(it) }
                // Run every 30s — even when Floating Bubble is OFF!
                com.jonas.x24.agent.CompanionEngine.tick(ctx)?.let { deliverProactiveHint(it) }
                // Check vitals/unfinished loops/notifications every 2 min (every 4th tick)
                if (companionTickCount % 4 == 0 && !com.jonas.x24.agent.JarvisSession.isRunning) {
                    com.jonas.x24.agent.JarvisSession.ensureInit(ctx)
                    com.jonas.x24.agent.JarvisSession.proactive.checkBackgroundNudge()?.let { deliverProactiveHint(it) }
                }
                // Background weather refresh every 30m
                if (com.jonas.x24.agent.CalendarWeatherHelper.shouldRefreshWeather(ctx)) {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        com.jonas.x24.agent.CalendarWeatherHelper.fetchWeather(ctx)
                    }
                }
                // Standing $0 webpage change watchers (every ~15m, slowed to 45m when throttled)
                if (companionTickCount % 10 == 0 && !com.jonas.x24.agent.JarvisSession.isRunning) {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        com.jonas.x24.agent.WebAgentEngine.maybeCheckWatches(ctx)?.let { deliverProactiveHint(it) }
                    }
                }
                // Optional 'chatty' Co-Pilot AI screen comment (paused when battery/thermal throttled!)
                val cfg = com.jonas.x24.agent.LocalMemoryStore(ctx).loadConfig()
                if (cfg.copilotMode.equals("chatty", true) &&
                    !com.jonas.x24.agent.JarvisSession.isRunning &&
                    !com.jonas.x24.agent.BatteryThrottle.isThrottled(ctx)
                ) {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        com.jonas.x24.agent.CompanionEngine.maybeGenerateChattyComment(ctx)?.let { deliverProactiveHint(it) }
                    }
                }
            } catch (_: Exception) {
            }
        }, 45L, 30L, TimeUnit.SECONDS)
        DiagnosticLog.log("COMPANION", "24/7 proactive companion heartbeat started inside AccessibilityService")
    }

    private fun deliverProactiveHint(hint: String) {
        if (hint.isBlank()) return
        mainHandler.post {
            try {
                val ctx = this@x24AccessibilityService
                com.jonas.x24.agent.JarvisSession.ensureInit(ctx)
                val cfg = com.jonas.x24.agent.JarvisSession.memory.loadConfig()
                DiagnosticLog.log("COMPANION", "Proactive speak: $hint")
                // Speak ONLY — no intrusive notification Toast over active apps!
                if (cfg.voiceOut && !com.jonas.x24.agent.JarvisSession.isRunning) {
                    val expectsReply = hint.trimEnd().endsWith("?")
                    com.jonas.x24.agent.JarvisSession.voice.speak(
                        hint,
                        cfg,
                        onFinished = if (expectsReply) {
                            {
                                if (!com.jonas.x24.agent.JarvisSession.isRunning && !com.jonas.x24.agent.CallAssistant.isInCall) {
                                    val intent = android.content.Intent(ctx, JarvisOverlayService::class.java).apply {
                                        action = JarvisOverlayService.ACTION_OPEN_AND_LISTEN
                                        putExtra(JarvisOverlayService.EXTRA_KEEP_HIDDEN, !cfg.overlayEnabled)
                                        putExtra(JarvisOverlayService.EXTRA_SINGLE_SHOT, true)
                                    }
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        ctx.startForegroundService(intent)
                                    } else {
                                        ctx.startService(intent)
                                    }
                                }
                            }
                        } else null
                    )
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            val pkg = event?.packageName?.toString()
            if (!isIgnoredPackage(pkg)) {
                lastPackageName = pkg!!
                val seq = eventCounter.incrementAndGet()
                changeSignal.trySend(seq)
                // Always-active debounced background watcher (60ms in Real-Time Mode, 320ms normal)
                scheduleWatcherScan(if (realtimeEnabled) 60L else 320L)
            }
        } catch (e: Exception) {
            DiagnosticLog.err("ACCESS", "onAccessibilityEvent ignored", e)
        }
    }

    private fun scheduleWatcherScan(delayMs: Long) {
        try {
            pendingWatchFuture?.cancel(false)
            pendingWatchFuture = watchExecutor.schedule({
                try {
                    recordWatcherSnapshotIfChanged()
                } catch (_: Exception) {
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }
    }

    private fun recordWatcherSnapshotIfChanged() {
        val current = captureSnapshotInternal(maxNodes = DEFAULT_MAX_NODES, updateLastSnapshot = false)
        if (isIgnoredPackage(current.packageName) || current.elements.isEmpty()) return

        // Evaluate zero-token standing screen watchers
        if (screenTriggers.isNotEmpty()) {
            for (trig in screenTriggers.toList()) {
                val hit = current.elements.any { it.label.contains(trig.matchText, ignoreCase = true) }
                if (hit) {
                    if (trig.oneShot) screenTriggers.remove(trig)
                    DiagnosticLog.log("WATCH", "Trigger matched [${trig.id}] \"${trig.matchText}\" in ${current.appLabel}")
                    onScreenTriggerMatched?.invoke(trig.note, current.appLabel)
                }
            }
        }

        val prev = lastWatcherSnapshot
        if (prev == null) {
            lastWatcherSnapshot = current
            return
        }

        if (current.packageName != prev.packageName) {
            val summary = "Switched ${prev.appLabel} -> ${current.appLabel} (${current.packageName})"
            pushChangeEvent(current.appLabel, current.packageName, summary, isAppSwitch = true)
            lastWatcherSnapshot = current
            return
        }

        val prevKeys = elementFingerprints(prev, true)
        val curKeys = elementFingerprints(current, true)
        if (curKeys != prevKeys) {
            val diff = computeCompactDiff(prev, current, true)
            if (diff.isNotEmpty()) {
                pushChangeEvent(current.appLabel, current.packageName, diff.take(420), isAppSwitch = false)
                lastWatcherSnapshot = current
            }
        }
    }

    private fun pushChangeEvent(appLabel: String, pkg: String, diff: String, isAppSwitch: Boolean) {
        val seq = screenRevision.incrementAndGet()
        synchronized(changesLock) {
            recentChanges.addLast(
                ScreenChangeEvent(
                    seq = seq,
                    timestampMs = System.currentTimeMillis(),
                    appLabel = appLabel,
                    packageName = pkg,
                    diff = diff,
                    isAppSwitch = isAppSwitch
                )
            )
            while (recentChanges.size > 12) recentChanges.removeFirst()
        }
        changeSignal.trySend(eventCounter.incrementAndGet())
    }

    /**
     * Returns compact buffered screen transitions recorded while the AI was thinking
     * or between turns (0 polling, 0 tokens wasted while idle).
     */
    fun peekRecentChangesForPrompt(maxItems: Int = 3): String {
        val now = System.currentTimeMillis()
        val unseen = synchronized(changesLock) {
            recentChanges.filter { it.seq > lastObservedRevision }.takeLast(maxItems)
        }
        if (unseen.isEmpty()) return ""
        return unseen.joinToString("\n") { ev ->
            val ago = String.format(Locale.US, "%.1fs", ((now - ev.timestampMs).coerceAtLeast(0L)) / 1000.0)
            val compact = ev.diff.replace("\n", " | ").take(200)
            "[$ago ago] ${ev.appLabel}: $compact"
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        DiagnosticLog.log("ACCESS", "onUnbind (system detached AccessibilityService!)")
        instance = null
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        DiagnosticLog.log("ACCESS", "onInterrupt")
    }

    override fun onDestroy() {
        super.onDestroy()
        DiagnosticLog.log("ACCESS", "onDestroy (process stopping or service disabled)")
        instance = null
        companionFuture?.cancel(false)
        com.jonas.x24.agent.WakeWordEngine.stop()
        com.jonas.x24.agent.CompanionEngine.stopWatchers(this)
        realtimePollFuture?.cancel(false)
        pendingWatchFuture?.cancel(false)
        watchExecutor.shutdownNow()
        screenshotExecutor.shutdownNow()
    }

    /**
     * Continuous event-driven watcher (0 LLM tokens while waiting!).
     * FIRST checks if the always-active watcher already captured a fresh post-action change.
     * Uses ultra-fast 80ms debounce / 220ms fallback when Real-Time Mode is active.
     */
    suspend fun waitForMeaningfulChange(
        timeoutSeconds: Int = 30,
        ignoreClocks: Boolean = true,
        watchText: String = ""
    ): Pair<Boolean, String> {
        val targetText = watchText.trim()
        val freshCutoffMs = lastActionTimeMs - 150L

        // 1. Instant catch-up: only return events that occurred AFTER the last user/AI action (no stale 26s diffs!)
        if (targetText.isEmpty() && screenRevision.get() > lastObservedRevision) {
            val buffered = synchronized(changesLock) {
                recentChanges.filter { it.seq > lastObservedRevision && it.timestampMs >= freshCutoffMs }.takeLast(3)
            }
            if (buffered.isNotEmpty()) {
                // Refresh lastSnapshot so live #ids match the latest screen immediately
                captureSnapshotInternal(maxNodes = DEFAULT_MAX_NODES, updateLastSnapshot = true)
                lastObservedRevision = screenRevision.get()
                val now = System.currentTimeMillis()
                val body = buffered.joinToString("\n") { ev ->
                    val ago = String.format(Locale.US, "%.1fs", ((now - ev.timestampMs).coerceAtLeast(0L)) / 1000.0)
                    "[Changed $ago ago in ${ev.appLabel}]\n${ev.diff}"
                }
                return true to "$body\n(Live #ids updated — tap_element directly without calling read_screen.)"
            }
        }

        val baseline = captureSnapshotInternal(maxNodes = DEFAULT_MAX_NODES, updateLastSnapshot = true)
        val baseKeys = elementFingerprints(baseline, ignoreClocks)
        val baselineRev = screenRevision.get()
        lastObservedRevision = baselineRev
        lastWatcherSnapshot = baseline
        val deadline = System.currentTimeMillis() + (timeoutSeconds.coerceIn(2, 120) * 1000L)
        val startMs = System.currentTimeMillis()

        // Drain any stale event before waiting
        while (changeSignal.tryReceive().isSuccess) {}

        while (System.currentTimeMillis() < deadline) {
            val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(80L)
            val pollWaitMs = if (realtimeEnabled) 220L else 1200L
            val debounceMs = if (realtimeEnabled) 80L else 260L
            withTimeoutOrNull(minOf(remain, pollWaitMs)) {
                changeSignal.receive()
            }
            kotlinx.coroutines.delay(debounceMs)

            val current = captureSnapshotInternal(maxNodes = DEFAULT_MAX_NODES, updateLastSnapshot = true)
            // Never trigger on Jarvis's own bubble/window or SystemUI
            if (isIgnoredPackage(current.packageName)) continue

            if (!isIgnoredPackage(baseline.packageName) && current.packageName != baseline.packageName) {
                lastObservedRevision = screenRevision.get()
                lastWatcherSnapshot = current
                val secs = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - startMs) / 1000.0)
                return true to "App changed after ${secs}s -> ${current.appLabel} (${current.packageName}):\n${current.toPromptSummary(60)}"
            }

            if (targetText.isNotEmpty()) {
                val matched = current.elements.firstOrNull {
                    it.label.contains(targetText, ignoreCase = true)
                }
                if (matched != null) {
                    lastObservedRevision = screenRevision.get()
                    lastWatcherSnapshot = current
                    val secs = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - startMs) / 1000.0)
                    return true to "Matched \"$targetText\" after ${secs}s:\n${matched.toCompactLine()}"
                }
                continue
            }

            val curKeys = elementFingerprints(current, ignoreClocks)
            if (curKeys != baseKeys) {
                val diff = computeCompactDiff(baseline, current, ignoreClocks)
                if (diff.isNotEmpty()) {
                    lastObservedRevision = screenRevision.get()
                    lastWatcherSnapshot = current
                    val secs = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - startMs) / 1000.0)
                    return true to "Screen changed after ${secs}s in ${current.appLabel} (${current.packageName}):\n$diff\n(Live #ids updated — tap_element directly without calling read_screen.)"
                }
            }
        }

        return false to "No meaningful change after ${timeoutSeconds}s in ${baseline.appLabel} (clocks ignored=$ignoreClocks)."
    }

    /**
     * Returns either a compact diff vs the previous snapshot of the same app
     * (saves ~80-90% tokens during repeated reads!) or the full snapshot when forced/changed.
     */
    fun captureSnapshotOrDiff(maxNodes: Int = DEFAULT_MAX_NODES, forceFull: Boolean = false): String {
        val prev = prevSnapshotForDiff
        val cur = captureSnapshotInternal(maxNodes, updateLastSnapshot = true)
        prevSnapshotForDiff = cur
        if (!isIgnoredPackage(cur.packageName)) {
            lastWatcherSnapshot = cur
            lastObservedRevision = screenRevision.get()
        }
        if (!forceFull && prev != null && prev.packageName == cur.packageName && cur.elements.isNotEmpty()) {
            val prevKeys = elementFingerprints(prev, true)
            val curKeys = elementFingerprints(cur, true)
            if (prevKeys == curKeys) {
                return "App: ${cur.appLabel} (${cur.packageName}) — NO MEANINGFUL CHANGE since last read (${cur.elements.size} elements)."
            }
            val diff = computeCompactDiff(prev, cur, true)
            val addedCount = diff.lines().count { it.startsWith("+ ") || it.startsWith("- ") }
            if (diff.isNotEmpty() && addedCount <= 28 && diff.length < 1800) {
                return "App: ${cur.appLabel} (${cur.packageName}) — DIFF (${cur.elements.size} total elements):\n$diff"
            }
        }
        return cur.toPromptSummary(maxNodes)
    }

    private fun isClockLike(label: String): Boolean =
        clockRegex.matches(label) || label.contains("Auto-abort in", ignoreCase = true)

    private fun elementFingerprints(snap: ScreenSnapshot, ignoreClocks: Boolean): Set<String> {
        val out = LinkedHashSet<String>(snap.elements.size)
        for (el in snap.elements) {
            val lbl = el.label.trim()
            if (ignoreClocks && isClockLike(lbl)) continue
            out.add("${el.role}|$lbl|${el.left},${el.top},${el.right},${el.bottom}")
        }
        return out
    }

    private fun computeCompactDiff(
        oldSnap: ScreenSnapshot,
        newSnap: ScreenSnapshot,
        ignoreClocks: Boolean
    ): String {
        val oldMap = LinkedHashMap<String, ScreenElement>()
        for (el in oldSnap.elements) {
            val lbl = el.label.trim()
            if (ignoreClocks && isClockLike(lbl)) continue
            oldMap["${el.role}|$lbl|${el.left},${el.top}"] = el
        }
        val newMap = LinkedHashMap<String, ScreenElement>()
        for (el in newSnap.elements) {
            val lbl = el.label.trim()
            if (ignoreClocks && isClockLike(lbl)) continue
            newMap["${el.role}|$lbl|${el.left},${el.top}"] = el
        }
        val added = newMap.entries.filter { it.key !in oldMap }.map { "+ ${it.value.toCompactLine()}" }
        val removed = oldMap.entries.filter { it.key !in newMap }.map { "- ${it.value.toCompactLine()}" }
        if (added.isEmpty() && removed.isEmpty()) return ""
        val sb = StringBuilder()
        added.take(24).forEach { sb.append(it).append('\n') }
        if (added.size > 24) sb.append("... (+${added.size - 24} more added)\n")
        removed.take(20).forEach { sb.append(it).append('\n') }
        if (removed.size > 20) sb.append("... (-${removed.size - 20} more removed)\n")
        return sb.toString().trim()
    }

    fun getLastSnapshot(): ScreenSnapshot? = lastSnapshot

    /**
     * Returns the topmost real application window, skipping Jarvis's own Floating Bubble
     * overlay and System UI so read_screen / tap_element target the app underneath.
     */
    private fun getTargetRoot(): AccessibilityNodeInfo? {
        try {
            val allWindows = windows
            if (!allWindows.isNullOrEmpty()) {
                val sorted = allWindows
                    .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                    .sortedByDescending { it.layer }
                for (w in sorted) {
                    val r = try { w.root } catch (_: Exception) { null } ?: continue
                    val pkg = r.packageName?.toString().orEmpty()
                    if (!isIgnoredPackage(pkg)) {
                        return r
                    }
                }
            }
        } catch (_: Exception) {
        }
        val active = try { rootInActiveWindow } catch (_: Exception) { null }
        val activePkg = active?.packageName?.toString()
        return if (!isIgnoredPackage(activePkg)) active else null
    }

    fun captureSnapshot(maxNodes: Int = 140): ScreenSnapshot =
        captureSnapshotInternal(maxNodes = maxNodes, updateLastSnapshot = true)

    private fun captureSnapshotInternal(maxNodes: Int, updateLastSnapshot: Boolean): ScreenSnapshot {
        val metrics = resources.displayMetrics
        val root = getTargetRoot()
        val pkg = root?.packageName?.toString() ?: lastPackageName.ifBlank { "unknown" }
        val appLabel = resolveAppLabel(pkg)

        if (root == null) {
            val empty = ScreenSnapshot(
                packageName = pkg,
                appLabel = appLabel,
                width = metrics.widthPixels,
                height = metrics.heightPixels,
                elements = emptyList()
            )
            if (updateLastSnapshot) lastSnapshot = empty
            return empty
        }

        val elements = mutableListOf<ScreenElement>()
        var nextId = 1
        try {
            traverseForSnapshot(root, elements, { nextId++ }, maxNodes, depth = 0)
        } catch (e: Exception) {
            DiagnosticLog.err("ACCESS", "captureSnapshot partial traversal", e)
        }

        val snapshot = ScreenSnapshot(
            packageName = pkg,
            appLabel = appLabel,
            width = metrics.widthPixels,
            height = metrics.heightPixels,
            elements = elements
        )
        if (updateLastSnapshot) lastSnapshot = snapshot
        return snapshot
    }

    private fun traverseForSnapshot(
        node: AccessibilityNodeInfo?,
        out: MutableList<ScreenElement>,
        allocId: () -> Int,
        maxNodes: Int,
        depth: Int
    ) {
        if (node == null || out.size >= maxNodes || depth > 18) return

        val text = try { node.text?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
        val desc = try { node.contentDescription?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
        val isPassword = try { node.isPassword } catch (_: Exception) { false }
        val isClickable = try { node.isClickable } catch (_: Exception) { false }
        val isEditable = try { node.isEditable } catch (_: Exception) { false }
        val isScrollable = try { node.isScrollable } catch (_: Exception) { false }
        val isCheckable = try { node.isCheckable } catch (_: Exception) { false }
        val visible = try { node.isVisibleToUser } catch (_: Exception) { false }

        val label = when {
            isPassword -> "<masked password>"
            text.isNotEmpty() -> text
            desc.isNotEmpty() -> desc
            isEditable -> "Input field"
            isScrollable -> "Scrollable area"
            else -> ""
        }

        val hasMeaning = label.isNotEmpty() || isClickable || isEditable || isScrollable
        if (hasMeaning && visible) {
            val bounds = Rect()
            try { node.getBoundsInScreen(bounds) } catch (_: Exception) {}
            if (bounds.width() > 0 && bounds.height() > 0) {
                val cls = try { node.className?.toString()?.substringAfterLast('.') ?: "View" } catch (_: Exception) { "View" }
                val role = when {
                    isPassword -> "Password"
                    isEditable -> "Input"
                    isCheckable -> "Switch"
                    isClickable && cls.contains("Image", true) -> "IconButton"
                    isClickable -> "Button"
                    isScrollable -> "Scroll"
                    cls.contains("Tab", true) -> "Tab"
                    else -> "Text"
                }
                val simpleId = try { node.viewIdResourceName?.substringAfterLast("/") } catch (_: Exception) { null }
                val displayLabel = if (label.isEmpty()) cls else label
                out.add(
                    ScreenElement(
                        id = allocId(),
                        role = role,
                        label = displayLabel.take(240),
                        viewId = simpleId,
                        left = bounds.left,
                        top = bounds.top,
                        right = bounds.right,
                        bottom = bounds.bottom,
                        clickable = isClickable,
                        editable = isEditable,
                        scrollable = isScrollable,
                        checked = if (isCheckable) (try { node.isChecked } catch (_: Exception) { null }) else null,
                        isPassword = isPassword
                    )
                )
            }
        }

        val count = try { node.childCount } catch (_: Exception) { 0 }
        for (i in 0 until count) {
            if (out.size >= maxNodes) break
            val child = try { node.getChild(i) } catch (_: Exception) { null }
            traverseForSnapshot(child, out, allocId, maxNodes, depth + 1)
        }
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg.isBlank() || pkg == "unknown") return "Unknown"
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    /**
     * Captures a downscaled JPEG base64 screenshot on demand (Android 11+).
     * Only invoked when the user explicitly requests vision or triggers a task needing visual inspection.
     */
    suspend fun takeScreenshotBase64(maxWidth: Int = 768, jpegQuality: Int = 70): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hwBuffer = screenshot.hardwareBuffer
                            try {
                                val wrapped = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                                if (wrapped == null) {
                                    if (cont.isActive) cont.resume(null)
                                    return
                                }
                                val soft = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                                wrapped.recycle()
                                val scaled = if (soft.width > maxWidth) {
                                    val ratio = maxWidth.toFloat() / soft.width.toFloat()
                                    val targetH = (soft.height * ratio).toInt().coerceAtLeast(1)
                                    val s = Bitmap.createScaledBitmap(soft, maxWidth, targetH, true)
                                    soft.recycle()
                                    s
                                } else {
                                    soft
                                }
                                val baos = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
                                scaled.recycle()
                                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                DiagnosticLog.log("ACCESS", "Screenshot captured (${b64.length} b64 chars)")
                                if (cont.isActive) cont.resume(b64)
                            } catch (e: Exception) {
                                DiagnosticLog.err("ACCESS", "Screenshot encode error", e)
                                if (cont.isActive) cont.resume(null)
                            } finally {
                                try { hwBuffer.close() } catch (_: Exception) {}
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            DiagnosticLog.log("ACCESS", "takeScreenshot failed errorCode=$errorCode")
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e("JarvisAccess", "takeScreenshot exception", e)
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    // --- UI Actions ---

    fun performGlobal(action: Int): Boolean = performGlobalAction(action)

    fun tapElementById(id: Int): Pair<Boolean, String> {
        val el = lastSnapshot?.elements?.firstOrNull { it.id == id }
            ?: return false to "Element #$id not found in latest snapshot. Call read_screen first."
        tapCoords(el.centerX, el.centerY)
        return true to "Tapped #$id (${el.role} \"${el.label.take(40)}\") at (${el.centerX.toInt()},${el.centerY.toInt()})."
    }

    /**
     * Zero-miss tap: verifies #id still matches expectLabel before tapping;
     * if a scrolling list/move-bar shifted IDs, falls back cleanly to tapping by label!
     */
    fun tapElementByIdOrLabel(id: Int, expectLabel: String): Pair<Boolean, String> {
        val expected = expectLabel.trim()
        val el = lastSnapshot?.elements?.firstOrNull { it.id == id }
        if (el != null && (expected.isEmpty() || el.label.contains(expected, ignoreCase = true))) {
            tapCoords(el.centerX, el.centerY)
            return true to "Tapped #$id (${el.role} \"${el.label.take(40)}\") at (${el.centerX.toInt()},${el.centerY.toInt()})."
        }
        if (expected.isNotEmpty() && clickNodeByText(expected)) {
            return true to "ID #$id shifted — auto-recovered by tapping label \"$expected\"."
        }
        if (el != null) {
            return false to "Element #$id is now \"${el.label.take(40)}\" (expected \"$expected\"). Call read_screen or tap_text."
        }
        return false to "Element #$id (\"$expected\") not found. Call read_screen or tap_text."
    }

    fun longPressElementById(id: Int): Pair<Boolean, String> {
        val el = lastSnapshot?.elements?.firstOrNull { it.id == id }
            ?: return false to "Element #$id not found in latest snapshot."
        longClick(el.centerX, el.centerY)
        return true to "Long-pressed #$id (${el.role} \"${el.label.take(40)}\")."
    }

    fun getCurrentPackageName(): String {
        return try {
            getTargetRoot()?.packageName?.toString()?.takeIf { it.isNotBlank() }
                ?: lastPackageName
        } catch (_: Exception) {
            lastPackageName
        }
    }

    /** Lightweight fingerprint of the visible screen used to auto-verify fast taps. */
    fun getScreenSignature(): String {
        return try {
            val snap = captureSnapshot(maxNodes = 40)
            val labels = snap.elements.take(15).joinToString("|") { "${it.role}:${it.label.take(18)}" }
            "${snap.packageName}#${snap.elements.size}#${labels.hashCode()}"
        } catch (_: Exception) {
            ""
        }
    }

    fun getLastElement(id: Int): ScreenElement? =
        lastSnapshot?.elements?.firstOrNull { it.id == id }

    fun tapByViewId(simpleOrFullViewId: String): Boolean {
        val root = getTargetRoot() ?: return false
        val target = simpleOrFullViewId.trim()
        if (target.isEmpty()) return false
        val pkg = root.packageName?.toString().orEmpty()
        val fullId = if (target.contains(":id/")) target else if (pkg.isNotBlank()) "$pkg:id/$target" else target
        val nodes = try {
            root.findAccessibilityNodeInfosByViewId(fullId)
        } catch (_: Exception) {
            null
        }
        if (!nodes.isNullOrEmpty()) {
            for (n in nodes) {
                if (performClickAncestor(n)) return true
            }
        }
        // Fallback traversal matching suffix
        return traverseAndClickByViewId(root, target.substringAfterLast("/"))
    }

    private fun traverseAndClickByViewId(node: AccessibilityNodeInfo?, suffix: String): Boolean {
        if (node == null) return false
        val id = node.viewIdResourceName?.substringAfterLast("/")
        if (id != null && id.equals(suffix, ignoreCase = true) && node.isVisibleToUser) {
            if (performClickAncestor(node)) return true
        }
        for (i in 0 until node.childCount) {
            if (traverseAndClickByViewId(node.getChild(i), suffix)) return true
        }
        return false
    }

    fun tapNormalized(normX: Float, normY: Float): Boolean {
        if (normX !in 0f..1f || normY !in 0f..1f) return false
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        tapCoords(w * normX, h * normY)
        return true
    }

    fun tapCoords(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, null, null)
    }

    fun longClick(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 750))
            .build()
        dispatchGesture(gesture, null, null)
    }

    fun scroll(direction: String): Boolean {
        val dir = direction.uppercase()
        return swipe(
            when (dir) {
                "DOWN" -> "UP" // content scrolls down -> finger swipes up
                "UP" -> "DOWN"
                "LEFT" -> "RIGHT"
                "RIGHT" -> "LEFT"
                else -> "UP"
            }
        )
    }

    fun swipe(direction: String): Boolean {
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val dy = h * 0.28f
        val dx = w * 0.35f

        val (sx, sy, ex, ey) = when (direction.uppercase()) {
            "UP" -> floatArrayOf(cx, cy + dy, cx, cy - dy)
            "DOWN" -> floatArrayOf(cx, cy - dy, cx, cy + dy)
            "LEFT" -> floatArrayOf(cx + dx, cy, cx - dx, cy)
            "RIGHT" -> floatArrayOf(cx - dx, cy, cx + dx, cy)
            else -> return false
        }

        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 320))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun clickNodeByText(targetText: String): Boolean {
        val root = getTargetRoot() ?: return false
        val nodes = root.findAccessibilityNodeInfosByText(targetText)
        if (!nodes.isNullOrEmpty()) {
            for (node in nodes) {
                if (performClickAncestor(node)) return true
            }
        }
        return traverseAndClick(root, targetText, longPress = false)
    }

    fun longClickText(targetText: String): Boolean {
        val root = getTargetRoot() ?: return false
        val nodes = root.findAccessibilityNodeInfosByText(targetText)
        if (!nodes.isNullOrEmpty()) {
            for (node in nodes) {
                if (performLongClickAncestor(node)) return true
            }
        }
        return traverseAndClick(root, targetText, longPress = true)
    }

    private fun traverseAndClick(node: AccessibilityNodeInfo?, target: String, longPress: Boolean): Boolean {
        if (node == null) return false
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.contains(target, ignoreCase = true) || desc.contains(target, ignoreCase = true)) {
            if (if (longPress) performLongClickAncestor(node) else performClickAncestor(node)) {
                return true
            }
        }
        for (i in 0 until node.childCount) {
            if (traverseAndClick(node.getChild(i), target, longPress)) return true
        }
        return false
    }

    private fun performClickAncestor(node: AccessibilityNodeInfo?): Boolean {
        var cur = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable) return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun performLongClickAncestor(node: AccessibilityNodeInfo?): Boolean {
        var cur = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isLongClickable) return cur.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            cur = cur.parent
            depth++
        }
        return false
    }

    fun inputText(text: String, elementId: Int? = null): Pair<Boolean, String> {
        // Optional tap on specific element first to focus it
        if (elementId != null && elementId > 0) {
            val target = lastSnapshot?.elements?.firstOrNull { it.id == elementId }
                ?: return false to "Input element #$elementId not found."
            if (target.isPassword) {
                return false to "Refused to type into a password field for safety."
            }
            tapCoords(target.centerX, target.centerY)
            try { Thread.sleep(220) } catch (_: Exception) {}
        }

        val root = getTargetRoot() ?: return false to "No active window to type into."
        var node: AccessibilityNodeInfo? = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null || !node.isEditable) {
            node = findFirstEditableNode(root)
        }
        if (node == null) {
            return false to "No editable input field found on screen."
        }
        if (node.isPassword) {
            return false to "Refused to type into a password field for safety."
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return if (ok) {
            true to "Typed \"${text.take(60)}\"."
        } else {
            false to "Could not set text in the target input field."
        }
    }

    private fun findFirstEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditableNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    /**
     * Reads the FULL untruncated tail of Termux's terminal_view canvas (preserves newlines!).
     * Solves the 90-char UI label cap that blinded Jarvis to agy's full replies.
     */
    fun getRawTerminalText(maxChars: Int = 4500): String {
        fun searchNode(node: AccessibilityNodeInfo?): String? {
            if (node == null) return null
            val vid = node.viewIdResourceName.orEmpty()
            val txt = (node.text?.toString() ?: node.contentDescription?.toString()).orEmpty()
            if (vid.contains("terminal_view", ignoreCase = true) && txt.isNotBlank()) {
                return txt
            }
            var best: String? = null
            for (i in 0 until node.childCount) {
                val res = searchNode(node.getChild(i))
                if (res != null && (best == null || res.length > best.length)) best = res
            }
            return best
        }
        return try {
            val fromActive = searchNode(getTargetRoot())
            val found = if (!fromActive.isNullOrBlank()) fromActive else {
                var winBest: String? = null
                for (win in windows.orEmpty()) {
                    if (win.root?.packageName?.toString() == "com.termux") {
                        val r = searchNode(win.root)
                        if (r != null && (winBest == null || r.length > winBest.length)) winBest = r
                    }
                }
                winBest
            }
            found?.trimEnd()?.takeLast(maxChars).orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Bulletproof paste helper for plain Termux:
     * tries 3 clean long-press spots (avoiding center links/words when Gboard shrinks Termux)
     * and matches "Paste" case-insensitively across all interactive windows.
     */
    fun pasteMenuInTermux(): Boolean {
        // 1. If user has PASTE in Termux extra-keys row, tap it directly (instant, zero long-press!)
        if (clickNodeByTextAnyWindow("PASTE") || clickNodeByTextAnyWindow("Paste")) {
            DiagnosticLog.log("KEY", "pasteMenuInTermux hit existing Paste button")
            return true
        }
        val dm = resources.displayMetrics
        val spots = listOf(
            0.82f to 0.22f,
            0.50f to 0.22f,
            0.25f to 0.22f,
            0.50f to 0.16f,
            0.50f to 0.30f,
            0.50f to 0.42f
        )
        for ((fx, fy) in spots) {
            longClick(dm.widthPixels * fx, dm.heightPixels * fy)
            try { Thread.sleep(680L) } catch (_: InterruptedException) {}
            if (clickNodeByTextAnyWindow("Paste") || clickNodeByTextAnyWindow("PASTE")) {
                DiagnosticLog.log("KEY", "pasteMenuInTermux hit Paste via spot ($fx,$fy)")
                return true
            }
            try { Thread.sleep(360L) } catch (_: InterruptedException) {}
            if (clickNodeByTextAnyWindow("Paste") || clickNodeByTextAnyWindow("PASTE")) {
                DiagnosticLog.log("KEY", "pasteMenuInTermux hit Paste retry via spot ($fx,$fy)")
                return true
            }
        }
        return false
    }

    /** Searches active window AND all interactive windows (e.g. popup Paste menu, IME toolbar). */
    fun clickNodeByTextAnyWindow(targetText: String): Boolean {
        if (clickNodeByText(targetText)) return true
        return try {
            for (win in windows.orEmpty()) {
                val r = win.root ?: continue
                val nodes = r.findAccessibilityNodeInfosByText(targetText)
                if (!nodes.isNullOrEmpty()) {
                    for (node in nodes) {
                        if (performClickAncestor(node)) return true
                    }
                }
                if (traverseAndClick(r, targetText, longPress = false)) return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Multi-strategy ENTER sender specifically built for plain Termux + Gboard:
     *   1. Termux extra-key row ("ENTER", "↵", "↩") across all windows
     *   2. Soft keyboard (TYPE_INPUT_METHOD) Enter/Return/Send/Done/Go key
     *   3. ACTION_IME_ENTER on focused input node
     *   4. Fallback tap on bottom-right Enter key of visible IME window
     */
    fun pressTermuxEnter(): Boolean {
        val enterGlyphs = listOf("↵", "↩", "⏎", "ENTER", "Enter", "Return", "Send", "Submit", "Go", "Done")
        try {
            // 1. Termux extra-key toolbar or any app window button
            val termRoot = getTargetRoot()
            if (termRoot != null) {
                for (g in enterGlyphs) {
                    val found = termRoot.findAccessibilityNodeInfosByText(g)
                    if (!found.isNullOrEmpty()) {
                        for (n in found) {
                            val lbl = (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim()
                            if (lbl.equals(g, ignoreCase = true) && performClickAncestor(n)) {
                                DiagnosticLog.log("KEY", "pressTermuxEnter hit Termux key '$lbl'")
                                return true
                            }
                        }
                    }
                }
                // 2. ACTION_IME_ENTER on focused input
                val focus = termRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focus != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (focus.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                        DiagnosticLog.log("KEY", "pressTermuxEnter hit ACTION_IME_ENTER")
                        return true
                    }
                }
            }
            // 3. Soft keyboard (Gboard / IME) interactive window
            var imeBounds: Rect? = null
            for (win in windows.orEmpty()) {
                val r = win.root ?: continue
                if (win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    val b = Rect()
                    win.getBoundsInScreen(b)
                    if (b.height() > 100 && b.width() > 200) imeBounds = b
                    for (g in listOf("Enter", "Return", "Send", "Go", "Done", "Search", "Next", "↵", "↩")) {
                        val found = r.findAccessibilityNodeInfosByText(g)
                        if (!found.isNullOrEmpty()) {
                            for (n in found) {
                                val desc = (n.contentDescription?.toString() ?: n.text?.toString() ?: "").trim()
                                if (desc.contains(g, ignoreCase = true) && performClickAncestor(n)) {
                                    DiagnosticLog.log("KEY", "pressTermuxEnter hit IME key '$desc'")
                                    return true
                                }
                            }
                        }
                    }
                    // Also try recursive exact/desc match inside IME window
                    val imeKey = findImeEnterNode(r)
                    if (imeKey != null && performClickAncestor(imeKey)) {
                        DiagnosticLog.log("KEY", "pressTermuxEnter hit IME node '${imeKey.contentDescription ?: imeKey.text}'")
                        return true
                    }
                }
            }
            // 4. Last-resort geometric tap on bottom-right Enter key of visible IME keyboard
            if (imeBounds != null) {
                val tapX = imeBounds.right - imeBounds.width() * 0.085f
                val tapY = imeBounds.bottom - imeBounds.height() * 0.16f
                tapCoords(tapX, tapY)
                DiagnosticLog.log("KEY", "pressTermuxEnter tapped IME bottom-right (${tapX.toInt()},${tapY.toInt()})")
                return true
            }
        } catch (e: Exception) {
            DiagnosticLog.err("KEY", "pressTermuxEnter error", e)
        }
        return false
    }

    /**
     * Taps the Termux terminal area once to wake an auto-hidden soft keyboard (e.g. Gboard)
     * after long agy runs, without invoking the long-press Paste popup.
     */
    fun wakeTermuxKeyboard(): Boolean {
        return try {
            val dm = resources.displayMetrics
            val x = dm.widthPixels * 0.50f
            val y = dm.heightPixels * 0.28f
            tapCoords(x, y)
            DiagnosticLog.log("KEY", "wakeTermuxKeyboard tapped (${x.toInt()},${y.toInt()}) to reveal IME")
            true
        } catch (e: Exception) {
            DiagnosticLog.err("KEY", "wakeTermuxKeyboard error", e)
            false
        }
    }

    private fun findImeEnterNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = (node.contentDescription?.toString() ?: node.text?.toString() ?: "").lowercase().trim()
        if (desc.isNotEmpty() && (desc == "enter" || desc == "return" || desc == "done" || desc == "send" ||
                desc == "go" || desc.contains("newline") || desc.contains("new line") || desc.contains("↵") || desc.contains("↩"))) {
            if (node.isVisibleToUser) return node
        }
        for (i in 0 until node.childCount) {
            val found = findImeEnterNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    fun pressEnterOrSubmit(): Boolean {
        val root = getTargetRoot() ?: return pressTermuxEnter()
        val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focus != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ok = focus.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            if (ok) return true
        }
        val labels = listOf("Search", "Send", "Submit", "Done", "Go", "Enter")
        for (label in labels) {
            val nodes = root.findAccessibilityNodeInfosByText(label)
            if (!nodes.isNullOrEmpty()) {
                for (n in nodes) {
                    if (performClickAncestor(n)) return true
                }
            }
        }
        return pressTermuxEnter()
    }
}
