package com.jonas.x24.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.jonas.x24.MainActivity
import com.jonas.x24.R
import com.jonas.x24.agent.JarvisSession

/**
 * Compact dark home-screen widget displaying Jarvis status, last reply snippet,
 * and a one-tap Mic button.
 */
class JarvisWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, widgetIds: IntArray) {
        for (id in widgetIds) {
            updateOne(context, manager, id)
        }
    }

    companion object {
        const val EXTRA_AUTO_LISTEN = "extra_auto_listen"

        fun updateAll(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, JarvisWidgetProvider::class.java))
                for (id in ids) {
                    updateOne(context, manager, id)
                }
            } catch (_: Exception) {
            }
        }

        private fun updateOne(context: Context, manager: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_jarvis)
            val status = JarvisSession.currentStatus.ifBlank { "Ready" }
            val last = JarvisSession.lastAssistantReply.ifBlank { "Tap Mic to speak from home screen" }
            views.setTextViewText(R.id.tvWidgetTitle, "Jarvis · $status")
            views.setTextViewText(R.id.tvWidgetLast, last.take(90))

            val openIntent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val openPi = PendingIntent.getActivity(
                context, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, openPi)

            val micIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_AUTO_LISTEN, true)
            }
            val micPi = PendingIntent.getActivity(
                context, 1, micIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetMic, micPi)

            manager.updateAppWidget(widgetId, views)
        }
    }
}
