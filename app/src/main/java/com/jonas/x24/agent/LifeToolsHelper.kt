package com.jonas.x24.agent

import android.content.Context
import com.jonas.x24.commands.CommandManager
import com.jonas.x24.services.x24NotificationService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Daily Life & Personal Productivity pack (#23, #24, #25, #26, #28) backed by BrainStore SQLite.
 * Zero extra tables needed — cleanly namespaced via `category` in `facts`.
 */
object LifeToolsHelper {

    private fun todayStr(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    // --- #23 WhatsApp / Telegram Smart Digest ---
    fun buildChatDigest(context: Context): String {
        val svc = x24NotificationService.instance
            ?: return "Notification access is off. Enable it in Jarvis → Permissions."
        val cfg = LocalMemoryStore(context).loadConfig()
        val entries = svc.getActiveEntries(cfg.ignoredNotifPackages)
            .filter {
                val p = it.packageName.lowercase()
                p.contains("whatsapp") || p.contains("telegram") || p.contains("messaging") || p.contains("sms") || p.contains("mms")
            }
        if (entries.isEmpty()) return "No unread WhatsApp, Telegram, or SMS messages."
        val grouped = entries.groupBy { it.title.ifBlank { it.packageName.substringAfterLast('.') } }
        val lines = grouped.entries.take(8).map { (sender, list) ->
            val last = list.last()
            val preview = last.text.replace(Regex("\\s+"), " ").take(80)
            "• $sender (${list.size}): \"$preview\"" + if (last.canReply) " [#${last.index} replyable]" else ""
        }
        return "${entries.size} unread chat message(s) from ${grouped.size} contact(s):\n${lines.joinToString("\n")}"
    }

    // --- #24 Voice Journal / Idea Inbox ---
    fun saveIdea(context: Context, idea: String): String {
        val clean = idea.trim()
        if (clean.length < 2) return "Idea was empty."
        val stamp = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date())
        BrainStore.get(context).addFact("[$stamp] $clean", category = "idea", tags = "journal ${todayStr()}")
        return "Idea logged."
    }

    fun listIdeas(context: Context, limit: Int = 6): String {
        val ideas = BrainStore.get(context).listFacts(200).filter { it.category == "idea" }.take(limit)
        if (ideas.isEmpty()) return "Your idea inbox is empty."
        return "Recent ideas:\n" + ideas.joinToString("\n") { "• ${it.content}" }
    }

    // --- #25 Smart Grocery / To-Do Lists ---
    fun addListItem(context: Context, listType: String, item: String): String {
        val clean = item.trim().trimEnd('.')
        if (clean.isEmpty()) return "What should I add?"
        val cat = if (listType.contains("shop") || listType.contains("grocer")) "grocery" else "todo"
        BrainStore.get(context).addFact(clean, category = cat, tags = "open")
        return "Added \"$clean\" to your ${if (cat == "grocery") "shopping" else "to-do"} list."
    }

    fun showList(context: Context, listType: String): String {
        val cat = if (listType.contains("shop") || listType.contains("grocer")) "grocery" else "todo"
        val items = BrainStore.get(context).listFacts(200)
            .filter { it.category == cat && !it.tags.contains("done") }
        val label = if (cat == "grocery") "shopping list" else "to-do list"
        if (items.isEmpty()) return "Your $label is clear."
        return "Your $label (${items.size}): " + items.joinToString(", ") { it.content } + "."
    }

    fun checkOffItem(context: Context, listType: String, item: String): String {
        val q = item.trim().lowercase()
        val cat = if (listType.contains("shop") || listType.contains("grocer")) "grocery" else "todo"
        val brain = BrainStore.get(context)
        val match = brain.listFacts(200).firstOrNull {
            it.category == cat && it.content.lowercase().contains(q) && !it.tags.contains("done")
        } ?: brain.listFacts(200).firstOrNull {
            (it.category == "grocery" || it.category == "todo") && it.content.lowercase().contains(q) && !it.tags.contains("done")
        } ?: return "Couldn't find \"$item\" on your list."
        brain.updateFactTags(match.id, "done ${todayStr()}")
        return "Checked off \"${match.content}\"."
    }

    // --- #26 Recurring Habits Tracker ---
    fun logHabit(context: Context, habit: String): String {
        val clean = habit.trim().lowercase().replace(Regex("^(a|the|my)\\s+"), "")
        if (clean.isEmpty()) return "Which habit should I log?"
        val today = todayStr()
        val brain = BrainStore.get(context)
        val existing = brain.listFacts(300).firstOrNull {
            it.category == "habit_log" && it.tags.contains(today) && it.content.equals(clean, true)
        }
        if (existing != null) return "Already logged \"$clean\" today."
        brain.addFact(clean, category = "habit_log", tags = today)
        val streak = computeHabitStreak(context, clean)
        return "Logged \"$clean\"! Current streak: $streak day${if (streak == 1) "" else "s"}."
    }

    fun computeHabitStreak(context: Context, habit: String): Int {
        val hLow = habit.trim().lowercase()
        val days = BrainStore.get(context).listFacts(400)
            .filter { it.category == "habit_log" && it.content.equals(hLow, true) }
            .mapNotNull { Regex("\\d{4}-\\d{2}-\\d{2}").find(it.tags)?.value }
            .toSet()
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        var streak = 0
        val cal = java.util.Calendar.getInstance()
        while (true) {
            val key = fmt.format(cal.time)
            if (key in days) {
                streak++
                cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
            } else if (streak == 0) {
                // Allow checking streak before today's entry is logged
                cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
                if (fmt.format(cal.time) !in days) break
            } else break
        }
        return streak
    }

    fun habitStreakSummary(context: Context): String {
        val logs = BrainStore.get(context).listFacts(400).filter { it.category == "habit_log" }
        val names = logs.map { it.content.lowercase() }.distinct()
        if (names.isEmpty()) return "No habits logged yet. Say \"log workout\" or \"water reminder every 2 hours\"."
        val parts = names.take(6).map { h ->
            val st = computeHabitStreak(context, h)
            "$h: ${st}d streak"
        }
        return "Habits — ${parts.joinToString(", ")}."
    }

    // --- #28 Contact Nicknames & Quick Call/Text Rules ---
    fun saveContactNickname(context: Context, nickname: String, number: String): String {
        val nick = nickname.trim().lowercase()
        val num = number.replace(Regex("[^+0-9]"), "")
        if (nick.isEmpty() || num.length < 3) return "Need a nickname and phone number."
        val brain = BrainStore.get(context)
        brain.listFacts(200).filter { it.category == "contact_alias" && it.tags.equals(nick, true) }
            .forEach { brain.deleteFact(it.id) }
        brain.addFact("$nick -> $num", category = "contact_alias", tags = nick)
        return "Saved $nick as $num."
    }

    fun resolveContactNickname(context: Context, nameOrNumber: String): String? {
        val q = nameOrNumber.trim().lowercase()
        if (q.all { it.isDigit() || it == '+' || it == ' ' }) return q.replace(" ", "")
        val match = BrainStore.get(context).listFacts(200).firstOrNull {
            it.category == "contact_alias" && it.tags.equals(q, true)
        } ?: return null
        return match.content.substringAfter("->").trim().takeIf { it.isNotBlank() }
    }

    fun listContacts(context: Context): String {
        val items = BrainStore.get(context).listFacts(200).filter { it.category == "contact_alias" }
        if (items.isEmpty()) return "No contact nicknames saved yet. Say \"save Mom as 0821234567\"."
        return "Saved contacts:\n" + items.joinToString("\n") { "• ${it.content}" }
    }

    fun tryHandleQuick(context: Context, trimmed: String, norm: String, commands: CommandManager): String? {
        // #23 Chat Digest
        if (norm in setOf("summarize my chats", "chat digest", "unread chats", "read my chats", "whatsapp digest", "telegram digest")) {
            return buildChatDigest(context)
        }
        // #24 Idea Inbox / Voice Journal
        val ideaPrefix = listOf("idea:", "idea ", "dump thought:", "dump thought ", "journal:", "thought:")
            .firstOrNull { trimmed.lowercase(Locale.US).startsWith(it) }
        if (ideaPrefix != null && trimmed.length > ideaPrefix.length + 1) {
            return saveIdea(context, trimmed.substring(ideaPrefix.length))
        }
        if (norm in setOf("review my ideas", "my ideas", "show ideas", "read my ideas", "idea inbox")) {
            return listIdeas(context)
        }
        // #25 Grocery / To-Do Lists
        Regex("^add\\s+(.+?)\\s+to\\s+(?:my\\s+)?(shopping|grocery|todo|to do)(?:\\s+list)?$").find(norm)?.let { m ->
            return addListItem(context, m.groupValues[2], m.groupValues[1])
        }
        Regex("^(?:show|read|list)\\s+(?:my\\s+)?(shopping|grocery|todo|to do)(?:\\s+list)?$").find(norm)?.let { m ->
            return showList(context, m.groupValues[1])
        }
        Regex("^(?:check off|tick off|complete|done)\\s+(.+?)(?:\\s+from\\s+(?:my\\s+)?(shopping|grocery|todo|to do)(?:\\s+list)?)?$").find(norm)?.let { m ->
            val listT = m.groupValues.getOrNull(2).orEmpty().ifBlank { "todo" }
            if (m.groupValues[1] !in setOf("with termux", "goal", "task", "it")) {
                val res = checkOffItem(context, listT, m.groupValues[1])
                if (!res.startsWith("Couldn't find")) return res
            }
        }
        // #26 Recurring Habits Tracker
        Regex("^water reminder every\\s+(\\d+)\\s*(?:h|hr|hrs|hour|hours)$").find(norm)?.let { m ->
            val hrs = m.groupValues[1].toIntOrNull()?.coerceIn(1, 12) ?: 2
            val res = ReminderScheduler.scheduleInMinutes(context, hrs * 60, "Drink some water!")
            return "Water reminder set (every ${hrs}h): ${res.second}"
        }
        Regex("^log\\s+(?:my\\s+)?(.+)$").find(norm)?.let { m ->
            val h = m.groupValues[1].trim()
            if (h.length in 2..30 && !h.contains("out")) return logHabit(context, h)
        }
        if (norm in setOf("streak status", "habit streaks", "my streaks")) {
            return habitStreakSummary(context)
        }
        // #28 Contact Nicknames ("save mom as 0821234567", "call mom")
        Regex("^save\\s+([a-z][a-z0-9 ]{0,20})\\s+as\\s+([+0-9 ]{6,18})$").find(norm)?.let { m ->
            return saveContactNickname(context, m.groupValues[1], m.groupValues[2])
        }
        Regex("^call\\s+([a-z][a-z0-9 ]{0,20})$").find(norm)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target !in setOf("back", "it", "them back")) {
                val num = resolveContactNickname(context, target)
                if (num != null) {
                    val confirm = LocalMemoryStore(context).loadConfig().confirmSensitive
                    if (!confirm) return commands.makeCall(num).second
                    return null // Let LLM/SafetyGate show confirmation card when confirmSensitive=ON
                }
            }
        }
        if (norm in setOf("my contacts", "saved contacts", "contact nicknames")) {
            return listContacts(context)
        }
        return null
    }
}
