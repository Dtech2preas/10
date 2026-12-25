package com.jonas.x24.agent

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tracks daily and monthly token usage & estimated USD cost from Gemini's
 * usageMetadata so the user can monitor their monthly credit budget live.
 */
object TokenTracker {

    private const val PREFS = "jarvis_token_meter"
    private const val KEY_DAY = "day_key"
    private const val KEY_MONTH = "month_key"
    private const val KEY_DAY_IN = "day_in"
    private const val KEY_DAY_OUT = "day_out"
    private const val KEY_MONTH_IN = "month_in"
    private const val KEY_MONTH_OUT = "month_out"
    private const val KEY_DAY_COST = "day_cost"
    private const val KEY_MONTH_COST = "month_cost"
    private const val KEY_REQUESTS = "month_reqs"

    private fun dayKey(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    private fun monthKey(): String = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())

    /** Conservative public API estimates (USD per 1M tokens). */
    private fun ratesPerMillion(model: String): Pair<Double, Double> {
        val m = model.lowercase()
        return when {
            m.contains("lite") -> 0.10 to 0.40
            m.contains("pro") -> 1.25 to 10.00
            m.contains("flash") -> 0.30 to 2.50
            else -> 0.30 to 2.50
        }
    }

    @Synchronized
    fun record(context: Context, model: String, inputTokens: Int, outputTokens: Int) {
        if (inputTokens <= 0 && outputTokens <= 0) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = dayKey()
        val month = monthKey()

        val savedDay = prefs.getString(KEY_DAY, "")
        val savedMonth = prefs.getString(KEY_MONTH, "")

        val dayIn = if (savedDay == today) prefs.getLong(KEY_DAY_IN, 0L) else 0L
        val dayOut = if (savedDay == today) prefs.getLong(KEY_DAY_OUT, 0L) else 0L
        val dayCost = if (savedDay == today) prefs.getString(KEY_DAY_COST, "0")?.toDoubleOrNull() ?: 0.0 else 0.0

        val monthIn = if (savedMonth == month) prefs.getLong(KEY_MONTH_IN, 0L) else 0L
        val monthOut = if (savedMonth == month) prefs.getLong(KEY_MONTH_OUT, 0L) else 0L
        val monthCost = if (savedMonth == month) prefs.getString(KEY_MONTH_COST, "0")?.toDoubleOrNull() ?: 0.0 else 0.0
        val reqs = if (savedMonth == month) prefs.getInt(KEY_REQUESTS, 0) else 0

        val (inRate, outRate) = ratesPerMillion(model)
        val addCost = (inputTokens / 1_000_000.0) * inRate + (outputTokens / 1_000_000.0) * outRate

        prefs.edit()
            .putString(KEY_DAY, today)
            .putString(KEY_MONTH, month)
            .putLong(KEY_DAY_IN, dayIn + inputTokens)
            .putLong(KEY_DAY_OUT, dayOut + outputTokens)
            .putString(KEY_DAY_COST, (dayCost + addCost).toString())
            .putLong(KEY_MONTH_IN, monthIn + inputTokens)
            .putLong(KEY_MONTH_OUT, monthOut + outputTokens)
            .putString(KEY_MONTH_COST, (monthCost + addCost).toString())
            .putInt(KEY_REQUESTS, reqs + 1)
            .apply()
    }

    @Synchronized
    fun formatSummary(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = dayKey()
        val month = monthKey()
        val dTok = if (prefs.getString(KEY_DAY, "") == today) {
            prefs.getLong(KEY_DAY_IN, 0L) + prefs.getLong(KEY_DAY_OUT, 0L)
        } else 0L
        val dCost = if (prefs.getString(KEY_DAY, "") == today) {
            prefs.getString(KEY_DAY_COST, "0")?.toDoubleOrNull() ?: 0.0
        } else 0.0
        val mTok = if (prefs.getString(KEY_MONTH, "") == month) {
            prefs.getLong(KEY_MONTH_IN, 0L) + prefs.getLong(KEY_MONTH_OUT, 0L)
        } else 0L
        val mCost = if (prefs.getString(KEY_MONTH, "") == month) {
            prefs.getString(KEY_MONTH_COST, "0")?.toDoubleOrNull() ?: 0.0
        } else 0.0
        val reqs = if (prefs.getString(KEY_MONTH, "") == month) prefs.getInt(KEY_REQUESTS, 0) else 0
        val remain = (10.0 - mCost).coerceAtLeast(0.0)
        return String.format(
            Locale.US,
            "Today: %,d tok (~$%.4f) | Month: %,d tok / %d reqs (~$%.4f used, ~$%.2f left of $10)",
            dTok, dCost, mTok, reqs, mCost, remain
        )
    }

    @Synchronized
    fun reset(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
