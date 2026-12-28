package com.jonas.x24.agent

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telephony.SmsManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Escalating Alarm Safety Net.
 * Detects ringing alarm notifications and steps up volume, vibration, and voice nudges
 * if you don't wake up and dismiss them. Optionally texts a trusted backup contact if
 * explicitly configured in Settings.
 */
object AlarmGuardian {

    private val handler = Handler(Looper.getMainLooper())
    private val activeAlarms = ConcurrentHashMap<String, Long>()
    private var stage = 0
    private var backupSmsSent = false
    private var currentTitle = "Alarm"
    private var appCtx: Context? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            val ctx = appCtx ?: return
            if (activeAlarms.isEmpty()) {
                resetState()
                return
            }
            val oldest = activeAlarms.values.minOrNull() ?: return
            val elapsedSecs = (System.currentTimeMillis() - oldest) / 1000L

            when {
                elapsedSecs >= 150L -> {
                    stage = 3
                    bumpVolumeAndVibrate(ctx, percent = 95, strong = true)
                    speakAlert(ctx, "Urgent wake-up! $currentTitle has been ringing for over two minutes. Say 'I'm up' to stop me.")
                    if (!backupSmsSent) {
                        backupSmsSent = true
                        maybeSendBackupSms(ctx, elapsedSecs)
                    }
                    handler.postDelayed(this, 35_000L)
                }
                elapsedSecs >= 90L && stage < 2 -> {
                    stage = 2
                    bumpVolumeAndVibrate(ctx, percent = 85, strong = true)
                    speakAlert(ctx, "Wake up! Your alarm is still ringing. Say 'I'm up' once you're awake.")
                    handler.postDelayed(this, 30_000L)
                }
                elapsedSecs >= 45L && stage < 1 -> {
                    stage = 1
                    vibrate(ctx, strong = false)
                    speakAlert(ctx, "Hey, your alarm is still going off — time to wake up!")
                    handler.postDelayed(this, 25_000L)
                }
                else -> {
                    handler.postDelayed(this, 10_000L)
                }
            }
        }
    }

    fun onAlarmPosted(context: Context, key: String, title: String) {
        appCtx = context.applicationContext
        currentTitle = title.ifBlank { "Alarm" }
        val wasEmpty = activeAlarms.isEmpty()
        activeAlarms.putIfAbsent(key, System.currentTimeMillis())
        if (wasEmpty) {
            stage = 0
            backupSmsSent = false
            DiagnosticLog.log("ALARM", "Alarm Guardian armed for '$currentTitle'")
            handler.removeCallbacks(tickRunnable)
            handler.postDelayed(tickRunnable, 45_000L)
        }
    }

    fun onAlarmRemoved(key: String) {
        if (activeAlarms.remove(key) == null) return
        if (activeAlarms.isEmpty()) {
            DiagnosticLog.log("ALARM", "Alarm dismissed — guardian disarmed")
            resetState()
        }
    }

    fun isRinging(): Boolean = activeAlarms.isNotEmpty()

    fun acknowledgeImUp(context: Context): String {
        val had = activeAlarms.isNotEmpty()
        resetState()
        return if (had) {
            DiagnosticLog.log("ALARM", "User acknowledged wake-up — guardian stopped")
            "Good morning — alarm guardian stopped."
        } else {
            "No alarm is ringing right now."
        }
    }

    fun stopAll() = resetState()

    private fun resetState() {
        activeAlarms.clear()
        stage = 0
        backupSmsSent = false
        handler.removeCallbacks(tickRunnable)
    }

    private fun speakAlert(context: Context, msg: String) {
        DiagnosticLog.log("ALARM", "Escalation stage $stage: $msg")
        try {
            JarvisSession.ensureInit(context)
            JarvisSession.postLocalAssistantMessage(msg, speakIfEnabled = true)
        } catch (_: Exception) {
        }
    }

    private fun bumpVolumeAndVibrate(context: Context, percent: Int, strong: Boolean) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = ((percent / 100f) * max).toInt().coerceIn(1, max)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (cur < target) am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (_: Exception) {
        }
        vibrate(context, strong)
    }

    @Suppress("DEPRECATION")
    private fun vibrate(context: Context, strong: Boolean) {
        try {
            val pattern = if (strong) longArrayOf(0, 400, 150, 400, 150, 600) else longArrayOf(0, 250, 150, 250)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                val vib = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    vib.vibrate(pattern, -1)
                }
            }
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun maybeSendBackupSms(context: Context, elapsedSecs: Long) {
        val backup = LocalMemoryStore(context).loadConfig().alarmBackupNumber.trim()
        if (backup.isEmpty()) return
        try {
            val mgr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                SmsManager.getDefault()
            }
            val mins = (elapsedSecs / 60L).coerceAtLeast(2L)
            mgr?.sendTextMessage(
                backup,
                null,
                "Jarvis alert: $currentTitle has been ringing for ${mins}m without being dismissed.",
                null,
                null
            )
            DiagnosticLog.log("ALARM", "Sent backup wake-up SMS to configured contact")
        } catch (e: Exception) {
            DiagnosticLog.err("ALARM", "Failed sending backup SMS", e)
        }
    }
}
