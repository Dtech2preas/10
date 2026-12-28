package com.jonas.x24.agent

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Living Vibe & Habit Learning Engine backed by BrainStore SQLite (`vibe_profile` + `app_habits`).
 * Passively learns your speaking style, reply length preference, peak active hours,
 * daily screen time, Co-Pilot engagement/backoff, and unfinished quick-note loops — all at $0!
 */
object VibeEngine {

    private const val PREFS = "jarvis_vibe_prefs"
    private const val KEY_LAST_BREAK_NUDGE = "last_break_nudge"
    private const val KEY_LAST_REFLECTION_DAY = "last_reflection_day"
    private const val KEY_MSG_COUNT = "observed_msg_count"
    private const val KEY_TOTAL_WORDS = "observed_total_words"
    private const val KEY_SLANG_HITS = "observed_slang_hits"
    private const val KEY_POLITE_HITS = "observed_polite_hits"

    private val SLANG_WORDS = setOf(
        "bro", "bruh", "yo", "nah", "yep", "yeah", "gonna", "wanna", "gotta", "idk",
        "tbh", "rn", "lowkey", "vibe", "lit", "chill", "lemme", "kinda", "tho", "tf", "lol", "haha"
    )
    private val POLITE_WORDS = setOf("please", "kindly", "thank", "thanks", "appreciate", "would")

    private val BREAK_WATCH_PKGS = setOf(
        "com.android.chrome", "org.mozilla.firefox", "com.brave.browser",
        "com.google.android.youtube", "com.zhiliaoapp.musically", "com.ss.android.ugc.trill",
        "com.instagram.android", "com.twitter.android", "com.facebook.katana",
        "com.reddit.frontpage", "com.whatsapp", "org.telegram.messenger"
    )

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun observeUserMessage(context: Context, text: String) {
        try {
            val words = text.lowercase(Locale.US).split(Regex("[^a-z0-9']+")).filter { it.isNotBlank() }
            if (words.isEmpty()) return
            val p = prefs(context)
            val count = p.getInt(KEY_MSG_COUNT, 0) + 1
            val totalWords = p.getInt(KEY_TOTAL_WORDS, 0) + words.size
            val slangHits = p.getInt(KEY_SLANG_HITS, 0) + words.count { it in SLANG_WORDS }
            val politeHits = p.getInt(KEY_POLITE_HITS, 0) + words.count { it in POLITE_WORDS }
            p.edit()
                .putInt(KEY_MSG_COUNT, count)
                .putInt(KEY_TOTAL_WORDS, totalWords)
                .putInt(KEY_SLANG_HITS, slangHits)
                .putInt(KEY_POLITE_HITS, politeHits)
                .apply()

            val brain = BrainStore.get(context)
            val avgWords = totalWords.toFloat() / count.coerceAtLeast(1)
            val replyPref = when {
                avgWords <= 6f -> "ultra-concise (1 short sentence)"
                avgWords <= 14f -> "concise & punchy (1-2 sentences)"
                else -> "conversational (2-3 natural sentences)"
            }
            brain.setVibeValue("reply_length", replyPref, (count / 20f).coerceIn(0.2f, 1.0f))

            val energy = when {
                slangHits >= 3 && slangHits > politeHits -> "casual & relaxed (match friendly slang lightly)"
                politeHits >= 3 && politeHits > slangHits -> "warm & polite"
                else -> "natural, sharp, peer-to-peer"
            }
            brain.setVibeValue("energy", energy, ((slangHits + politeHits) / 12f).coerceIn(0.2f, 1.0f))

            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val slot = when (hour) {
                in 5..11 -> "morning"
                in 12..16 -> "afternoon"
                in 17..21 -> "evening"
                else -> "night-owl"
            }
            brain.setVibeValue("active_window", slot, 0.7f)
        } catch (_: Exception) {
        }
    }

    fun observeAppTick(context: Context, pkg: String, label: String, deltaSecs: Int, isNewOpen: Boolean) {
        if (pkg.isBlank() || pkg == context.packageName || pkg == "com.miui.home" || pkg.contains("launcher")) return
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        BrainStore.get(context).recordAppHabit(pkg, label.ifBlank { pkg.substringAfterLast('.') }, deltaSecs, isNewOpen, hour)
    }

    fun recordCopilotFeedback(context: Context, pkg: String, engaged: Boolean) {
        if (pkg.isBlank()) return
        BrainStore.get(context).recordCopilotFeedback(pkg, engaged)
        DiagnosticLog.log("VIBE", "Co-Pilot feedback for $pkg: ${if (engaged) "ENGAGED" else "IGNORED"}")
    }

    fun shouldBackoffApp(context: Context, pkg: String): Boolean {
        val h = BrainStore.get(context).getAppHabit(pkg) ?: return false
        return h.copilotIgnored >= 3 && h.copilotEngaged == 0
    }

    fun checkBreakGuardian(context: Context, activePkg: String, appLabel: String, continuousSecs: Long): String? {
        if (!LocalMemoryStore(context).loadConfig().breakGuardianEnabled) return null
        val p = prefs(context)
        val now = System.currentTimeMillis()
        if ((now - p.getLong(KEY_LAST_BREAK_NUDGE, 0L)) < 45 * 60_000L) return null
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val isWatchApp = activePkg in BREAK_WATCH_PKGS || activePkg.contains("browser") || activePkg.contains("chrome")
        if (!isWatchApp) return null

        val nice = appLabel.ifBlank { activePkg.substringAfterLast('.') }
        val mins = (continuousSecs / 60L).toInt()
        return when {
            hour in 0..4 && mins >= 25 -> {
                p.edit().putLong(KEY_LAST_BREAK_NUDGE, now).apply()
                "It's past midnight and you've been on $nice for ${mins} minutes — good time to wind down?"
            }
            mins >= 45 -> {
                p.edit().putLong(KEY_LAST_BREAK_NUDGE, now).apply()
                "You've been on $nice for ${mins} minutes straight — quick stretch or water break?"
            }
            else -> null
        }
    }

    /**
     * Checks for an unfinished quick note older than 2 hours (and under 48h) that hasn't been
     * followed up yet. Marks it reminded so it never nags twice.
     */
    fun checkUnfinishedLoop(context: Context): String? {
        val brain = BrainStore.get(context)
        val now = System.currentTimeMillis()
        val candidate = brain.listFacts(25).firstOrNull { f ->
            f.category.equals("note", true) &&
                !f.tags.contains("reminded") &&
                (now - f.updatedAt) in (2 * 3600_000L)..(48 * 3600_000L)
        } ?: return null
        brain.updateFactTags(candidate.id, (candidate.tags + " reminded").trim())
        return "Earlier you noted: \"${candidate.content.take(90)}\" — still need to handle that or set a reminder?"
    }

    /**
     * Once per day (after 20:00), writes a clean $0 reflection fact summarizing today's habits & vibe.
     */
    fun maybeRunDailyReflection(context: Context) {
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        if (hour < 20) return
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val p = prefs(context)
        if (p.getString(KEY_LAST_REFLECTION_DAY, "") == today) return
        p.edit().putString(KEY_LAST_REFLECTION_DAY, today).apply()

        val habits = BrainStore.get(context).listTopAppHabits(3)
        if (habits.isEmpty()) return
        val top = habits.joinToString(", ") { "${it.appLabel} (${it.totalSecs / 60}m)" }
        val vibe = BrainStore.get(context).getVibeProfileMap()["energy"] ?: "natural"
        BrainStore.get(context).addFact(
            "Daily reflection ($today): top apps $top; user vibe=$vibe.",
            category = "reflection",
            tags = "auto $today"
        )
        DiagnosticLog.log("VIBE", "Saved daily reflection for $today: $top")
    }

    fun formatScreenTimeSummary(context: Context): String {
        val habits = BrainStore.get(context).listTopAppHabits(5)
        if (habits.isEmpty()) return "Still learning your app habits — check back after using a few apps."
        val parts = habits.map { h ->
            val mins = h.totalSecs / 60
            "${h.appLabel}: ${if (mins > 0) "${mins}m" else "${h.totalSecs}s"} (${h.opensCount}x, peak ${h.peakHour}:00)"
        }
        return "Top tracked apps: ${parts.joinToString("; ")}."
    }

    fun formatVibeSummary(context: Context): String {
        val map = BrainStore.get(context).getVibeProfileMap()
        if (map.isEmpty()) return "Still learning your vibe — talk to me naturally and I'll pick it up."
        return "Learned vibe: " + map.entries.joinToString("; ") { "${it.key}=${it.value}" } + "."
    }
}
