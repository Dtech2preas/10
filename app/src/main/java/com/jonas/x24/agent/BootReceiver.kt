package com.jonas.x24.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * #13 Reboot-safe BroadcastReceiver.
 * Re-registers all saved AlarmManager reminders and restarts WorkManager scheduling
 * after phone reboot or APK update.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            DiagnosticLog.init(context)
            val restored = ReminderScheduler.rescheduleAll(context)
            DailySchedulerWorker.schedule(context)
            DiagnosticLog.log("BOOT", "Handled $action: re-armed $restored reminder(s) & WorkManager scheduler")
        }
    }
}
