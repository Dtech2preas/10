package com.jonas.x24.agent

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * #12 WorkManager Daily Scheduler (inspired by webview-apps DailyReminderWorker).
 * Survives Xiaomi HyperOS background process kills reliably:
 *  - Runs deferred task queue checks
 *  - Checks standing webpage watchers
 *  - Triggers weekly timestamped Brain backup (#15)
 *  - Refreshes weather cache
 */
class DailySchedulerWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val ctx = applicationContext
            DiagnosticLog.init(ctx)
            DiagnosticLog.log("WORK", "DailySchedulerWorker tick")

            // #14 Apply battery/thermal throttle safely
            BatteryThrottle.maybeApplyThrottle(ctx)

            // #15 Weekly scheduled brain backup (keeps last 5)
            val mem = LocalMemoryStore(ctx)
            val appMem = AppMemoryStore(ctx)
            BrainBackupManager.maybeWeeklyBackup(ctx, mem, appMem)

            // Refresh weather cache if stale
            if (CalendarWeatherHelper.shouldRefreshWeather(ctx)) {
                CalendarWeatherHelper.fetchWeather(ctx)
            }

            // Check standing webpage watchers (respects BatteryThrottle interval)
            WebAgentEngine.maybeCheckWatches(ctx)?.let { msg ->
                JarvisSession.ensureInit(ctx)
                JarvisSession.postLocalAssistantMessage(msg, speakIfEnabled = mem.loadConfig().voiceOut)
            }

            // #27 Wi-Fi context auto mode check
            WifiModeWatcher.maybeApply(ctx)

            Result.success()
        } catch (e: Exception) {
            DiagnosticLog.err("WORK", "DailySchedulerWorker failed", e)
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_NAME = "jarvis_daily_scheduler"

        fun schedule(context: Context) {
            try {
                val req = PeriodicWorkRequestBuilder<DailySchedulerWorker>(30, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    UNIQUE_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    req
                )
            } catch (e: Exception) {
                DiagnosticLog.err("WORK", "Could not enqueue DailySchedulerWorker", e)
            }
        }
    }
}
