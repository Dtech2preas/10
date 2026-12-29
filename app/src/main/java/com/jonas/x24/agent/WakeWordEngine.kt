package com.jonas.x24.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import ai.picovoice.porcupine.Porcupine
import ai.picovoice.porcupine.PorcupineException
import ai.picovoice.porcupine.PorcupineManager

/**
 * Ultra-light offline "Hey Jarvis" wake word detector powered by Picovoice Porcupine.
 * Uses built-in JARVIS keyword (~3 MB, ~1-2% CPU, zero cloud audio, zero mic chimes).
 * Requires a free personal Picovoice AccessKey from https://console.picovoice.ai/
 * Automatically pauses during phone calls or while Jarvis is listening/speaking.
 */
object WakeWordEngine {

    @Volatile private var manager: PorcupineManager? = null
    @Volatile private var running: Boolean = false
    @Volatile private var activeKey: String = ""

    fun isRunning(): Boolean = running

    fun start(context: Context, accessKey: String, onWake: () -> Unit) {
        val cleanKey = accessKey.trim()
        if (cleanKey.isEmpty()) {
            stop()
            return
        }
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            DiagnosticLog.log("WAKE", "Cannot start Porcupine — RECORD_AUDIO not granted")
            return
        }
        if (running && activeKey == cleanKey && manager != null) return
        stop()

        try {
            val pm = PorcupineManager.Builder()
                .setAccessKey(cleanKey)
                .setKeywords(arrayOf(Porcupine.BuiltInKeyword.JARVIS))
                .setSensitivity(0.6f)
                .build(context.applicationContext) { _ ->
                    // #10 True barge-in: allow "Hey Jarvis" to interrupt TTS cleanly (only skip during calls!)
                    if (!CallAssistant.isInCall && !CallAssistant.isRinging) {
                        DiagnosticLog.log("WAKE", "'Hey Jarvis' detected (barge-in=${JarvisSession.voice.isSpeaking()})!")
                        JarvisSession.voice.stop()
                        onWake()
                    }
                }
            pm.start()
            manager = pm
            activeKey = cleanKey
            running = true
            DiagnosticLog.log("WAKE", "Porcupine 'Jarvis' wake word started (offline)")
        } catch (e: PorcupineException) {
            DiagnosticLog.err("WAKE", "Porcupine failed to start (check AccessKey)", e)
            stop()
        } catch (e: Exception) {
            DiagnosticLog.err("WAKE", "Unexpected wake word error", e)
            stop()
        }
    }

    fun pause() {
        try {
            manager?.stop()
        } catch (_: Exception) {
        }
    }

    fun resume() {
        if (!running) return
        try {
            if (!CallAssistant.isInCall && !CallAssistant.isRinging) {
                manager?.start()
            }
        } catch (_: Exception) {
        }
    }

    fun stop() {
        running = false
        activeKey = ""
        val m = manager
        manager = null
        if (m != null) {
            try { m.stop() } catch (_: Exception) {}
            try { m.delete() } catch (_: Exception) {}
        }
    }
}
