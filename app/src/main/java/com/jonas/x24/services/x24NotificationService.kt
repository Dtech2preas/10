package com.jonas.x24.services

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

data class NotificationEntry(
    val index: Int,
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val canReply: Boolean,
    val replyAction: Notification.Action?
)

/**
 * User-enabled NotificationListenerService so Jarvis can read and (with confirmation)
 * reply to notifications on demand.
 */
class x24NotificationService : NotificationListenerService() {

    companion object {
        val recentNotifications = CopyOnWriteArrayList<String>()
        @Volatile
        var instance: x24NotificationService? = null

        @Volatile
        var onMessageToReadAloud: ((sender: String, preview: String) -> Unit)? = null

        @Volatile
        private var lastSpokenAtMs: Long = 0L
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.d("JarvisNotify", "Notification listener connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        instance = null
    }

    fun getActiveEntries(ignoredCsv: String = ""): List<NotificationEntry> {
        val ignoredSet = ignoredCsv
            .split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        val entries = mutableListOf<NotificationEntry>()
        try {
            val active = activeNotifications ?: return entries
            var idx = 1
            for (sbn in active) {
                val pkg = sbn.packageName
                if (sbn.isOngoing || pkg == "android" || pkg == "com.android.systemui" || pkg == packageName) {
                    continue
                }
                if (ignoredSet.any { pkg.lowercase().contains(it) }) {
                    continue
                }
                val extras = sbn.notification.extras
                val title = extras.getString(Notification.EXTRA_TITLE)?.trim().orEmpty()
                val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                if (title.isEmpty() && text.isEmpty()) continue

                val replyAction = sbn.notification.actions?.firstOrNull { action ->
                    !action.remoteInputs.isNullOrEmpty()
                }

                entries.add(
                    NotificationEntry(
                        index = idx++,
                        key = sbn.key,
                        packageName = pkg,
                        title = title.ifEmpty { pkg },
                        text = text,
                        canReply = replyAction != null,
                        replyAction = replyAction
                    )
                )
            }
        } catch (e: Exception) {
            Log.e("JarvisNotify", "Error reading active notifications", e)
        }
        return entries
    }

    fun replyToNotification(index: Int, message: String): Pair<Boolean, String> {
        val entry = getActiveEntries().firstOrNull { it.index == index }
            ?: return false to "Notification #$index not found."
        val action = entry.replyAction
            ?: return false to "Notification #$index (${entry.title}) does not support direct reply."
        val remoteInputs = action.remoteInputs
            ?: return false to "Notification #$index has no RemoteInput."

        return try {
            val intent = Intent()
            val bundle = Bundle()
            for (ri in remoteInputs) {
                bundle.putCharSequence(ri.resultKey, message)
            }
            RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
            action.actionIntent.send(this, 0, intent)
            true to "Replied to ${entry.title}."
        } catch (e: Exception) {
            false to "Failed to send reply: ${e.message}"
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null || sbn.packageName == packageName) return
        val notif = sbn.notification
        val extras = notif.extras
        val title = extras.getString(Notification.EXTRA_TITLE)?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        // Escalating Alarm Guardian hook (runs even for ongoing alarm notifications!)
        try {
            val isAlarmCat = notif.category == Notification.CATEGORY_ALARM
            val pkgLow = sbn.packageName.lowercase()
            val tLow = "$title $text".lowercase()
            val looksAlarm = isAlarmCat ||
                ((pkgLow.contains("clock") || pkgLow.contains("alarm") || pkgLow.contains("deskclock")) &&
                    (tLow.contains("alarm") || tLow.contains("snooze") || tLow.contains("dismiss")))
            if (looksAlarm) {
                com.jonas.x24.agent.AlarmGuardian.onAlarmPosted(this, sbn.key, title.ifBlank { "Alarm" })
            }
        } catch (_: Exception) {
        }

        if (sbn.isOngoing) return
        if (title.isNotEmpty() || text.isNotEmpty()) {
            val formatted = "$title: $text".take(200)
            recentNotifications.remove(formatted)
            recentNotifications.add(0, formatted)
            while (recentNotifications.size > 15) {
                recentNotifications.removeAt(recentNotifications.lastIndex)
            }

            // Smart Notification Triage: read aloud ONLY if enabled + (headphones ON or screen locked)
            try {
                val cfg = com.jonas.x24.agent.LocalMemoryStore(this).loadConfig()
                if (cfg.readNotifsAloud && cfg.voiceOut) {
                    val ignored = cfg.ignoredNotifPackages.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                    val pkg = sbn.packageName.lowercase()
                    val now = System.currentTimeMillis()
                    if (ignored.none { pkg.contains(it) } && pkg != "android" && pkg != "com.android.systemui" && (now - lastSpokenAtMs) > 12_000L) {
                        val km = getSystemService(android.app.KeyguardManager::class.java)
                        val am = getSystemService(android.media.AudioManager::class.java)
                        val isLocked = km?.isKeyguardLocked == true
                        val hasHeadphones = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                            am?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)?.any {
                                it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                                    it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                                    it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                                    it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET ||
                                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                            } == true
                        } else {
                            @Suppress("DEPRECATION")
                            am?.isWiredHeadsetOn == true || am?.isBluetoothA2dpOn == true
                        }
                        if (isLocked || hasHeadphones) {
                            lastSpokenAtMs = now
                            onMessageToReadAloud?.invoke(title.ifEmpty { sbn.packageName }, text.take(120))
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (sbn != null) {
            try {
                com.jonas.x24.agent.AlarmGuardian.onAlarmRemoved(sbn.key)
            } catch (_: Exception) {
            }
        }
    }
}
