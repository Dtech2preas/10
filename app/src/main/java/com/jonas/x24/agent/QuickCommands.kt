package com.jonas.x24.agent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import com.jonas.x24.commands.CommandManager
import com.jonas.x24.services.x24AccessibilityService
import com.jonas.x24.services.x24NotificationService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Instant zero-token local voice/text shortcuts executed in <50ms
 * without waiting for an LLM round trip.
 */
object QuickCommands {

    fun tryHandle(
        context: Context,
        rawText: String,
        commands: CommandManager,
        appMemory: AppMemoryStore,
        isRunning: Boolean,
        onCancel: () -> Unit
    ): String? {
        val trimmed = rawText.trim()
        val norm = trimmed.lowercase(Locale.US)
            .replace(Regex("[.!?,'\"%]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (norm.isEmpty()) return null

        // --- Quick Notes (allow longer text before the short-command cap!) ---
        val notePrefix = listOf("note that ", "save note ", "take a note ", "quick note ", "remember that ")
            .firstOrNull { trimmed.lowercase(Locale.US).startsWith(it) }
        if (notePrefix != null && trimmed.length <= 240) {
            val noteBody = trimmed.substring(notePrefix.length).trim().trimEnd('.')
            if (noteBody.length >= 2) {
                BrainStore.get(context).addFact(noteBody, category = "note", tags = "quick")
                return "Saved."
            }
        }

        // Everything else stays capped so complex multi-step requests go to the LLM
        if (norm.length > 56) return null

        // Stop / Cancel — ALWAYS handle locally for $0 (even if a turn just finished)
        if (norm in setOf("stop", "cancel", "abort", "halt", "quiet", "shut up")) {
            if (isRunning) onCancel()
            return "Stopped."
        }

        // Escalating Alarm Guardian wake-up confirmation ($0, instant)
        if (norm in setOf("im up", "i am up", "awake", "stop alarm", "alarm off", "dismiss alarm")) {
            return AlarmGuardian.acknowledgeImUp(context)
        }

        // Native Call Assistant shortcuts ($0, instant)
        when {
            norm in setOf("answer", "answer call", "answer the call", "pick up", "accept call") ->
                return CallAssistant.answerCall(context).second
            norm in setOf("decline", "decline call", "reject call", "hang up", "end call") ->
                return CallAssistant.declineCall(context).second
            norm.startsWith("decline and text ") -> {
                val msg = trimmed.substringAfter("text ", "").trim().ifBlank { "Busy right now — I'll call you back." }
                return CallAssistant.declineCall(context, msg).second
            }
            norm in setOf("decline and text", "busy text") ->
                return CallAssistant.declineCall(context, "Busy right now — I'll call you back.").second
            norm in setOf("call back", "call them back", "return missed call") ->
                return CallAssistant.callBackLastMissed(context, commands).second
        }

        // #23-#26, #28 Daily Life helpers (chat digest, ideas, shopping/todo, habits, contacts)
        LifeToolsHelper.tryHandleQuick(context, trimmed, norm, commands)?.let { return it }

        // #15 Manual Brain Backup
        if (norm in setOf("backup brain", "back up brain", "export brain", "save brain backup")) {
            val mem = LocalMemoryStore(context)
            return BrainBackupManager.exportTimestamped(context, mem, appMemory).second
        }

        // #27 Wi-Fi Auto-Mode rules
        Regex("^set this wifi as (study|home|silent|normal)(?: mode)?$").find(norm)?.let { m ->
            return WifiModeWatcher.saveRule(context, "", m.groupValues[1])
        }
        Regex("^when on wifi (.+?) use (study|home|silent|normal)(?: mode)?$").find(norm)?.let { m ->
            return WifiModeWatcher.saveRule(context, m.groupValues[1], m.groupValues[2])
        }
        if (norm in setOf("wifi rules", "list wifi rules")) return WifiModeWatcher.formatList(context)

        // #31 Per-App Personality Overrides ("in termux be tactical")
        Regex("^in ([a-z0-9._ ]+?) be (witty|warm|tactical|short|default)$").find(norm)?.let { m ->
            return AppToneOverrides.setOverride(context, m.groupValues[1], m.groupValues[2]).second
        }
        if (norm in setOf("app tones", "voice overrides")) return AppToneOverrides.formatList(context)

        // TTS -> MP3 Studio launcher ($0, instant)
        if (norm in setOf(
                "tts studio", "open tts studio", "text to mp3", "text to voice", "text to speech studio",
                "voiceover studio", "voice over studio", "make an mp3", "make a voiceover", "text to voice mp3"
            )
        ) {
            val i = Intent(context, com.jonas.x24.TtsStudioActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
            return "Opened the TTS to MP3 Studio."
        }

        // #19 Voice Macro listing
        if (norm in setOf("list macros", "my macros", "voice macros")) return MacroChains.formatList(context)

        // Phone Vitals / Thermal / Storage / RAM ($0, instant)
        if (norm in setOf("phone temp", "phone temperature", "temperature", "how hot is my phone", "phone vitals", "device vitals", "vitals", "storage", "free storage", "ram", "memory")) {
            return PhoneVitalsMonitor.formatSummary(context)
        }

        // Vibe, Habits & Screen Time ($0, instant)
        if (norm in setOf("screen time", "my habits", "phone usage", "app usage", "usage today")) {
            return VibeEngine.formatScreenTimeSummary(context)
        }
        if (norm in setOf("my vibe", "what is my vibe", "whats my vibe", "vibe profile")) {
            return VibeEngine.formatVibeSummary(context)
        }

        // Calendar & Schedule ($0, instant)
        when (norm) {
            "schedule", "my schedule", "whats on my schedule", "calendar", "my calendar", "events today", "todays schedule" ->
                return CalendarWeatherHelper.formatScheduleSummary(context, tomorrow = false)
            "schedule tomorrow", "my schedule tomorrow", "tomorrows schedule", "whats on my schedule tomorrow", "events tomorrow" ->
                return CalendarWeatherHelper.formatScheduleSummary(context, tomorrow = true)
        }

        // Timed Focus Mode with Catch-Up Summary ($0, instant)
        Regex("^(?:focus|start focus|focus mode)(?: for)?\\s+(\\d{1,3})\\s*(?:m|min|mins|minute|minutes)?$").find(norm)?.let { m ->
            val mins = m.groupValues[1].toIntOrNull() ?: return@let
            return FocusManager.startFocus(context, mins)
        }
        when (norm) {
            "stop focus", "end focus", "exit focus", "focus off" ->
                return FocusManager.stopFocus(context, commands)
            "focus status", "how long on focus" ->
                return FocusManager.getStatus(context)
        }

        // Missed Calls Callback List ($0, instant)
        if (norm in setOf("missed calls", "missed calls today", "callback list", "who called", "who called me")) {
            return CallAssistant.formatMissedCallsToday(context)
        }

        // Sleep-Cycle Alarm Picker ($0, instant)
        VaultHelper.trySetCycleAlarm(norm, commands)?.let { return it }

        // Quick Expense & Link Vault ($0, instant)
        VaultHelper.tryLogExpense(context, norm)?.let { return it }
        when (norm) {
            "how much did i spend today", "expenses today", "spent today" ->
                return VaultHelper.summarizeExpenses(context, days = 1)
            "how much did i spend", "how much did i spend this week", "my expenses", "expenses", "weekly spending" ->
                return VaultHelper.summarizeExpenses(context, days = 7)
            "saved links", "my links", "list links" ->
                return VaultHelper.searchLinks(context, "")
        }
        Regex("^(?:find|search) link\\s+(.+)$").find(norm)?.let { m ->
            return VaultHelper.searchLinks(context, m.groupValues[1])
        }

        // Personality Tone switcher ($0, instant)
        when (norm) {
            "friend mode", "best friend", "be my friend", "be human", "human mode", "chill mode" -> {
                val m = LocalMemoryStore(context)
                m.saveConfig(m.loadConfig().copy(personalityTone = "friend"))
                return "Say less. Best friend mode is on — now what's good?"
            }
            "be witty", "witty mode" -> {
                val m = LocalMemoryStore(context)
                m.saveConfig(m.loadConfig().copy(personalityTone = "witty"))
                return "Witty mode on."
            }
            "be warm", "warm mode" -> {
                val m = LocalMemoryStore(context)
                m.saveConfig(m.loadConfig().copy(personalityTone = "warm"))
                return "Warm mode on."
            }
            "be tactical", "tactical mode", "iron man mode" -> {
                val m = LocalMemoryStore(context)
                m.saveConfig(m.loadConfig().copy(personalityTone = "tactical"))
                return "Tactical mode on."
            }
            "be brief", "short mode", "be short" -> {
                val m = LocalMemoryStore(context)
                m.saveConfig(m.loadConfig().copy(personalityTone = "short"))
                return "Short mode on."
            }
        }

        // Co-Pilot mode switcher ($0, instant)
        when (norm) {
            "copilot off", "co pilot off", "turn off copilot" -> {
                val m = LocalMemoryStore(context)
                m.saveConfig(m.loadConfig().copy(copilotMode = "off"))
                return "Co-Pilot off."
            }
            "copilot subtle", "co pilot subtle" -> {
                val m = LocalMemoryStore(context)
                m.saveConfig(m.loadConfig().copy(copilotMode = "subtle"))
                return "Co-Pilot subtle."
            }
            "copilot active", "co pilot active", "turn on copilot" -> {
                val m = LocalMemoryStore(context)
                m.saveConfig(m.loadConfig().copy(copilotMode = "active"))
                return "Co-Pilot active."
            }
            "copilot chatty", "co pilot chatty", "chatty mode" -> {
                val m = LocalMemoryStore(context)
                m.saveConfig(m.loadConfig().copy(copilotMode = "chatty"))
                return "Co-Pilot chatty mode on."
            }
        }

        // Smart Clipboard follow-ups ($0, instant)
        if (norm in setOf("open copied link", "open link") && CompanionEngine.lastClipboardKind == "url" && CompanionEngine.lastClipboardValue.isNotBlank()) {
            return commands.openUrl(CompanionEngine.lastClipboardValue).second
        }
        if (norm in setOf("save copied link", "save link") && CompanionEngine.lastClipboardValue.isNotBlank()) {
            BrainStore.get(context).addFact(CompanionEngine.lastClipboardValue, category = "note", tags = "link")
            return "Saved link."
        }
        if (norm == "call it" && CompanionEngine.lastClipboardKind == "phone" && CompanionEngine.lastClipboardValue.isNotBlank()) {
            return commands.makeCall(CompanionEngine.lastClipboardValue).second
        }

        // VIP caller tagging ("vip mom" / "add vip 0821234567")
        Regex("^(?:add )?vip\\s+(.+)$").find(norm)?.let { m ->
            val who = m.groupValues[1].trim()
            if (who.length >= 2) {
                BrainStore.get(context).addFact(who, category = "vip", tags = "vip caller")
                return "Saved $who as VIP caller."
            }
        }

        // Read recent Quick Notes
        if (norm in setOf("my notes", "read my notes", "read notes", "show notes", "list notes")) {
            val notes = BrainStore.get(context).listFacts(10)
                .filter { it.category.equals("note", true) }
                .take(5)
            return if (notes.isEmpty()) {
                "You don't have any quick notes yet."
            } else {
                "Recent notes: " + notes.joinToString("; ") { it.content } + "."
            }
        }

        // Continuous Goal shortcuts ($0, instant)
        when (norm) {
            "goal status", "whats my goal", "what is my goal", "check goal" -> {
                return GoalManager.formatStatus(context)
            }
            "stop goal", "cancel goal", "clear goal", "end goal" -> {
                onCancel()
                return GoalManager.cancelGoal(context)
            }
            "finish goal", "goal done", "goal complete", "complete goal" -> {
                onCancel()
                return GoalManager.completeGoal(context)
            }
        }

        // Daily Briefing ($0, instant)
        if (norm in setOf("brief me", "daily briefing", "morning briefing", "status report", "whats going on", "daily summary")) {
            return buildDailyBriefing(context)
        }

        // Battery Saver Mode ($0, instant)
        if (norm in setOf("battery saver", "power saver", "save battery", "low power mode")) {
            val mem = LocalMemoryStore(context)
            val cfg = mem.loadConfig()
            mem.saveConfig(cfg.copy(realtimeMode = false))
            x24AccessibilityService.setRealtimeMode(false)
            val brRes = commands.setBrightness("PERCENT", 25)
            val pct = getBatteryPercent(context)
            val brNote = if (brRes.first) "brightness at 25%" else "couldn't adjust brightness"
            return "Battery saver on — Real-Time watch off, $brNote. Battery is at ${if (pct >= 0) "$pct%" else "unknown"}."
        }

        // Instant Notifications ($0, no LLM round trip; replies still confirm normally!)
        if (norm in setOf("read notifications", "read my notifications", "any messages", "any notifications", "check notifications", "my notifications")) {
            return readNotificationsSummary(context)
        }
        if (norm in setOf("clear notifications", "dismiss notifications", "clear all notifications")) {
            val svc = x24NotificationService.instance
                ?: return "Notification access is off."
            return try {
                svc.cancelAllNotifications()
                "Notifications cleared."
            } catch (_: Exception) {
                "Couldn't clear notifications."
            }
        }

        // Clipboard helpers
        if (norm in setOf("read clipboard", "whats on my clipboard", "what is on my clipboard", "clipboard")) {
            val res = commands.clipboardGet()
            return if (res.first) res.second.take(220) else "Clipboard is empty."
        }
        if (norm in setOf("clear clipboard", "empty clipboard")) {
            commands.clipboardSet("")
            return "Clipboard cleared."
        }

        // Media controls
        when (norm) {
            "pause", "pause music", "stop music" -> {
                commands.mediaControl("PAUSE")
                return "Paused."
            }
            "play music", "resume", "resume music" -> {
                commands.mediaControl("PLAY")
                return "Resumed."
            }
            "next", "next song", "skip", "skip song" -> {
                commands.mediaControl("NEXT")
                return "Skipped."
            }
            "previous", "previous song", "last song" -> {
                commands.mediaControl("PREVIOUS")
                return "Going back a track."
            }
        }

        // Volume controls (incl. exact percent!)
        when (norm) {
            "volume up", "louder", "turn it up" -> {
                commands.setVolume("UP")
                return "Volume up."
            }
            "volume down", "quieter", "turn it down" -> {
                commands.setVolume("DOWN")
                return "Volume down."
            }
            "mute", "mute volume" -> {
                commands.setVolume("MUTE")
                return "Muted."
            }
            "max volume", "full volume" -> {
                commands.setVolume("MAX")
                return "Volume maxed."
            }
        }
        Regex("^(?:set |turn |decrease |increase |change )?(?:the )?volume (?:to |at )?(\\d{1,3})$")
            .find(norm)?.let { m ->
                val pct = m.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: return@let
                return commands.setVolume("PERCENT", pct).second
            }

        // Brightness controls (incl. exact percent!)
        when (norm) {
            "brightness up", "brighter", "turn up brightness", "increase brightness" -> {
                return commands.setBrightness("UP").second
            }
            "brightness down", "dim", "dim screen", "dim the screen", "darker", "lower brightness", "decrease brightness" -> {
                return commands.setBrightness("DOWN").second
            }
            "max brightness", "full brightness" -> {
                return commands.setBrightness("MAX").second
            }
            "min brightness", "minimum brightness", "lowest brightness" -> {
                return commands.setBrightness("MIN").second
            }
        }
        Regex("^(?:set |change |dim )?(?:the )?brightness (?:to |at )?(\\d{1,3})$")
            .find(norm)?.let { m ->
                val pct = m.groupValues[1].toIntOrNull()?.coerceIn(1, 100) ?: return@let
                return commands.setBrightness("PERCENT", pct).second
            }

        // DND & Auto-rotate toggles
        when (norm) {
            "dnd on", "do not disturb on", "turn on dnd", "turn on do not disturb", "enable dnd" ->
                return commands.toggleDnd(true).second
            "dnd off", "do not disturb off", "turn off dnd", "turn off do not disturb", "disable dnd" ->
                return commands.toggleDnd(false).second
            "auto rotate on", "rotate on", "turn on auto rotate", "enable auto rotate" ->
                return commands.toggleAutoRotate(true).second
            "auto rotate off", "rotate off", "turn off auto rotate", "disable auto rotate" ->
                return commands.toggleAutoRotate(false).second
        }

        // Flashlight
        when (norm) {
            "flashlight on", "torch on", "turn on flashlight", "turn on the flashlight" -> {
                return commands.setFlashlight(true).second
            }
            "flashlight off", "torch off", "turn off flashlight", "turn off the flashlight" -> {
                return commands.setFlashlight(false).second
            }
        }

        // Quick Settings panels
        when (norm) {
            "wifi settings", "wi fi settings", "open wifi", "open wifi settings", "internet settings" ->
                return commands.openSettings("wifi").second
            "bluetooth settings", "open bluetooth", "open bluetooth settings" ->
                return commands.openSettings("bluetooth").second
            "display settings", "screen settings" ->
                return commands.openSettings("display").second
            "sound settings", "audio settings" ->
                return commands.openSettings("sound").second
            "battery settings" ->
                return commands.openSettings("battery").second
            "location settings", "gps settings" ->
                return commands.openSettings("location").second
        }

        // Instant Timers ("set timer 5 minutes", "timer 30 seconds", "set a 10 minute timer")
        tryParseTimer(norm)?.let { (secs, label) ->
            return commands.setTimer(secs, label).second
        }

        // Instant Alarms ("set alarm 7 am", "set alarm for 6 30 am", "alarm 14 30")
        tryParseAlarm(norm)?.let { (h, min) ->
            return commands.setAlarm(h, min).second
        }

        // Named Routines ("study mode", "night mode", "morning reset", "run routine ...")
        tryRunRoutine(context, norm, commands)?.let { return it }

        // Simple navigation
        val access = x24AccessibilityService.instance
        if (access != null) {
            when (norm) {
                "go home", "home screen" -> {
                    access.performGlobal(AccessibilityService.GLOBAL_ACTION_HOME)
                    return "Home."
                }
                "go back" -> {
                    access.performGlobal(AccessibilityService.GLOBAL_ACTION_BACK)
                    return "Back."
                }
                "lock screen", "lock phone", "lock my phone" -> {
                    access.performGlobal(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                    return "Locked."
                }
                "recents", "recent apps", "open recents" -> {
                    access.performGlobal(AccessibilityService.GLOBAL_ACTION_RECENTS)
                    return "Recents."
                }
                "quick settings" -> {
                    access.performGlobal(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                    return "Quick settings."
                }
                "open notifications", "pull down notifications", "show notifications" -> {
                    access.performGlobal(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                    return "Notifications."
                }
            }
        }

        // Instant clock, date & battery checks
        if (norm in setOf("what time is it", "whats the time", "what is the time", "time")) {
            val t = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            return "It's $t."
        }
        if (norm in setOf("what day is it", "whats the date", "what is the date", "date", "todays date", "today")) {
            val d = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())
            return "Today is $d."
        }
        if (norm in setOf("battery", "battery level", "whats my battery", "check battery")) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val charging = bm?.isCharging == true
            return if (pct >= 0) "Battery is at $pct%${if (charging) " and charging" else ""}." else null
        }

        // Simple one-shot app launch ("open chess.com", "open d tech music", "open termux")
        if (norm.startsWith("open ") && !norm.contains(" and ") && !norm.contains(" to ") &&
            !norm.contains(" play ") && !norm.contains(" search ") && !norm.contains(" then ") &&
            !norm.contains(" settings") && !norm.contains(" url ")
        ) {
            val appQuery = norm.removePrefix("open ")
                .replace(Regex("\\b(com|net|org|io|app|co za)$"), "")
                .trim()
            if (appQuery.isNotEmpty() && appQuery.split(" ").size <= 3) {
                val aliasPkg = appMemory.resolveAlias(appQuery)
                val res = commands.launchApp(aliasPkg ?: appQuery)
                if (res.first) {
                    return res.second
                }
            }
        }

        return null
    }

    private fun getBatteryPercent(context: Context): Int {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        return bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    }

    private fun readNotificationsSummary(context: Context): String {
        val svc = x24NotificationService.instance
            ?: return "Notification access is off."
        val cfg = LocalMemoryStore(context).loadConfig()
        val entries = svc.getActiveEntries(cfg.ignoredNotifPackages)
        if (entries.isEmpty()) return "No unread notifications."
        val top = entries.take(5).joinToString("; ") { e ->
            val preview = e.text.replace(Regex("\\s+"), " ").take(65)
            if (preview.isNotBlank()) "${e.title}: $preview" else e.title
        }
        val more = if (entries.size > 5) " (+${entries.size - 5} more)" else ""
        return "${entries.size} notification${if (entries.size == 1) "" else "s"} — $top$more."
    }

    internal fun buildDailyBriefing(context: Context): String {
        val time = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
        val date = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.isCharging == true
        val batt = if (pct >= 0) "Battery $pct%${if (charging) " charging" else ""}" else "Battery unknown"

        val weather = CalendarWeatherHelper.getCachedWeatherShort(context)
        val weatherPart = if (weather.isNotBlank()) " Weather: $weather." else ""

        val calPart = if (CalendarWeatherHelper.hasCalendarPermission(context)) {
            val ev = CalendarWeatherHelper.readEventsForDay(context, 0)
            if (ev.isEmpty()) " Clear calendar today." else " ${ev.size} calendar event${if (ev.size == 1) "" else "s"} today (next: ${ev.first().title})."
        } else ""

        val cfg = LocalMemoryStore(context).loadConfig()
        val entries = try {
            x24NotificationService.instance?.getActiveEntries(cfg.ignoredNotifPackages).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val notifPart = if (entries.isEmpty()) {
            "No unread notifications."
        } else {
            val senders = entries.map { it.title }.distinct().take(3).joinToString(", ")
            "${entries.size} notification${if (entries.size == 1) "" else "s"} from $senders."
        }

        val queued = try { TaskQueueStore.loadAll(context).size } catch (_: Exception) { 0 }
        val qPart = if (queued > 0) " $queued queued task${if (queued == 1) "" else "s"}." else ""

        val goal = GoalManager.load(context)
        val gPart = if (goal.active) " Active goal: ${goal.title}." else ""

        return "It's $time on $date. $batt.$weatherPart$calPart $notifPart$qPart$gPart"
    }

    private fun tryParseTimer(norm: String): Pair<Int, String>? {
        val m1 = Regex("^(?:set (?:a )?)?timer (?:for )?(\\d+)\\s*(s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hrs|hour|hours)$")
            .find(norm)
        val m2 = Regex("^(?:set (?:a )?)?(\\d+)\\s*(s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hrs|hour|hours)\\s+timer$")
            .find(norm)
        val m = m1 ?: m2 ?: return null
        val n = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val unit = m.groupValues[2]
        val secs = when {
            unit.startsWith("h") -> n * 3600
            unit.startsWith("m") -> n * 60
            else -> n
        }
        return secs to "Jarvis $n$unit timer"
    }

    private fun tryParseAlarm(norm: String): Pair<Int, Int>? {
        val m = Regex("^(?:set (?:an )?)?alarm (?:for |at )?(\\d{1,2})(?:\\s*[:\\s]\\s*(\\d{2}))?\\s*(am|pm|a m|p m)?$")
            .find(norm) ?: return null
        var h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val mer = m.groupValues[3].replace(" ", "")
        if (min !in 0..59) return null
        when (mer) {
            "am" -> {
                if (h !in 1..12) return null
                if (h == 12) h = 0
            }
            "pm" -> {
                if (h !in 1..12) return null
                if (h < 12) h += 12
            }
            else -> {
                if (h !in 0..23) return null
            }
        }
        return h to min
    }

    private fun tryRunRoutine(context: Context, norm: String, commands: CommandManager): String? {
        val explicit = Regex("^(?:run|start|activate)\\s+(?:routine|scene)\\s+(.+)$").find(norm)?.groupValues?.get(1)
        val query = explicit ?: when (norm) {
            "study mode", "night mode", "morning reset" -> norm
            else -> return null
        }
        val rm = RoutinesManager(context)
        val scene = rm.findRoutine(query) ?: return null
        val notes = mutableListOf<String>()
        scene.steps.forEachIndexed { idx, step ->
            val call = rm.stepToToolCall(step, idx)
            when (call.name) {
                "toggle_dnd" -> notes.add(commands.toggleDnd(call.getBoolean("on", true)).second)
                "set_brightness" -> {
                    val p = if (call.args.has("percent")) call.getInt("percent", 50) else null
                    notes.add(commands.setBrightness(call.getString("action", "PERCENT"), p).second)
                }
                "set_volume" -> {
                    val p = if (call.args.has("percent")) call.getInt("percent", 50) else null
                    notes.add(commands.setVolume(call.getString("action", "PERCENT"), p).second)
                }
                "set_flashlight" -> notes.add(commands.setFlashlight(call.getBoolean("on", true)).second)
                "toggle_rotate" -> notes.add(commands.toggleAutoRotate(call.getBoolean("on", true)).second)
                "open_termux" -> notes.add(TermuxBridge(context).openTermux().output)
                "open_app" -> notes.add(commands.launchApp(call.getString("name")).second)
                "open_settings" -> notes.add(commands.openSettings(call.getString("panel", "main")).second)
                "read_notifications" -> notes.add(readNotificationsSummary(context))
                "get_device_status" -> notes.add(commands.getDeviceStatusSummary())
            }
        }
        val niceName = scene.name.replace("_", " ")
        return if (notes.isEmpty()) "Ran $niceName." else "Ran $niceName: ${notes.joinToString(" ")}"
    }
}
