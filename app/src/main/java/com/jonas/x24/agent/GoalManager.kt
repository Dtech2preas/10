package com.jonas.x24.agent

import android.content.Context

data class GoalState(
    val active: Boolean = false,
    val title: String = "",
    val idleTimeoutSecs: Int = 10,
    val nudgeText: String = "continue",
    val startedAtMs: Long = 0L,
    val lastProgressMs: Long = 0L,
    val lastNudgeMs: Long = 0L,
    val nudgeCount: Int = 0,
    val backoffUntilMs: Long = 0L
)

/**
 * Persistent continuous Goal engine.
 * Keeps a long-running objective active until explicitly declared finished
 * (`complete_goal` / `cancel_goal`). A periodic watchdog sends `"continue"`
 * automatically whenever Jarvis has been idle longer than `idleTimeoutSecs`.
 * Automatically backs off on HTTP 429 / spend-cap errors so it never spams the API.
 */
object GoalManager {

    private const val PREFS = "jarvis_goal_prefs"
    private const val KEY_ACTIVE = "active"
    private const val KEY_TITLE = "title"
    private const val KEY_IDLE_SECS = "idle_secs"
    private const val KEY_NUDGE_TEXT = "nudge_text"
    private const val KEY_STARTED_AT = "started_at"
    private const val KEY_LAST_PROGRESS = "last_progress"
    private const val KEY_LAST_NUDGE = "last_nudge"
    private const val KEY_NUDGE_COUNT = "nudge_count"
    private const val KEY_BACKOFF_UNTIL = "backoff_until"
    private const val KEY_AGY_SESSION = "active_agy_session"

    private const val MAX_CONSECUTIVE_NUDGES = 120
    private val recentActions = java.util.ArrayDeque<String>()
    private val actionsLock = Any()

    fun recordAction(context: Context, appPkg: String, toolName: String, summary: String, ok: Boolean) {
        if (!prefs(context).getBoolean(KEY_ACTIVE, false)) return
        val timeStr = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val shortApp = appPkg.substringAfterLast('.').ifBlank { "?" }
        val status = if (ok) "OK" else "ERR"
        val entry = "[$timeStr $shortApp] $toolName $status: ${summary.replace(Regex("\\s+"), " ").take(80)}"
        synchronized(actionsLock) {
            recentActions.addLast(entry)
            while (recentActions.size > 6) recentActions.removeFirst()
        }
        markProgress(context)
    }

    fun getRecentActionsSummary(): String {
        synchronized(actionsLock) {
            if (recentActions.isEmpty()) return ""
            return recentActions.joinToString("\n") { "  • $it" }
        }
    }

    fun buildWakePrompt(context: Context): String {
        val s = load(context)
        val idleSecs = ((System.currentTimeMillis() - s.lastProgressMs).coerceAtLeast(0L)) / 1000L
        val lastLog = getRecentActionsSummary()
        return buildString {
            append(s.nudgeText)
            append(" [GOAL WATCHDOG: active=\"${s.title}\", idle ${idleSecs}s, wake #${s.nudgeCount}.")
            if (lastLog.isNotBlank()) {
                append(" Last actions:\n$lastLog\n")
            }
            append(" Look at the live screen, understand what changed or failed, and IMMEDIATELY execute the next best tool_call (or wait_for_change if genuinely waiting for external output) — do NOT sit idle!]")
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): GoalState {
        val p = prefs(context)
        return GoalState(
            active = p.getBoolean(KEY_ACTIVE, false),
            title = p.getString(KEY_TITLE, "").orEmpty(),
            idleTimeoutSecs = p.getInt(KEY_IDLE_SECS, 10).coerceIn(5, 600),
            nudgeText = p.getString(KEY_NUDGE_TEXT, "continue").orEmpty().ifBlank { "continue" },
            startedAtMs = p.getLong(KEY_STARTED_AT, 0L),
            lastProgressMs = p.getLong(KEY_LAST_PROGRESS, 0L),
            lastNudgeMs = p.getLong(KEY_LAST_NUDGE, 0L),
            nudgeCount = p.getInt(KEY_NUDGE_COUNT, 0),
            backoffUntilMs = p.getLong(KEY_BACKOFF_UNTIL, 0L)
        )
    }

    fun startGoal(
        context: Context,
        title: String,
        idleTimeoutSecs: Int = 10,
        nudgeText: String = "continue"
    ): GoalState {
        val now = System.currentTimeMillis()
        val cleanTitle = title.trim().ifBlank { "Continuous task" }
        val cleanIdle = idleTimeoutSecs.coerceIn(5, 600)
        val cleanNudge = nudgeText.trim().ifBlank { "continue" }
        synchronized(actionsLock) { recentActions.clear() }
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE, true)
            .putString(KEY_TITLE, cleanTitle)
            .putInt(KEY_IDLE_SECS, cleanIdle)
            .putString(KEY_NUDGE_TEXT, cleanNudge)
            .putLong(KEY_STARTED_AT, now)
            .putLong(KEY_LAST_PROGRESS, now)
            .putLong(KEY_LAST_NUDGE, 0L)
            .putInt(KEY_NUDGE_COUNT, 0)
            .putLong(KEY_BACKOFF_UNTIL, 0L)
            .apply()
        DiagnosticLog.log("GOAL", "Started: \"$cleanTitle\" (idle=${cleanIdle}s, nudge=\"$cleanNudge\")")
        return load(context)
    }

    fun markProgress(context: Context) {
        val p = prefs(context)
        if (!p.getBoolean(KEY_ACTIVE, false)) return
        p.edit().putLong(KEY_LAST_PROGRESS, System.currentTimeMillis()).apply()
    }

    fun pauseBackoff(context: Context, seconds: Int, reason: String) {
        val p = prefs(context)
        if (!p.getBoolean(KEY_ACTIVE, false)) return
        val until = System.currentTimeMillis() + (seconds.coerceIn(15, 600) * 1000L)
        p.edit().putLong(KEY_BACKOFF_UNTIL, until).apply()
        DiagnosticLog.log("GOAL", "Watchdog backed off ${seconds}s ($reason)")
    }

    fun recordNudge(context: Context): GoalState {
        val now = System.currentTimeMillis()
        val p = prefs(context)
        val nextCount = p.getInt(KEY_NUDGE_COUNT, 0) + 1
        p.edit()
            .putLong(KEY_LAST_NUDGE, now)
            .putLong(KEY_LAST_PROGRESS, now)
            .putInt(KEY_NUDGE_COUNT, nextCount)
            .apply()
        return load(context)
    }

    fun completeGoal(context: Context, summary: String = ""): String {
        val cur = load(context)
        clear(context)
        val msg = if (cur.active) {
            "Goal finished: ${cur.title}${if (summary.isNotBlank()) " — $summary" else ""} (woke ${cur.nudgeCount}x)."
        } else {
            "No active goal to finish."
        }
        DiagnosticLog.log("GOAL", msg)
        return msg
    }

    fun cancelGoal(context: Context): String {
        val cur = load(context)
        clear(context)
        val msg = if (cur.active) "Goal cancelled: ${cur.title}." else "No active goal running."
        DiagnosticLog.log("GOAL", msg)
        return msg
    }

    private fun clear(context: Context) {
        synchronized(actionsLock) { recentActions.clear() }
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE, false)
            .putLong(KEY_BACKOFF_UNTIL, 0L)
            .putString(KEY_AGY_SESSION, "")
            .apply()
    }

    // --- Dedicated Active Termux / Agy Session Mode ---

    fun setActiveAgySession(context: Context, sessionName: String) {
        val clean = sessionName.trim()
        prefs(context).edit().putString(KEY_AGY_SESSION, clean).apply()
        if (clean.isNotEmpty()) {
            DiagnosticLog.log("AGY", "AGY SESSION MODE -> ON ('$clean')")
        }
    }

    fun getActiveAgySession(context: Context): String =
        prefs(context).getString(KEY_AGY_SESSION, "").orEmpty().trim()

    fun clearActiveAgySession(context: Context) {
        val prev = getActiveAgySession(context)
        prefs(context).edit().putString(KEY_AGY_SESSION, "").apply()
        if (prev.isNotEmpty()) {
            DiagnosticLog.log("AGY", "AGY SESSION MODE -> OFF (was '$prev')")
        }
    }

    /**
     * Small dedicated internal helper prompt injected dynamically ONLY while an agy session
     * is active or Termux is open — keeps the static system prompt cache untouched!
     */
    fun formatAgyModePrompt(context: Context, activePkg: String): String {
        val activeName = getActiveAgySession(context)
        if (activeName.isEmpty()) return ""
        val onTermux = activePkg == TermuxBridge.TERMUX_PACKAGE
        val locNote = if (onTermux) "Termux is OPEN on screen right now." else "You can return to Termux via open_termux/agy_send."
        return """
            === ACTIVE AGY SESSION MODE: '$activeName' ===
            $locNote
            WHO IS WHO:
            - Inside Termux, 'agy' is ANOTHER AI coding agent — NOT you (Jarvis) and NOT the user.
            - You are the voice/hands supervisor bridging the user and '$activeName'.
            RULES (STRICT):
            1. When the user says "tell it...", "ask it...", "chat with it", "have a conversation", "follow up", "keep talking", "yeah ask it", or gives any project instruction -> NEVER answer in plain text (tools=[])! CALL agy_send {"name":"$activeName","message":"..."} immediately!
            2. Right after agy_send succeeds -> DO NOT stop (done=true)! Immediately call agy_read_output {"name":"$activeName","wait_seconds":90} to watch agy's reply!
            3. For multi-turn chats ("multiple interactions", "keep chatting", "until I stop"): read agy's reply via agy_read_output, send a smart follow-up via agy_send, and loop again until the user says stop/exit or calls complete_goal.
            4. NEVER use run_termux/input_text/tap_text to send chat messages to agy (never run printf via run_termux!). If agy_send fails once on Paste, simply retry agy_send.
            5. Set include_status_rule=false for casual chat/questions; true for coding, builds, or commits.
            6. Keep spoken replies to the user ultra-brief ("Sent.", "Waiting.", or a 1-sentence summary of agy's reply). Never pretend to BE agy or answer a question meant for agy!
        """.trimIndent()
    }

    fun shouldNudge(context: Context, isRunning: Boolean): Boolean {
        val s = load(context)
        if (!s.active) return false
        if (s.nudgeCount >= MAX_CONSECUTIVE_NUDGES) {
            DiagnosticLog.log("GOAL", "Reached safety cap ($MAX_CONSECUTIVE_NUDGES nudges) — auto-stopping goal.")
            clear(context)
            return false
        }
        val now = System.currentTimeMillis()
        if (now < s.backoffUntilMs) return false
        val idleMs = now - maxOf(s.lastProgressMs, s.lastNudgeMs)
        // Aggressive reactive supervision:
        //  - When idle (not running), wake after idleTimeoutSecs (default 10s!).
        //  - If marked "running" with ZERO progress for 3x idleTimeoutSecs (min 35s), cancel stuck turn & wake!
        val thresholdMs = if (isRunning) {
            maxOf(s.idleTimeoutSecs * 3_000L, 35_000L)
        } else {
            s.idleTimeoutSecs * 1_000L
        }
        return idleMs >= thresholdMs
    }

    fun formatForPrompt(context: Context): String {
        val s = load(context)
        if (!s.active) return ""
        val lastLog = getRecentActionsSummary()
        return buildString {
            append("ACTIVE CONTINUOUS GOAL: \"${s.title}\" (wake #${s.nudgeCount}, auto-wake after ${s.idleTimeoutSecs}s idle). ")
            append("ALWAYS be actively doing something (interacting with screen, reading output, or wait_for_change) — NEVER sit idle with tools=[] until you call complete_goal!")
            if (lastLog.isNotBlank()) {
                append("\nRECENT_GOAL_ACTIONS:\n$lastLog")
            }
        }
    }

    fun formatStatus(context: Context): String {
        val s = load(context)
        if (!s.active) return "No active goal."
        val idleSecs = ((System.currentTimeMillis() - s.lastProgressMs).coerceAtLeast(0L)) / 1000L
        val backoffLeft = ((s.backoffUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)) / 1000L
        val extra = if (backoffLeft > 0L) ", backoff ${backoffLeft}s" else ""
        return "ACTIVE: \"${s.title}\" | idle ${idleSecs}s/${s.idleTimeoutSecs}s | nudge=\"${s.nudgeText}\" (${s.nudgeCount}x)$extra"
    }

    fun formatHeaderTag(context: Context): String {
        val s = load(context)
        return if (!s.active) "OFF" else "ON(\"${s.title.take(24)}\", ${s.idleTimeoutSecs}s, ${s.nudgeCount}x)"
    }
}
