package com.jonas.x24.agent

import android.content.Context

data class GoalState(
    val active: Boolean = false,
    val title: String = "",
    val idleTimeoutSecs: Int = 30,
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

    private const val MAX_CONSECUTIVE_NUDGES = 100

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): GoalState {
        val p = prefs(context)
        return GoalState(
            active = p.getBoolean(KEY_ACTIVE, false),
            title = p.getString(KEY_TITLE, "").orEmpty(),
            idleTimeoutSecs = p.getInt(KEY_IDLE_SECS, 30).coerceIn(10, 600),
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
        idleTimeoutSecs: Int = 30,
        nudgeText: String = "continue"
    ): GoalState {
        val now = System.currentTimeMillis()
        val cleanTitle = title.trim().ifBlank { "Continuous task" }
        val cleanIdle = idleTimeoutSecs.coerceIn(10, 600)
        val cleanNudge = nudgeText.trim().ifBlank { "continue" }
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
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE, false)
            .putLong(KEY_BACKOFF_UNTIL, 0L)
            .apply()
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
        // If not running, wake after idleTimeoutSecs.
        // If stuck marked "running" with ZERO progress for 2x idleTimeoutSecs (min 75s), wake anyway!
        val thresholdMs = if (isRunning) {
            maxOf(s.idleTimeoutSecs * 2_000L, 75_000L)
        } else {
            s.idleTimeoutSecs * 1_000L
        }
        return idleMs >= thresholdMs
    }

    fun formatForPrompt(context: Context): String {
        val s = load(context)
        if (!s.active) return ""
        return "ACTIVE CONTINUOUS GOAL: \"${s.title}\" (nudge=${s.nudgeCount}, auto-wake after ${s.idleTimeoutSecs}s idle). " +
            "Keep working toward this goal until it is truly finished — then call complete_goal {\"summary\": \"...\"}!"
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
