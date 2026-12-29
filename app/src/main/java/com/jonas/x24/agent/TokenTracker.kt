package com.jonas.x24.agent

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tracks daily and monthly token usage & estimated USD cost from Gemini's
 * usageMetadata (including cachedContentTokenCount and thoughtsTokenCount)
 * so the meter matches Google AI Studio billing closely.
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

    /** Real API pricing estimates (USD per 1M tokens): Triple(input, output, cachedInput). */
    private fun ratesPerMillion(model: String): Triple<Double, Double, Double> {
        val m = model.lowercase()
        return when {
            m.contains("gpt-6.2") || m.contains("sol") -> Triple(2.00, 10.00, 0.10)
            m.contains("gpt-5.4-mini") || m.contains("5.4-mini") -> Triple(0.75, 4.50, 0.075)
            m.contains("gpt-4.1-mini") -> Triple(0.40, 1.60, 0.10)
            m.contains("gpt-4.1") -> Triple(2.00, 8.00, 0.50)
            m.contains("gpt-4o-mini") -> Triple(0.15, 0.60, 0.075)
            m.contains("gpt-4o") -> Triple(2.50, 10.00, 1.25)
            m.contains("helium") || m.contains("hydrogen") -> Triple(1.50, 7.50, 0.075)
            m.contains("lite") && m.contains("3.5") -> Triple(0.30, 2.50, 0.03)
            m.contains("lite") && m.contains("3.1") -> Triple(0.25, 1.50, 0.025)
            m.contains("lite") -> Triple(0.10, 0.40, 0.01)
            m.contains("pro") -> Triple(1.25, 10.00, 0.31)
            m.contains("flash") -> Triple(0.30, 2.50, 0.075)
            else -> Triple(0.30, 2.50, 0.075)
        }
    }

    @Synchronized
    fun record(
        context: Context,
        model: String,
        promptTokens: Int,
        candidateTokens: Int,
        cachedTokens: Int = 0,
        thoughtTokens: Int = 0
    ): Double {
        if (promptTokens <= 0 && candidateTokens <= 0 && thoughtTokens <= 0) return 0.0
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

        val (inRate, outRate, cacheRate) = ratesPerMillion(model)
        val uncachedIn = (promptTokens - cachedTokens).coerceAtLeast(0)
        val billableOut = candidateTokens + thoughtTokens
        val addCost =
            (uncachedIn / 1_000_000.0) * inRate +
            (cachedTokens / 1_000_000.0) * cacheRate +
            (billableOut / 1_000_000.0) * outRate

        prefs.edit()
            .putString(KEY_DAY, today)
            .putString(KEY_MONTH, month)
            .putLong(KEY_DAY_IN, dayIn + promptTokens)
            .putLong(KEY_DAY_OUT, dayOut + billableOut)
            .putString(KEY_DAY_COST, (dayCost + addCost).toString())
            .putLong(KEY_MONTH_IN, monthIn + promptTokens)
            .putLong(KEY_MONTH_OUT, monthOut + billableOut)
            .putString(KEY_MONTH_COST, (monthCost + addCost).toString())
            .putInt(KEY_REQUESTS, reqs + 1)
            .apply()
        return addCost
    }

    @Synchronized
    fun formatSummary(context: Context, budgetUsd: Double = 10.0): String {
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
        val remain = (budgetUsd - mCost).coerceAtLeast(0.0)
        return String.format(
            Locale.US,
            "Today: %,d tok (~$%.4f) | Month: %,d tok / %d reqs (~$%.4f used, ~$%.2f left of $%.0f)",
            dTok, dCost, mTok, reqs, mCost, remain, budgetUsd
        )
    }

    @Synchronized
    fun getTodayCost(context: Context): Double {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (prefs.getString(KEY_DAY, "") == dayKey()) {
            prefs.getString(KEY_DAY_COST, "0")?.toDoubleOrNull() ?: 0.0
        } else 0.0
    }

    @Synchronized
    fun getMonthCost(context: Context): Double {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (prefs.getString(KEY_MONTH, "") == monthKey()) {
            prefs.getString(KEY_MONTH_COST, "0")?.toDoubleOrNull() ?: 0.0
        } else 0.0
    }

    @Synchronized
    fun reset(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
