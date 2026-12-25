package com.jonas.x24.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.jonas.x24.MainActivity
import com.jonas.x24.R

class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        val message = intent.getStringExtra(EXTRA_MESSAGE) ?: "Reminder!"

        ReminderScheduler.removeFired(context, id)
        DiagnosticLog.log("MEM", "Reminder fired [$id]: $message")

        val nm = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Jarvis Reminders", NotificationManager.IMPORTANCE_HIGH)
            )
        }

        val openPi = PendingIntent.getActivity(
            context, id.hashCode(),
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud)
            .setContentTitle("Jarvis Reminder")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()

        nm?.notify(id.hashCode(), notif)

        try {
            JarvisSession.ensureInit(context)
            JarvisSession.postLocalAssistantMessage("Reminder: $message", speakIfEnabled = true)
        } catch (_: Exception) {
        }
    }

    companion object {
        const val CHANNEL_ID = "jarvis_reminders"
        const val EXTRA_ID = "reminder_id"
        const val EXTRA_MESSAGE = "reminder_msg"
    }
}
