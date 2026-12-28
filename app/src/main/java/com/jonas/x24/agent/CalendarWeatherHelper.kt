package com.jonas.x24.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class CalEvent(
    val id: Long,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val allDay: Boolean
)

/**
 * Calendar & Schedule Awareness + zero-key Open-Meteo Weather.
 * Uses Android's existing READ_CALENDAR and ACCESS_COARSE_LOCATION permissions.
 */
object CalendarWeatherHelper {

    private const val PREFS = "jarvis_cal_weather_prefs"
    private const val KEY_WEATHER_SHORT = "weather_short"
    private const val KEY_WEATHER_FULL = "weather_full"
    private const val KEY_WEATHER_TS = "weather_ts"
    private const val KEY_ALERTED_EVENTS = "alerted_events"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // --- Calendar ---

    fun hasCalendarPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun readEventsForDay(context: Context, dayOffset: Int = 0): List<CalEvent> {
        if (!hasCalendarPermission(context)) return emptyList()
        val cal = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, dayOffset)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val startMs = cal.timeInMillis
        val endMs = startMs + 24 * 3600_000L
        val out = mutableListOf<CalEvent>()
        try {
            val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
            android.content.ContentUris.appendId(builder, startMs)
            android.content.ContentUris.appendId(builder, endMs)
            val projection = arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY
            )
            context.contentResolver.query(
                builder.build(),
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val title = c.getString(1)?.trim().orEmpty()
                    if (title.isEmpty()) continue
                    out.add(
                        CalEvent(
                            id = c.getLong(0),
                            title = title,
                            startMs = c.getLong(2),
                            endMs = c.getLong(3),
                            allDay = c.getInt(4) == 1
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun formatScheduleSummary(context: Context, tomorrow: Boolean = false): String {
        if (!hasCalendarPermission(context)) {
            return "Grant Calendar permission in Jarvis Permissions so I can check your schedule."
        }
        val events = readEventsForDay(context, if (tomorrow) 1 else 0)
        val label = if (tomorrow) "tomorrow" else "today"
        if (events.isEmpty()) return "Your schedule is clear $label."
        val tf = SimpleDateFormat("h:mm a", Locale.getDefault())
        val items = events.take(6).joinToString("; ") { e ->
            if (e.allDay) "${e.title} (all day)" else "${e.title} at ${tf.format(Date(e.startMs))}"
        }
        val more = if (events.size > 6) " (+${events.size - 6} more)" else ""
        return "Schedule for $label: $items$more."
    }

    /**
     * Checks for an upcoming event starting in 8-12 minutes (fires once per event).
     */
    fun checkUpcomingEventAlert(context: Context): String? {
        if (!hasCalendarPermission(context)) return null
        val now = System.currentTimeMillis()
        val p = prefs(context)
        val alerted = p.getStringSet(KEY_ALERTED_EVENTS, emptySet()).orEmpty().toMutableSet()
        val events = readEventsForDay(context, 0)
        val match = events.firstOrNull { e ->
            !e.allDay && (e.startMs - now) in (7 * 60_000L)..(12 * 60_000L) && !alerted.contains("${e.id}_${e.startMs}")
        } ?: return null
        alerted.add("${match.id}_${match.startMs}")
        // Keep set bounded
        while (alerted.size > 40) alerted.remove(alerted.first())
        p.edit().putStringSet(KEY_ALERTED_EVENTS, alerted).apply()
        val mins = ((match.startMs - now) / 60_000L).coerceAtLeast(1L)
        return "Heads up — \"${match.title}\" starts in about $mins minutes."
    }

    // --- Weather (zero-key Open-Meteo API) ---

    fun getCachedWeatherShort(context: Context): String {
        val p = prefs(context)
        val ts = p.getLong(KEY_WEATHER_TS, 0L)
        if ((System.currentTimeMillis() - ts) > 3 * 3600_000L) return ""
        return p.getString(KEY_WEATHER_SHORT, "").orEmpty()
    }

    suspend fun getWeatherFull(context: Context, forceRefresh: Boolean = false): String {
        val p = prefs(context)
        val ts = p.getLong(KEY_WEATHER_TS, 0L)
        val cached = p.getString(KEY_WEATHER_FULL, "").orEmpty()
        if (!forceRefresh && cached.isNotBlank() && (System.currentTimeMillis() - ts) < 30 * 60_000L) {
            return cached
        }
        return fetchWeather(context) ?: cached.ifBlank {
            "Couldn't fetch weather right now — make sure Location permission and internet are enabled."
        }
    }

    fun shouldRefreshWeather(context: Context): Boolean {
        val ts = prefs(context).getLong(KEY_WEATHER_TS, 0L)
        return (System.currentTimeMillis() - ts) > 30 * 60_000L
    }

    suspend fun fetchWeather(context: Context): String? = withContext(Dispatchers.IO) {
        val loc = getLastKnownLocation(context) ?: return@withContext null
        try {
            val url = Uri.parse("https://api.open-meteo.com/v1/forecast").buildUpon()
                .appendQueryParameter("latitude", String.format(Locale.US, "%.4f", loc.latitude))
                .appendQueryParameter("longitude", String.format(Locale.US, "%.4f", loc.longitude))
                .appendQueryParameter("current", "temperature_2m,apparent_temperature,weather_code,wind_speed_10m")
                .appendQueryParameter("daily", "temperature_2m_max,temperature_2m_min,precipitation_probability_max")
                .appendQueryParameter("forecast_days", "1")
                .appendQueryParameter("timezone", "auto")
                .build()
                .toString()
            val req = Request.Builder().url(url).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body?.string().orEmpty()
                val obj = JsonParser.parseString(body).asJsonObject
                val cur = obj.getAsJsonObject("current")
                val daily = obj.getAsJsonObject("daily")
                val temp = cur.get("temperature_2m").asDouble
                val feels = cur.get("apparent_temperature").asDouble
                val code = cur.get("weather_code").asInt
                val hi = daily.getAsJsonArray("temperature_2m_max").get(0).asDouble
                val lo = daily.getAsJsonArray("temperature_2m_min").get(0).asDouble
                val rainPct = daily.getAsJsonArray("precipitation_probability_max").get(0).asInt
                val cond = wmoCodeLabel(code)

                val rainNote = when {
                    rainPct >= 60 -> " Likely rain ($rainPct%) — take an umbrella."
                    rainPct >= 30 -> " $rainPct% chance of rain."
                    else -> ""
                }
                val shortStr = String.format(Locale.US, "%.0f°C, %s%s", temp, cond, if (rainPct >= 40) " ($rainPct% rain)" else "")
                val fullStr = String.format(
                    Locale.US,
                    "Currently %.0f°C (feels %.0f°C), %s. High %.0f°, low %.0f°.%s",
                    temp, feels, cond, hi, lo, rainNote
                )
                prefs(context).edit()
                    .putString(KEY_WEATHER_SHORT, shortStr)
                    .putString(KEY_WEATHER_FULL, fullStr)
                    .putLong(KEY_WEATHER_TS, System.currentTimeMillis())
                    .apply()
                fullStr
            }
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun getLastKnownLocation(context: Context): Location? {
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasCoarse && !hasFine) return null
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            providers.mapNotNull { p ->
                try { lm.getLastKnownLocation(p) } catch (_: Exception) { null }
            }.maxByOrNull { it.time }
        } catch (_: Exception) {
            null
        }
    }

    private fun wmoCodeLabel(code: Int): String = when (code) {
        0 -> "clear skies"
        1, 2 -> "partly cloudy"
        3 -> "overcast"
        45, 48 -> "foggy"
        51, 53, 55, 56, 57 -> "drizzle"
        61, 63, 65, 66, 67 -> "rain"
        71, 73, 75, 77 -> "snow"
        80, 81, 82 -> "rain showers"
        85, 86 -> "snow showers"
        95, 96, 99 -> "thunderstorms"
        else -> "mixed skies"
    }
}
