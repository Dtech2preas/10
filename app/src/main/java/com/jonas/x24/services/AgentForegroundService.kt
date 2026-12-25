package com.jonas.x24.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.jonas.x24.MainActivity
import com.jonas.x24.R

/**
 * Transparent foreground service displayed whenever a user-initiated
 * Jarvis agent task is actively executing, with a one-tap Stop button.
 *
 * Calls startForeground() immediately inside onCreate() so rapid cancel/restart
 * sequences can never trigger ForegroundServiceDidNotStartInTimeException.
 */
class AgentForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        try {
            startForeground(NOTIFICATION_ID, buildNotification("Jarvis task active..."))
            isServiceForeground = true
        } catch (_: Exception) {
            isServiceForeground = false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_TASK) {
            onStopRequested?.invoke()
            isServiceForeground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val status = intent?.getStringExtra(EXTRA_STATUS) ?: "Working on your request..."
        try {
            startForeground(NOTIFICATION_ID, buildNotification(status))
            isServiceForeground = true
        } catch (_: Exception) {
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isServiceForeground = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_agent),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_agent_desc)
                setShowBadge(false)
            }
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, AgentForegroundService::class.java).apply {
            action = ACTION_STOP_TASK
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud)
            .setContentTitle("Jarvis Active")
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(R.drawable.ic_close, "Stop", stopPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "jarvis_active_task"
        const val NOTIFICATION_ID = 2401
        const val ACTION_START = "com.jonas.x24.AGENT_START"
        const val ACTION_UPDATE_STATUS = "com.jonas.x24.AGENT_UPDATE"
        const val ACTION_STOP_TASK = "com.jonas.x24.AGENT_STOP"
        const val EXTRA_STATUS = "status"

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        @Volatile
        private var isServiceForeground: Boolean = false

        fun startOrUpdate(context: Context, status: String) {
            try {
                // If already running foreground, update notification directly without racing startForegroundService()
                if (isServiceForeground) {
                    val nm = context.getSystemService(NotificationManager::class.java)
                    val openPending = PendingIntent.getActivity(
                        context, 0,
                        Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val stopPending = PendingIntent.getService(
                        context, 1,
                        Intent(context, AgentForegroundService::class.java).apply { action = ACTION_STOP_TASK },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_cloud)
                        .setContentTitle("Jarvis Active")
                        .setContentText(status)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setContentIntent(openPending)
                        .addAction(R.drawable.ic_close, "Stop", stopPending)
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .build()
                    nm?.notify(NOTIFICATION_ID, notif)
                    return
                }
                val intent = Intent(context, AgentForegroundService::class.java).apply {
                    action = ACTION_UPDATE_STATUS
                    putExtra(EXTRA_STATUS, status)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // App may be background-restricted on some OEM builds.
            }
        }

        fun stop(context: Context) {
            try {
                isServiceForeground = false
                context.stopService(Intent(context, AgentForegroundService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
