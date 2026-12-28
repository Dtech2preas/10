package com.jonas.x24.agent

import android.content.Context
import com.jonas.x24.commands.CommandManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Houses two lightweight daily helpers:
 *  - Sleep-Cycle Alarm Picker (90-min cycles + 15m fall-asleep buffer)
 *  - Quick Link & Expense Vault (backed by BrainStore SQLite `facts`)
 */
object VaultHelper {

    // --- Sleep-Cycle Alarm Picker ---

    fun computeWakeTime(cycles: Int): Pair<Int, Int> {
        val c = cycles.coerceIn(1, 8)
        val cal = Calendar.getInstance().apply {
            add(Calendar.MINUTE, 15 + (c * 90))
        }
        return cal.get(Calendar.HOUR_OF_DAY) to cal.get(Calendar.MINUTE)
    }

    fun formatBestWakeTimes(): String {
        val tf = SimpleDateFormat("h:mm a", Locale.getDefault())
        val opts = listOf(4, 5, 6).map { c ->
            val cal = Calendar.getInstance().apply { add(Calendar.MINUTE, 15 + c * 90) }
            "${tf.format(cal.time)} (${c} cycles)"
        }
        return "If you sleep now, best wake times: ${opts.joinToString(", ")}."
    }

    fun trySetCycleAlarm(norm: String, commands: CommandManager): String? {
        if (norm in setOf("best time to wake up", "sleep cycles", "when should i wake up", "wake up times")) {
            return formatBestWakeTimes()
        }
        val m = Regex("(?:wake me up in|alarm for|set alarm for)\\s+(\\d)\\s*(?:sleep )?cycles?").find(norm) ?: return null
        val cycles = m.groupValues[1].toIntOrNull()?.coerceIn(1, 8) ?: return null
        val (h, min) = computeWakeTime(cycles)
        val res = commands.setAlarm(h, min, "Jarvis ${cycles}-cycle alarm")
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, min)
        }
        val tf = SimpleDateFormat("h:mm a", Locale.getDefault()).format(cal.time)
        return if (res.first) "Set a $cycles-cycle alarm for $tf." else res.second
    }

    // --- Quick Expense Vault ---

    fun saveExpense(context: Context, amount: Double, item: String, currency: String = "R"): String {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val cleanItem = item.trim().ifBlank { "general" }
        val amtStr = if (amount % 1.0 == 0.0) amount.toInt().toString() else String.format(Locale.US, "%.2f", amount)
        BrainStore.get(context).addFact(
            content = "$currency$amtStr on $cleanItem ($today)",
            category = "expense",
            tags = "$today amt=${String.format(Locale.US, "%.2f", amount)}"
        )
        return "Logged $currency$amtStr on $cleanItem."
    }

    fun tryLogExpense(context: Context, norm: String): String? {
        val m = Regex("^(?:i )?spent\\s+(?:r|zar|[$]|usd)?\\s*(\\d+(?:\\.\\d{1,2})?)\\s*(?:on |for )?(.+)?$").find(norm)
            ?: return null
        val amt = m.groupValues[1].toDoubleOrNull()?.takeIf { it > 0.0 } ?: return null
        val item = m.groupValues[2].trim().ifBlank { "general" }
        val cur = if (norm.contains("usd") || norm.contains("dollar")) "$" else "R"
        return saveExpense(context, amt, item, cur)
    }

    fun summarizeExpenses(context: Context, days: Int = 7): String {
        val cutoff = System.currentTimeMillis() - (days.coerceIn(1, 365) * 24 * 3600_000L)
        val entries = BrainStore.get(context).listFacts(200).filter {
            it.category.equals("expense", true) && it.updatedAt >= cutoff
        }
        val label = if (days <= 1) "today" else "the last $days days"
        if (entries.isEmpty()) return "No expenses logged for $label."
        var total = 0.0
        for (e in entries) {
            val m = Regex("amt=(\\d+(?:\\.\\d+)?)").find(e.tags)
            total += m?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        }
        val totStr = if (total % 1.0 == 0.0) total.toInt().toString() else String.format(Locale.US, "%.2f", total)
        val recent = entries.take(3).joinToString("; ") { it.content }
        return "Spent R$totStr over $label (${entries.size} item${if (entries.size == 1) "" else "s"}): $recent."
    }

    // --- Quick Link Vault ---

    fun saveLink(context: Context, url: String, note: String = ""): String {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return "No link to save."
        val body = if (note.isNotBlank()) "$note — $cleanUrl" else cleanUrl
        BrainStore.get(context).addFact(body, category = "link", tags = "link vault")
        return "Saved link."
    }

    fun searchLinks(context: Context, query: String = ""): String {
        val q = query.trim().lowercase()
        val links = BrainStore.get(context).listFacts(200).filter {
            it.category.equals("link", true) || it.tags.contains("link", true)
        }.filter {
            q.isEmpty() || it.content.lowercase().contains(q)
        }
        if (links.isEmpty()) return if (q.isEmpty()) "No saved links yet." else "No saved links matched \"$query\"."
        return "Saved links: " + links.take(4).joinToString("; ") { it.content.take(100) } + "."
    }
}
