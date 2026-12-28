package com.jonas.x24.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jonas.x24.commands.CommandManager
import com.jonas.x24.services.x24AccessibilityService
import com.jonas.x24.services.x24NotificationService

data class MissedCallRecord(
    val number: String,
    val displayName: String,
    val timestampMs: Long
)

/**
 * Native Android 15 Call Assistant (zero root).
 * Detects incoming calls, announces caller aloud (VIP-aware), answers/declines via voice,
 * sends busy SMS replies, and tracks the last missed caller for instant callbacks.
 * Note: Android sandboxes live cellular uplink audio, so synthetic voice cannot be injected
 * directly into GSM call audio without VoIP forwarding.
 */
object CallAssistant {

    private const val PREFS = "jarvis_call_prefs"
    private const val KEY_MISSED = "missed_calls_json"
    private val gson = Gson()
    private val autoRepliedAt = mutableMapOf<String, Long>()

    @Volatile var isRinging: Boolean = false
        private set
    @Volatile var isInCall: Boolean = false
        private set
    @Volatile var currentNumber: String = ""
        private set
    @Volatile var currentName: String = ""
        private set
    @Volatile var lastMissedNumber: String = ""
        private set
    @Volatile var lastMissedName: String = ""
        private set

    fun onCallStateChanged(context: Context, state: String, incomingNumber: String?) {
        val cleanNum = incomingNumber?.trim().orEmpty()
        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                isRinging = true
                isInCall = false
                if (cleanNum.isNotEmpty()) currentNumber = cleanNum
                currentName = resolveCallerName(context, currentNumber)
                val display = currentName.ifBlank { formatReadableNumber(currentNumber) }.ifBlank { "unknown caller" }
                DiagnosticLog.log("CALL", "Incoming call from '$display' ($currentNumber)")

                val cfg = LocalMemoryStore(context).loadConfig()
                val isVip = isVipCaller(context, currentName, currentNumber)
                // Focus Mode auto-text rule (non-VIP callers only, 60m cooldown per caller)
                if (!isVip && FocusManager.isActive(context) && FocusManager.isAutoTextEnabled(context) && currentNumber.isNotBlank()) {
                    val now = System.currentTimeMillis()
                    val lastSent = autoRepliedAt[currentNumber] ?: 0L
                    if ((now - lastSent) > 60 * 60_000L) {
                        autoRepliedAt[currentNumber] = now
                        sendSmsSafe(context, currentNumber, "In focus mode right now — I'll call you back shortly.")
                        DiagnosticLog.log("CALL", "Focus auto-text sent to $display")
                    }
                }
                if (cfg.callAnnounceEnabled) {
                    val dndOn = try {
                        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                        nm.currentInterruptionFilter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL
                    } catch (_: Exception) { false }
                    if (!dndOn || isVip) {
                        val prefix = if (isVip) "VIP incoming call" else "Incoming call"
                        try {
                            JarvisSession.ensureInit(context)
                            JarvisSession.onSpeak("$prefix from $display. Say answer, decline, or decline and text.", false)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                isRinging = false
                isInCall = true
                DiagnosticLog.log("CALL", "Call answered / active")
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                if (isRinging && (currentNumber.isNotEmpty() || currentName.isNotEmpty())) {
                    lastMissedNumber = currentNumber
                    lastMissedName = currentName
                    recordMissedCall(context, currentNumber, currentName.ifBlank { formatReadableNumber(currentNumber) }.ifBlank { "Unknown caller" })
                    DiagnosticLog.log("CALL", "Missed call saved: $lastMissedName ($lastMissedNumber)")
                }
                isRinging = false
                isInCall = false
                currentNumber = ""
                currentName = ""
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun answerCall(context: Context): Pair<Boolean, String> {
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        if (hasPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                tm.acceptRingingCall()
                return true to "Answered."
            } catch (e: Exception) {
                DiagnosticLog.err("CALL", "Telecom acceptRingingCall failed", e)
            }
        }
        // Accessibility fallback: tap Answer/Accept button if visible
        val access = x24AccessibilityService.instance
        if (access != null) {
            for (lbl in listOf("Answer", "Accept", "Pick up")) {
                if (access.clickNodeByTextAnyWindow(lbl)) return true to "Answered."
            }
        }
        return false to "Couldn't answer automatically — grant 'Phone calls' permission in Permissions."
    }

    @SuppressLint("MissingPermission")
    fun declineCall(context: Context, smsReply: String = ""): Pair<Boolean, String> {
        val numToText = currentNumber.ifBlank { lastMissedNumber }
        var ended = false
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        if (hasPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                ended = tm.endCall()
            } catch (e: Exception) {
                DiagnosticLog.err("CALL", "Telecom endCall failed", e)
            }
        }
        if (!ended) {
            val access = x24AccessibilityService.instance
            if (access != null) {
                for (lbl in listOf("Decline", "Reject", "Hang up", "End")) {
                    if (access.clickNodeByTextAnyWindow(lbl)) { ended = true; break }
                }
            }
        }
        if (!ended) return false to "Couldn't decline automatically — grant 'Phone calls' permission in Permissions."

        if (smsReply.isNotBlank() && numToText.isNotBlank()) {
            return try {
                val mgr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    SmsManager.getDefault()
                }
                mgr?.sendTextMessage(numToText, null, smsReply, null, null)
                true to "Declined and texted: \"$smsReply\"."
            } catch (e: Exception) {
                true to "Declined call, but couldn't send SMS: ${e.message}."
            }
        }
        return true to "Call declined."
    }

    fun callBackLastMissed(context: Context, commands: CommandManager): Pair<Boolean, String> {
        if (lastMissedNumber.isBlank()) return false to "No missed call recorded yet."
        return commands.makeCall(lastMissedNumber)
    }

    private fun recordMissedCall(context: Context, number: String, displayName: String) {
        try {
            val list = loadMissedCalls(context).toMutableList()
            list.add(0, MissedCallRecord(number, displayName, System.currentTimeMillis()))
            while (list.size > 30) list.removeAt(list.lastIndex)
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_MISSED, gson.toJson(list)).apply()
        } catch (_: Exception) {
        }
    }

    fun loadMissedCalls(context: Context): List<MissedCallRecord> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MISSED, "[]") ?: "[]"
        return try {
            val type = object : TypeToken<List<MissedCallRecord>>() {}.type
            gson.fromJson(raw, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getMissedCallsSince(context: Context, sinceMs: Long): List<MissedCallRecord> =
        loadMissedCalls(context).filter { it.timestampMs >= sinceMs }

    fun formatMissedCallsToday(context: Context): String {
        val cal = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val list = getMissedCallsSince(context, cal.timeInMillis)
        if (list.isEmpty()) return "No missed calls today."
        val tf = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
        return "${list.size} missed call${if (list.size == 1) "" else "s"} today: " +
            list.take(5).joinToString("; ") { "${it.displayName} (${tf.format(java.util.Date(it.timestampMs))})" } + "."
    }

    @Suppress("DEPRECATION")
    private fun sendSmsSafe(context: Context, number: String, message: String) {
        try {
            val mgr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                SmsManager.getDefault()
            }
            mgr?.sendTextMessage(number, null, message, null, null)
        } catch (_: Exception) {
        }
    }

    fun isVipCaller(context: Context, name: String, number: String): Boolean {
        val brain = BrainStore.get(context)
        val vipFacts = brain.listFacts(50).filter {
            it.category.equals("vip", true) || it.tags.contains("vip", true)
        }
        val nLow = name.lowercase()
        val numClean = number.filter(Char::isDigit)
        return vipFacts.any { f ->
            val c = f.content.lowercase()
            (nLow.isNotEmpty() && c.contains(nLow)) || (numClean.length >= 6 && c.filter(Char::isDigit).contains(numClean.takeLast(6)))
        }
    }

    private fun resolveCallerName(context: Context, number: String): String {
        if (number.isNotBlank() &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
                context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) return c.getString(0).orEmpty()
                }
            } catch (_: Exception) {
            }
        }
        // Fallback: grab active dialer notification title if available
        try {
            val active = x24NotificationService.instance?.getActiveEntries("").orEmpty()
            val callNotif = active.firstOrNull {
                it.packageName.contains("dialer") || it.packageName.contains("incall") || it.packageName.contains("telecom")
            }
            if (callNotif != null && callNotif.title.isNotBlank() && !callNotif.title.contains(".")) {
                return callNotif.title
            }
        } catch (_: Exception) {
        }
        return ""
    }

    private fun formatReadableNumber(num: String): String =
        if (num.length >= 4) "ending in ${num.takeLast(4).toCharArray().joinToString(" ")}" else num
}

class CallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        CallAssistant.onCallStateChanged(context, state, number)
    }
}
