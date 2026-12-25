package com.jonas.x24.agent

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Subtle listening chime + haptic pulse so the user knows immediately
 * when the mic opens (especially for auto-follow-up and Bubble taps).
 */
object FeedbackCue {

    fun playListenStart(context: Context) {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 38)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 55)
            // Release gently after tone finishes
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try { tg.release() } catch (_: Exception) {}
            }, 140L)
        } catch (_: Exception) {
        }
        vibratePulse(context, 24L)
    }

    fun playConfirmCue(context: Context) {
        vibratePulse(context, 40L)
    }

    fun vibratePulse(context: Context, ms: Long = 25L) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(ms)
                }
            }
        } catch (_: Exception) {
        }
    }
}
