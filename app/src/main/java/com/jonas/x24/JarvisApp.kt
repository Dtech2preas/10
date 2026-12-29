package com.jonas.x24

import android.app.Application
import com.jonas.x24.agent.DailySchedulerWorker
import com.jonas.x24.agent.DiagnosticLog

class JarvisApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.init(this)
        DailySchedulerWorker.schedule(this)

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                DiagnosticLog.err("CRASH", "Uncaught on thread ${thread.name}", throwable)
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
