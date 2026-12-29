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

    // --- #29 Expense Categories & Monthly Budget Alert ---

    private const val PREFS_BUDGET = "jarvis_budget_prefs"
    private const val KEY_MONTHLY_CAP = "monthly_cap"
    private const val DEFAULT_MONTHLY_CAP = 2000.0

    fun setMonthlyBudget(context: Context, amount: Double): String {
        val cap = amount.coerceAtLeast(50.0)
        context.applicationContext.getSharedPreferences(PREFS_BUDGET, Context.MODE_PRIVATE)
            .edit().putString(KEY_MONTHLY_CAP, cap.toString()).apply()
        val capStr = if (cap % 1.0 == 0.0) cap.toInt().toString() else String.format(Locale.US, "%.2f", cap)
        return "Monthly expense budget set to R$capStr."
    }

    fun getMonthlyBudget(context: Context): Double =
        context.applicationContext.getSharedPreferences(PREFS_BUDGET, Context.MODE_PRIVATE)
            .getString(KEY_MONTHLY_CAP, DEFAULT_MONTHLY_CAP.toString())?.toDoubleOrNull() ?: DEFAULT_MONTHLY_CAP

    private fun categorizeExpense(item: String): String {
        val l = item.lowercase()
        return when {
            Regex("food|burger|pizza|lunch|dinner|breakfast|coffee|snack|grocer|kfc|mcd|nando|drink").containsMatchIn(l) -> "food"
            Regex("uber|bolt|taxi|bus|petrol|fuel|ride|transport|fare").containsMatchIn(l) -> "transport"
            Regex("data|airtime|wifi|internet|vodacom|mtn|telkom|cell c|bundle").containsMatchIn(l) -> "data"
            Regex("rent|electricity|power|water|bill|netflix|spotify|sub|insurance").containsMatchIn(l) -> "bills"
            else -> "general"
        }
    }

    fun saveExpense(context: Context, amount: Double, item: String, currency: String = "R"): String {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val month = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
        val cleanItem = item.trim().ifBlank { "general" }
        val cat = categorizeExpense(cleanItem)
        val amtStr = if (amount % 1.0 == 0.0) amount.toInt().toString() else String.format(Locale.US, "%.2f", amount)
        BrainStore.get(context).addFact(
            content = "$currency$amtStr on $cleanItem [$cat] ($today)",
            category = "expense",
            tags = "$today $month cat=$cat amt=${String.format(Locale.US, "%.2f", amount)}"
        )
        val (monthTotal, cap) = getMonthlyTotalAndCap(context)
        val pct = if (cap > 0) (monthTotal / cap * 100.0).toInt() else 0
        val alert = when {
            pct >= 100 -> " Heads up: you've hit $pct% of your R${cap.toInt()} monthly budget!"
            pct >= 80 -> " Budget alert: you're at $pct% (R${monthTotal.toInt()} of R${cap.toInt()}) this month."
            else -> ""
        }
        return "Logged $currency$amtStr on $cleanItem ($cat).$alert"
    }

    fun getMonthlyTotalAndCap(context: Context): Pair<Double, Double> {
        val month = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
        val total = BrainStore.get(context).listFacts(400)
            .filter { it.category.equals("expense", true) && it.tags.contains(month) }
            .sumOf { e -> Regex("amt=(\\d+(?:\\.\\d+)?)").find(e.tags)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0 }
        return total to getMonthlyBudget(context)
    }

    fun getTodaySpend(context: Context): Double {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return BrainStore.get(context).listFacts(200)
            .filter { it.category.equals("expense", true) && it.tags.contains(today) }
            .sumOf { e -> Regex("amt=(\\d+(?:\\.\\d+)?)").find(e.tags)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0 }
    }

    fun tryLogExpense(context: Context, norm: String): String? {
        Regex("^(?:set )?(?:monthly )?budget(?: to)?\\s+(?:r|zar)?\\s*(\\d+(?:\\.\\d{1,2})?)$").find(norm)?.let { m ->
            val cap = m.groupValues[1].toDoubleOrNull() ?: return@let
            return setMonthlyBudget(context, cap)
        }
        val m = Regex("^(?:i )?spent\\s+(?:r|zar|[$]|usd)?\\s*(\\d+(?:\\.\\d{1,2})?)\\s*(?:on |for )?(.+)?$").find(norm)
            ?: return null
        val amt = m.groupValues[1].toDoubleOrNull()?.takeIf { it > 0.0 } ?: return null
        val item = m.groupValues[2].trim().ifBlank { "general" }
        val cur = if (norm.contains("usd") || norm.contains("dollar")) "$" else "R"
        return saveExpense(context, amt, item, cur)
    }

    fun summarizeExpenses(context: Context, days: Int = 7): String {
        val cutoff = System.currentTimeMillis() - (days.coerceIn(1, 365) * 24 * 3600_000L)
        val entries = BrainStore.get(context).listFacts(300).filter {
            it.category.equals("expense", true) && it.updatedAt >= cutoff
        }
        val label = if (days <= 1) "today" else "the last $days days"
        if (entries.isEmpty()) return "No expenses logged for $label."
        var total = 0.0
        val byCat = mutableMapOf<String, Double>()
        for (e in entries) {
            val amt = Regex("amt=(\\d+(?:\\.\\d+)?)").find(e.tags)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            val cat = Regex("cat=([a-z]+)").find(e.tags)?.groupValues?.get(1) ?: categorizeExpense(e.content)
            total += amt
            byCat[cat] = (byCat[cat] ?: 0.0) + amt
        }
        val totStr = if (total % 1.0 == 0.0) total.toInt().toString() else String.format(Locale.US, "%.2f", total)
        val catStr = byCat.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} R${it.value.toInt()}" }
        val (_, cap) = getMonthlyTotalAndCap(context)
        return "Spent R$totStr over $label (${entries.size} item${if (entries.size == 1) "" else "s"}): $catStr. Budget cap: R${cap.toInt()}/mo."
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
