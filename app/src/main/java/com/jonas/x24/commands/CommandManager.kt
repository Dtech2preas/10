package com.jonas.x24.commands

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.SearchManager
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Geocoder
import android.location.LocationManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import android.telephony.SmsManager
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Safe, transparent Android hardware & app controller used by ToolRegistry.
 */
class CommandManager(private val context: Context) {

    @Volatile private var cachedApps: List<Pair<String, String>> = emptyList()
    @Volatile private var appsCachedAt: Long = 0L

    private fun getLaunchableApps(): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        if (cachedApps.isNotEmpty() && (now - appsCachedAt) < 5 * 60 * 1000L) {
            return cachedApps
        }
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
        cachedApps = apps
        appsCachedAt = now
        return apps
    }

    fun getDeviceStatusSummary(): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.isCharging ?: false
        val time = SimpleDateFormat("h:mm a, EEE MMM d yyyy", Locale.getDefault()).format(Date())
        return "Time: $time | Battery: $battery%${if (charging) " (charging)" else ""} | Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"
    }

    fun setFlashlight(enable: Boolean): Pair<Boolean, String> {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val torchId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false to "No flashlight hardware found."
            cm.setTorchMode(torchId, enable)
            true to "Flashlight turned ${if (enable) "ON" else "OFF"}."
        } catch (e: Exception) {
            false to "Flashlight error: ${e.message}"
        }
    }

    fun setVolume(action: String, percent: Int? = null): Pair<Boolean, String> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (percent != null && percent in 0..100) {
            val target = ((percent / 100f) * max).toInt().coerceIn(0, max)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            return true to "Media volume set to $percent%."
        }
        return when (action.uppercase()) {
            "UP" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                true to "Volume increased."
            }
            "DOWN" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                true to "Volume decreased."
            }
            "MAX" -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                true to "Volume set to max."
            }
            "MUTE" -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                true to "Media muted."
            }
            else -> false to "Unknown volume action: $action"
        }
    }

    fun setBrightness(action: String, percent: Int? = null): Pair<Boolean, String> {
        if (!Settings.System.canWrite(context)) {
            openSettings("write_settings")
            return false to "Grant 'Modify system settings' in the screen that just opened."
        }
        val resolver = context.contentResolver
        val current = try {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (_: Exception) {
            128
        }
        val target = when {
            percent != null && percent in 0..100 -> ((percent / 100f) * 255).toInt()
            action.equals("UP", true) -> (current + 50).coerceAtMost(255)
            action.equals("DOWN", true) -> (current - 50).coerceAtLeast(10)
            action.equals("MAX", true) -> 255
            action.equals("MIN", true) -> 15
            else -> return false to "Unknown brightness action: $action"
        }
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, target.coerceIn(1, 255))
        val pct = ((target / 255f) * 100).toInt()
        return true to "Brightness set to ~$pct%."
    }

    fun toggleDnd(enable: Boolean): Pair<Boolean, String> {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            openSettings("dnd")
            return false to "Grant Do Not Disturb access in Settings first."
        }
        nm.setInterruptionFilter(
            if (enable) NotificationManager.INTERRUPTION_FILTER_NONE
            else NotificationManager.INTERRUPTION_FILTER_ALL
        )
        return true to "Do Not Disturb turned ${if (enable) "ON" else "OFF"}."
    }

    fun toggleAutoRotate(enable: Boolean): Pair<Boolean, String> {
        if (!Settings.System.canWrite(context)) {
            openSettings("write_settings")
            return false to "Grant 'Modify system settings' first."
        }
        Settings.System.putInt(
            context.contentResolver,
            Settings.System.ACCELEROMETER_ROTATION,
            if (enable) 1 else 0
        )
        return true to "Auto-rotate turned ${if (enable) "ON" else "OFF"}."
    }

    @Suppress("DEPRECATION")
    fun openSettings(panel: String): Pair<Boolean, String> {
        val intent = when (panel.lowercase()) {
            "wifi", "wi-fi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            } else Intent(Settings.ACTION_WIFI_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "mobile_data", "data" -> Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "notifications", "notification_listener" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "dnd" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
            "apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
            "battery" -> Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            else -> Intent(Settings.ACTION_SETTINGS)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true to "Opened $panel settings."
        } catch (e: Exception) {
            false to "Could not open $panel settings: ${e.message}"
        }
    }

    fun listLaunchableApps(): String {
        val apps = getLaunchableApps()
        return if (apps.isEmpty()) "No launchable apps found."
        else apps.take(80).joinToString("\n") { (label, pkg) -> "$label ($pkg)" }
    }

    fun launchApp(appName: String): Pair<Boolean, String> {
        val query = appName.trim()
        if (query.isEmpty()) return false to "Empty app name."
        val pm = context.packageManager
        val candidates = getLaunchableApps()

        val exact = candidates.firstOrNull {
            it.first.equals(query, ignoreCase = true) || it.second.equals(query, ignoreCase = true)
        }
        val match = exact ?: candidates
            .map { it to scoreMatch(it.first, it.second, query) }
            .filter { it.second >= 0.45 }
            .maxByOrNull { it.second }
            ?.first

        if (match == null) return false to "No installed app matched \"$query\"."
        val launchIntent = pm.getLaunchIntentForPackage(match.second)
            ?: return false to "Found ${match.first} (${match.second}) but it has no launch intent."
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
        return true to "Opened ${match.first} (${match.second})."
    }

    private fun scoreMatch(label: String, pkg: String, query: String): Double {
        val l = label.lowercase()
        val p = pkg.lowercase()
        val q = query.lowercase()
        return when {
            l == q || p == q -> 1.0
            l.startsWith(q) -> 0.92
            l.contains(q) -> 0.85
            p.contains(q) -> 0.72
            else -> {
                val qTokens = q.split(" ").filter { it.isNotBlank() }
                val hits = qTokens.count { l.contains(it) || p.contains(it) }
                if (qTokens.isEmpty()) 0.0 else (hits.toDouble() / qTokens.size) * 0.6
            }
        }
    }

    fun openUrl(url: String): Pair<Boolean, String> {
        val finalUrl = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(finalUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true to "Opened $finalUrl"
        } catch (e: Exception) {
            false to "Could not open URL: ${e.message}"
        }
    }

    fun searchApp(appName: String, query: String): Pair<Boolean, String> {
        return try {
            val intent = when (appName.lowercase()) {
                "youtube" -> Intent(Intent.ACTION_SEARCH).apply {
                    setPackage("com.google.android.youtube")
                    putExtra("query", query)
                }
                "maps", "google maps" -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(query)}"))
                "play", "play store" -> Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=${Uri.encode(query)}"))
                "web", "google", "browser" -> Intent(Intent.ACTION_WEB_SEARCH).apply {
                    putExtra(SearchManager.QUERY, query)
                }
                else -> {
                    val launched = launchApp(appName)
                    return if (launched.first) true to "${launched.second} Ready to search for \"$query\"."
                    else launched
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true to "Searched \"$query\" in $appName."
        } catch (e: Exception) {
            false to "Search in $appName failed: ${e.message}"
        }
    }

    fun mediaControl(action: String): Pair<Boolean, String> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val key = when (action.uppercase()) {
            "PLAY", "PAUSE", "PLAY_PAUSE" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "NEXT" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "PREVIOUS", "PREV" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "STOP" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return false to "Unknown media action: $action"
        }
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, key, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, key, 0))
        return true to "Sent media command: $action"
    }

    fun setAlarm(hour: Int, minute: Int, message: String = "Jarvis alarm"): Pair<Boolean, String> {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, message)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true to String.format(Locale.US, "Alarm set for %02d:%02d.", hour, minute)
        } catch (e: Exception) {
            false to "Could not set alarm: ${e.message}"
        }
    }

    fun setTimer(seconds: Int, message: String = "Jarvis timer"): Pair<Boolean, String> {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
            putExtra(AlarmClock.EXTRA_MESSAGE, message)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true to "Timer set for ${seconds}s."
        } catch (e: Exception) {
            false to "Could not set timer: ${e.message}"
        }
    }

    fun createCalendarEvent(title: String, description: String = ""): Pair<Boolean, String> {
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            if (description.isNotBlank()) putExtra(CalendarContract.Events.DESCRIPTION, description)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true to "Opened calendar to create \"$title\"."
        } catch (e: Exception) {
            false to "No calendar app available: ${e.message}"
        }
    }

    fun openCamera(): Pair<Boolean, String> {
        return try {
            val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true to "Opened camera."
        } catch (e: Exception) {
            false to "Could not open camera: ${e.message}"
        }
    }

    fun clipboardGet(): Pair<Boolean, String> {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        return true to if (text.isEmpty()) "(clipboard is empty)" else text.take(2000)
    }

    fun clipboardSet(text: String): Pair<Boolean, String> {
        com.jonas.x24.agent.CompanionEngine.markOwnClipboardWrite(text)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Jarvis", text))
        return true to "Copied ${text.length} characters to clipboard."
    }

    fun makeCall(number: String): Pair<Boolean, String> {
        val clean = number.trim()
        if (clean.isEmpty()) return false to "Phone number is empty."
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val intent = Intent(if (hasPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL).apply {
            data = Uri.parse("tel:${Uri.encode(clean)}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true to if (hasPerm) "Calling $clean." else "Opened dialer with $clean (grant Phone permission for direct calls)."
        } catch (e: Exception) {
            false to "Could not call $clean: ${e.message}"
        }
    }

    @Suppress("DEPRECATION")
    fun sendSms(number: String, message: String): Pair<Boolean, String> {
        val clean = number.trim()
        if (clean.isEmpty() || message.isBlank()) return false to "Number or message is empty."
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        return try {
            if (hasPerm) {
                val sms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(SmsManager::class.java)
                } else SmsManager.getDefault()
                val parts = sms.divideMessage(message)
                sms.sendMultipartTextMessage(clean, null, parts, null, null)
                true to "SMS sent to $clean."
            } else {
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(clean)}")).apply {
                    putExtra("sms_body", message)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true to "Opened SMS compose screen for $clean (grant SMS permission for direct send)."
            }
        } catch (e: Exception) {
            false to "SMS failed: ${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    fun getLocation(): Pair<Boolean, String> {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return false to "Location permission not granted."
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val loc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            ?: return false to "No recent location fix available."
        return try {
            @Suppress("DEPRECATION")
            val addrs = Geocoder(context, Locale.getDefault()).getFromLocation(loc.latitude, loc.longitude, 1)
            val area = addrs?.firstOrNull()?.let { "${it.locality ?: ""} ${it.adminArea ?: ""}".trim() }
            if (!area.isNullOrBlank()) true to "Location: $area (${loc.latitude}, ${loc.longitude})"
            else true to "Coordinates: ${loc.latitude}, ${loc.longitude}"
        } catch (_: Exception) {
            true to "Coordinates: ${loc.latitude}, ${loc.longitude}"
        }
    }

    fun isBluetoothEnabled(): Boolean {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bm?.adapter?.isEnabled ?: false
    }

    fun isWifiEnabled(): Boolean {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return try { wm?.isWifiEnabled ?: false } catch (_: Exception) { false }
    }
}
