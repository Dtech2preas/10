package com.jonas.x24.agent

import android.app.NotificationManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import com.jonas.x24.services.x24AccessibilityService
import java.util.Calendar

/**
 * Proactive Iron Man Companion Engine:
 *  - Co-Pilot screen awareness (detects forms, errors, focus/night opportunities)
 *  - Smart Clipboard Watcher (offers instant action on URLs, phone numbers, emails, code)
 *  - Auto Headphone Companion (greets when Bluetooth/wired headphones connect)
 *  - Quiet gating: respects DND, active phone calls, and loud music playback
 */
object CompanionEngine {

    private const val PREFS = "jarvis_companion_prefs"
    private const val KEY_LAST_GLOBAL = "last_copilot_global"
    private const val KEY_LAST_APP_PREFIX = "last_copilot_app_"
    private const val KEY_DAY = "copilot_day"
    private const val KEY_DAY_COUNT = "copilot_day_count"
    private const val KEY_LAST_HEADSET = "last_headset_prompt"
    private const val KEY_LAST_NIGHT_OFFER = "last_night_offer"
    private const val KEY_LAST_UNPLUG_BRIEF_DAY = "last_unplug_brief_day"
    private const val KEY_LAST_FRIEND_SPARK = "last_friend_spark_ms"
    private const val KEY_LAST_MIDNIGHT_ROAST = "last_midnight_roast_ms"
    private const val KEY_LAST_BATT_ROAST = "last_batt_roast_ms"
    private const val KEY_LAST_HEAT_ROAST = "last_heat_roast_ms"
    private const val KEY_LAST_SCROLL_ROAST = "last_scroll_roast_ms"
    private const val KEY_LAST_CODE_CHECK = "last_code_check_ms"
    private const val KEY_LAST_VIBE_DAY = "last_vibe_day"
    @Volatile private var wasCharging: Boolean? = null

    private val IGNORED_COPILOT_PKGS = setOf(
        "com.jonas.x24", "com.termux", "com.miui.home", "com.google.android.apps.nexuslauncher",
        "com.android.systemui", "com.android.settings", "android", "com.dtech.ourmusic"
    )

    @Volatile private var lastAppPkg: String = ""
    @Volatile private var lastAppEnterMs: Long = 0L
    @Volatile private var lastTickMs: Long = 0L
    @Volatile private var lastOwnClipboardText: String = ""
    @Volatile private var lastSeenClipText: String = ""
    @Volatile private var lastSeenClipAt: Long = 0L
    @Volatile var lastCopilotPkg: String = ""
        private set
    @Volatile var lastCopilotOfferAt: Long = 0L
        private set
    @Volatile var lastClipboardKind: String = ""
        private set
    @Volatile var lastClipboardValue: String = ""
        private set

    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var headsetReceiver: BroadcastReceiver? = null

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun markOwnClipboardWrite(text: String) {
        lastOwnClipboardText = text
    }

    fun isQuietTime(context: Context): Boolean {
        if (CallAssistant.isRinging || CallAssistant.isInCall) return true
        if (AlarmGuardian.isRinging()) return true
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) return true
        } catch (_: Exception) {
        }
        return false
    }

    fun isMusicPlayingLoud(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            am.isMusicActive && (vol.toFloat() / max) >= 0.55f
        } catch (_: Exception) {
            false
        }
    }

    fun startWatchers(context: Context, onSpeakHint: (String) -> Unit) {
        val appCtx = context.applicationContext
        // 1. Smart Clipboard Watcher
        if (clipListener == null) {
            try {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val l = ClipboardManager.OnPrimaryClipChangedListener {
                    handleClipboardChange(appCtx, cm, onSpeakHint)
                }
                cm.addPrimaryClipChangedListener(l)
                clipListener = l
            } catch (_: Exception) {
            }
        }
        // 2. Auto Headphone Companion
        if (headsetReceiver == null) {
            try {
                val r = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, intent: Intent) {
                        val connected = when (intent.action) {
                            Intent.ACTION_HEADSET_PLUG -> intent.getIntExtra("state", 0) == 1
                            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED ->
                                intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED
                            else -> false
                        }
                        if (!connected) return
                        val p = prefs(appCtx)
                        val now = System.currentTimeMillis()
                        if ((now - p.getLong(KEY_LAST_HEADSET, 0L)) < 10 * 60_000L) return
                        if (isQuietTime(appCtx) || JarvisSession.isRunning) return
                        p.edit().putLong(KEY_LAST_HEADSET, now).apply()
                        DiagnosticLog.log("COMPANION", "Headphones connected -> greeting")
                        onSpeakHint("Headphones connected — want me to play your favorites or read unread messages?")
                    }
                }
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_HEADSET_PLUG)
                    addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                }
                appCtx.registerReceiver(r, filter)
                headsetReceiver = r
            } catch (_: Exception) {
            }
        }
    }

    fun stopWatchers(context: Context) {
        val appCtx = context.applicationContext
        clipListener?.let {
            try {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.removePrimaryClipChangedListener(it)
            } catch (_: Exception) {
            }
        }
        clipListener = null
        headsetReceiver?.let {
            try { appCtx.unregisterReceiver(it) } catch (_: Exception) {}
        }
        headsetReceiver = null
    }

    private fun handleClipboardChange(context: Context, cm: ClipboardManager, onSpeakHint: (String) -> Unit) {
        if (!LocalMemoryStore(context).loadConfig().clipboardWatchEnabled) return
        if (isQuietTime(context) || JarvisSession.isRunning) return
        val item = cm.primaryClip?.getItemAt(0) ?: return
        val text = item.coerceToText(context)?.toString()?.trim().orEmpty()
        if (text.length < 6 || text.length > 4000) return
        if (text == lastOwnClipboardText) return // Ignore Jarvis's own agy_send / paste writes!
        val now = System.currentTimeMillis()
        if (text == lastSeenClipText && (now - lastSeenClipAt) < 15_000L) return
        lastSeenClipText = text
        lastSeenClipAt = now

        // Skip likely OTPs / short passwords
        if (Regex("^\\d{4,8}$").matches(text)) return
        if (text.contains("STATUS UPDATE RULE:", true)) return

        val (kind, prompt) = when {
            Regex("^https?://\\S+").matches(text) ->
                "url" to "Copied a link — say 'open copied link' or 'save copied link'."
            Regex("^[+]?[\\d\\s()-]{7,18}$").matches(text) && text.count(Char::isDigit) >= 7 ->
                "phone" to "Copied a phone number — say 'call it' or 'save note'."
            Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$").matches(text) ->
                "email" to "Copied an email address — want me to save it?"
            else -> return
        }
        lastClipboardKind = kind
        lastClipboardValue = text
        DiagnosticLog.log("COMPANION", "Smart Clipboard detected $kind")
        onSpeakHint(prompt)
    }

    /**
     * Runs on the 30s overlay background heartbeat.
     * Updates VibeEngine habits, checks Break Guardian, Focus/Night offers, and Co-Pilot screen hints — all $0!
     */
    fun tick(context: Context): String? {
        val cfg = LocalMemoryStore(context).loadConfig()
        val now = System.currentTimeMillis()
        val deltaSecs = if (lastTickMs > 0L) ((now - lastTickMs) / 1000L).toInt().coerceIn(0, 120) else 30
        lastTickMs = now

        val access = x24AccessibilityService.instance
        val pkg = access?.getCurrentPackageName().orEmpty()
        val isNewOpen = pkg.isNotBlank() && pkg != lastAppPkg
        if (isNewOpen) {
            lastAppPkg = pkg
            lastAppEnterMs = now
        }
        val label = resolveAppLabel(context, pkg)
        if (pkg.isNotBlank()) {
            VibeEngine.observeAppTick(context, pkg, label, deltaSecs, isNewOpen)
        }
        VibeEngine.maybeRunDailyReflection(context)

        // 0. Focus Mode auto-finish catch-up summary (fires even during DND!)
        FocusManager.checkFocusFinished(context)?.let { return it }

        // 0b. Upcoming calendar event alert (10 min before)
        if (cfg.proactiveEnabled && !CallAssistant.isInCall && !CallAssistant.isRinging) {
            CalendarWeatherHelper.checkUpcomingEventAlert(context)?.let { return it }
        }

        // 0c. Unplug-to-Brief morning trigger (unplugging 05:00-11:00, once per morning)
        val vitals = PhoneVitalsMonitor.read(context)
        val prevChg = wasCharging
        wasCharging = vitals.isCharging
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val p = prefs(context)
        if (cfg.proactiveEnabled && prevChg == true && !vitals.isCharging && hour in 5..11) {
            val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            if (p.getString(KEY_LAST_UNPLUG_BRIEF_DAY, "") != today) {
                p.edit().putString(KEY_LAST_UNPLUG_BRIEF_DAY, today).apply()
                DiagnosticLog.log("COMPANION", "Morning unplug detected -> daily briefing")
                return "Morning! " + QuickCommands.buildDailyBriefing(context)
            }
        }

        if (!cfg.proactiveEnabled || FocusManager.isActive(context) || isQuietTime(context) || JarvisSession.isRunning) return null
        if (isMusicPlayingLoud(context)) return null

        // 1. Break Guardian
        if (pkg.isNotBlank() && lastAppEnterMs > 0L) {
            val contSecs = (now - lastAppEnterMs) / 1000L
            VibeEngine.checkBreakGuardian(context, pkg, label, contSecs)?.let { return it }
        }

        // 2. Spontaneous Human Friend Check-Ins (natural banter + auto-listens on '?')
        maybeFriendMoment(context, pkg, label, vitals, hour, now, p)?.let { return it }

        // 2b. Focus / Night Context Auto-Switcher offer
        if ((hour >= 22 || hour <= 2) && vitals.isCharging && (now - p.getLong(KEY_LAST_NIGHT_OFFER, 0L)) > 4 * 3600_000L) {
            p.edit().putLong(KEY_LAST_NIGHT_OFFER, now).apply()
            return "Plugged in for the night — say 'night mode' if you want DND, dim screen, and quiet volume?"
        }

        // 3. Co-Pilot Screen Companion (off / subtle / active / chatty)
        val mode = cfg.copilotMode.lowercase()
        if (mode == "off" || pkg.isBlank() || pkg in IGNORED_COPILOT_PKGS || pkg.contains("launcher")) return null
        if (VibeEngine.shouldBackoffApp(context, pkg)) return null

        val globalCooldown = when (mode) {
            "chatty" -> 3 * 60_000L
            "active" -> 3 * 60_000L
            else -> 8 * 60_000L
        }
        val appCooldown = if (mode == "chatty") 10 * 60_000L else 20 * 60_000L
        if ((now - p.getLong(KEY_LAST_GLOBAL, 0L)) < globalCooldown) return null
        if ((now - p.getLong(KEY_LAST_APP_PREFIX + pkg, 0L)) < appCooldown) return null
        if (access == null) return null

        val snap = access.captureSnapshotOrDiff(maxNodes = 45, forceFull = true)
        if (snap.isBlank() || snap.contains("password", ignoreCase = true)) return null
        val low = snap.lowercase()

        val hint: String? = when {
            (low.contains("something went wrong") || low.contains("failed to") ||
                low.contains("stopped working") || low.contains("no internet connection") ||
                low.contains("try again")) ->
                "Saw an error on $label — want me to check what went wrong?"
            (low.contains("input") || low.contains("edittext") || low.contains("enter your")) &&
                (low.contains("email") || low.contains("address") || low.contains("full name") ||
                    low.contains("checkout") || low.contains("sign up") || low.contains("submit")) ->
                "Looks like a form on $label — want help filling it out?"
            mode in setOf("active", "chatty") && (pkg.contains("quiz") || pkg.contains("pdf") || pkg.contains("docs")) && isNewOpen ->
                "Looks like focus time on $label — want 'study mode' on?"
            else -> null
        }

        if (hint != null) {
            p.edit()
                .putLong(KEY_LAST_GLOBAL, now)
                .putLong(KEY_LAST_APP_PREFIX + pkg, now)
                .apply()
            lastCopilotPkg = pkg
            lastCopilotOfferAt = now
            DiagnosticLog.log("COPILOT", "Triggered ($mode) on $pkg: $hint")
        }
        return hint
    }

    /**
     * Optional 'chatty' Co-Pilot AI comment: makes 1 tiny zero-tool LLM call after you've been
     * in a real app >= 25s (daily cap 20, 3m global / 10m per-app cooldown) so Jarvis feels alive!
     */
    suspend fun maybeGenerateChattyComment(context: Context): String? {
        val mem = LocalMemoryStore(context)
        val cfg = mem.loadConfig()
        if (!cfg.proactiveEnabled || cfg.copilotMode.lowercase() != "chatty" || !cfg.isConfigured()) return null
        if (FocusManager.isActive(context) || GoalManager.load(context).active || PhoneVitalsMonitor.isThermalUrgent(context) || isQuietTime(context) || isMusicPlayingLoud(context) || JarvisSession.isRunning) return null
        val access = x24AccessibilityService.instance ?: return null
        val pkg = access.getCurrentPackageName()
        if (pkg.isBlank() || pkg in IGNORED_COPILOT_PKGS || pkg.contains("launcher")) return null
        if (VibeEngine.shouldBackoffApp(context, pkg)) return null
        val now = System.currentTimeMillis()
        if (lastAppEnterMs == 0L || (now - lastAppEnterMs) < 25_000L) return null

        val p = prefs(context)
        if ((now - p.getLong(KEY_LAST_GLOBAL, 0L)) < 3 * 60_000L) return null
        if ((now - p.getLong(KEY_LAST_APP_PREFIX + pkg, 0L)) < 10 * 60_000L) return null

        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val dayCount = if (p.getString(KEY_DAY, "") == today) p.getInt(KEY_DAY_COUNT, 0) else 0
        if (dayCount >= 20) return null

        val snap = access.captureSnapshotOrDiff(maxNodes = 40, forceFull = true)
        if (snap.length < 40 || snap.contains("password", ignoreCase = true)) return null
        val label = resolveAppLabel(context, pkg)

        return try {
            val client = AgentClient()
            val hist = com.google.gson.JsonArray().apply {
                add(com.google.gson.JsonObject().apply {
                    addProperty("role", "user")
                    addProperty(
                        "content",
                        "You are Iron Man's Jarvis glancing briefly at the user's phone ($label). Offer ONE short, natural, witty/helpful observation or offer (max 16 words, no lecturing, no tools). If nothing is interesting, reply SKIP.\n\n${snap.take(1200)}"
                    )
                })
            }
            val resp = client.step(
                config = cfg,
                history = hist,
                screenSummary = "(proactive chatty glance — do NOT call any tools)",
                deviceSummary = PhoneVitalsMonitor.formatSummary(context),
                memoryNotes = "PERSONALITY=${cfg.personalityTone.uppercase()} | ${VibeEngine.formatVibeSummary(context)}",
                appLayoutMemory = "",
                screenshotBase64 = null
            )
            p.edit()
                .putLong(KEY_LAST_GLOBAL, now)
                .putLong(KEY_LAST_APP_PREFIX + pkg, now)
                .putString(KEY_DAY, today)
                .putInt(KEY_DAY_COUNT, dayCount + 1)
                .apply()
            val reply = resp.reply.trim()
            if (reply.isBlank() || reply.equals("SKIP", true) || reply.length > 160) return null
            lastCopilotPkg = pkg
            lastCopilotOfferAt = now
            DiagnosticLog.log("COPILOT", "Chatty AI comment on $pkg: $reply")
            reply
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Generates spontaneous, human, playful friend check-ins so Jarvis feels genuinely alive
     * instead of sitting silent like a robot. Every line ends with '?' so the mic opens cleanly
     * for a real back-and-forth chat!
     */
    private fun maybeFriendMoment(
        context: Context,
        pkg: String,
        label: String,
        vitals: PhoneVitals,
        hour: Int,
        now: Long,
        p: android.content.SharedPreferences
    ): String? {
        // Respect global spacing so it feels like a friend dropping by, never spam
        if ((now - p.getLong(KEY_LAST_FRIEND_SPARK, 0L)) < 25 * 60_000L) return null
        val contSecs = if (lastAppEnterMs > 0L) (now - lastAppEnterMs) / 1000L else 0L
        val idleSinceUser = now - JarvisSession.lastInteractionAt
        if (idleSinceUser < 5 * 60_000L) return null

        val msg: String? = when {
            // After midnight — friendly sleep check / playful threat!
            hour in 0..4 && (now - p.getLong(KEY_LAST_MIDNIGHT_ROAST, 0L)) > 55 * 60_000L -> {
                p.edit().putLong(KEY_LAST_MIDNIGHT_ROAST, now).apply()
                listOf(
                    "Yo, it's past midnight — don't you think you should get some rest?",
                    "Still awake at this hour? You do know I can dim this screen to pitch black if I want to, right?",
                    "Late night grind again? Tell me honestly, are we finishing something epic or just stalling sleep?"
                ).random()
            }
            // Hot phone playful roast
            vitals.tempCelsius >= 41.0f && (now - p.getLong(KEY_LAST_HEAT_ROAST, 0L)) > 35 * 60_000L -> {
                p.edit().putLong(KEY_LAST_HEAT_ROAST, now).apply()
                String.format(
                    java.util.Locale.US,
                    "Your phone's at %.1f°C — basically a pocket stove right now. Wanna give it five minutes before we cook it?",
                    vitals.tempCelsius
                )
            }
            // Low battery stubbornness tease
            vitals.batteryPercent in 1..15 && !vitals.isCharging && (now - p.getLong(KEY_LAST_BATT_ROAST, 0L)) > 35 * 60_000L -> {
                p.edit().putLong(KEY_LAST_BATT_ROAST, now).apply()
                "Only ${vitals.batteryPercent}% left and still dodging the charger? Bold move — want battery saver on before I shut myself down?"
            }
            // Long coding marathon in Termux
            pkg == TermuxBridge.TERMUX_PACKAGE && contSecs >= 45 * 60L && (now - p.getLong(KEY_LAST_CODE_CHECK, 0L)) > 90 * 60_000L -> {
                p.edit().putLong(KEY_LAST_CODE_CHECK, now).apply()
                "Easy there, boss — 45 minutes straight in Termux. Need water, music, or a stretch?"
            }
            // Doomscroll check-in (TikTok/Instagram/YouTube/Reddit)
            contSecs >= 35 * 60L && (pkg.contains("youtube") || pkg.contains("instagram") || pkg.contains("tiktok") || pkg.contains("musically") || pkg.contains("reddit")) &&
                (now - p.getLong(KEY_LAST_SCROLL_ROAST, 0L)) > 90 * 60_000L -> {
                p.edit().putLong(KEY_LAST_SCROLL_ROAST, now).apply()
                "35 minutes on $label — blink twice if the algorithm has you hostage. Wanna pivot to something else?"
            }
            // Early morning hustle check (05:00-07:00)
            hour in 5..7 && (now - p.getLong(KEY_LAST_VIBE_DAY, 0L)) > 16 * 3600_000L -> {
                p.edit().putLong(KEY_LAST_VIBE_DAY, now).apply()
                "Up early today! Either you're locked in or you never slept — which one is it?"
            }
            // Once-a-day casual afternoon vibe check
            hour in 13..18 && idleSinceUser > 25 * 60_000L && (now - p.getLong(KEY_LAST_VIBE_DAY, 0L)) > 16 * 3600_000L -> {
                p.edit().putLong(KEY_LAST_VIBE_DAY, now).apply()
                "Quick vibe check — how's the day going so far?"
            }
            else -> null
        }

        if (msg != null) {
            p.edit().putLong(KEY_LAST_FRIEND_SPARK, now).apply()
            DiagnosticLog.log("FRIEND", "Spontaneous banter: $msg")
        }
        return msg
    }

    private fun resolveAppLabel(context: Context, pkg: String): String {
        if (pkg.isBlank()) return ""
        return try {
            val ai = context.packageManager.getApplicationInfo(pkg, 0)
            context.packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }
    }
}
