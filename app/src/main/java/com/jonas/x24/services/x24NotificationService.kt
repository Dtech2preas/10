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
        if (sbn == null || sbn.isOngoing || sbn.packageName == packageName) return
        val extras = sbn.notification.extras
        val title = extras.getString(Notification.EXTRA_TITLE)?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (title.isNotEmpty() || text.isNotEmpty()) {
            val formatted = "$title: $text".take(200)
            recentNotifications.remove(formatted)
            recentNotifications.add(0, formatted)
            while (recentNotifications.size > 15) {
                recentNotifications.removeAt(recentNotifications.lastIndex)
            }
        }
    }
}
