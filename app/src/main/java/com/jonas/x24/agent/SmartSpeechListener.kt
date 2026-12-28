package com.jonas.x24.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Patient Android SpeechRecognizer wrapper with:
 *  - Optional `singleShot` mode for auto-follow-up mic (eliminates the confusing double mic ding!)
 *  - Lightweight RMS noise-floor tracking so ambient TV/fan hum doesn't keep the mic alive
 *  - Automatic WakeWordEngine pause/resume so Porcupine & SpeechRecognizer never fight over the mic
 */
class SmartSpeechListener(
    private val context: Context,
    private val pauseTimeoutMs: Long = 2600L,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onState: (Boolean, String) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var active = false
    private var singleShotMode = false
    private val buffer = StringBuilder()
    private var lastPartial = ""

    // Lightweight adaptive noise-floor tracking
    private var ambientRms = 1.5f
    private var rmsSamples = 0
    private var sawSpeechEnergy = false
    private var lastSpeechEnergyMs = 0L

    private val finalizeRunnable = Runnable {
        val full = combinedText()
        stopInternal()
        if (full.isNotBlank()) {
            onFinal(full)
        } else {
            onState(false, "Didn't catch anything.")
        }
    }

    private val restartRunnable = Runnable {
        if (active && !singleShotMode) startSegment()
    }

    fun isListening(): Boolean = active

    fun start(singleShot: Boolean = false) {
        handler.post {
            stopInternal()
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onState(false, "Speech recognition unavailable.")
                return@post
            }
            WakeWordEngine.pause()
            buffer.clear()
            lastPartial = ""
            ambientRms = 1.5f
            rmsSamples = 0
            sawSpeechEnergy = false
            lastSpeechEnergyMs = System.currentTimeMillis()
            singleShotMode = singleShot
            active = true
            onState(true, if (singleShot) "Listening for reply..." else "Listening... (take your time)")
            startSegment()
        }
    }

    /** Finalizes whatever has been spoken so far immediately. */
    fun finishNow() {
        handler.post {
            if (!active) return@post
            val full = combinedText()
            stopInternal()
            if (full.isNotBlank()) onFinal(full)
        }
    }

    fun cancel() {
        handler.post {
            stopInternal()
            onState(false, "Ready")
        }
    }

    fun destroy() {
        handler.post { stopInternal() }
    }

    private fun stopInternal() {
        active = false
        handler.removeCallbacks(finalizeRunnable)
        handler.removeCallbacks(restartRunnable)
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
        WakeWordEngine.resume()
    }

    private fun combinedText(): String {
        return buildString {
            if (buffer.isNotEmpty()) append(buffer.toString().trim())
            if (lastPartial.isNotBlank()) {
                if (isNotEmpty()) append(' ')
                append(lastPartial.trim())
            }
        }.trim()
    }

    private fun startSegment() {
        if (!active) return
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }

        val sr = try {
            SpeechRecognizer.createSpeechRecognizer(context)
        } catch (_: Exception) {
            active = false
            WakeWordEngine.resume()
            onState(false, "Could not start mic.")
            return
        }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (active) {
                    val preview = combinedText()
                    onState(true, if (preview.isBlank()) "Listening..." else "Keep speaking...")
                }
            }

            override fun onBeginningOfSpeech() {
                handler.removeCallbacks(finalizeRunnable)
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (!active) return
                // Calibrate noise floor during first ~8 quiet frames, then ignore low hum
                if (rmsSamples < 8) {
                    ambientRms = (ambientRms * rmsSamples + rmsdB.coerceAtLeast(0f)) / (rmsSamples + 1)
                    rmsSamples++
                } else if (rmsdB > ambientRms + 2.6f) {
                    sawSpeechEnergy = true
                    lastSpeechEnergyMs = System.currentTimeMillis()
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                // Handled gracefully by onResults / finalizeRunnable
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!active) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) {
                    lastPartial = text
                    sawSpeechEnergy = true
                    lastSpeechEnergyMs = System.currentTimeMillis()
                    handler.removeCallbacks(finalizeRunnable)
                    onPartial(combinedText())
                }
            }

            override fun onResults(results: Bundle?) {
                if (!active) return
                val seg = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                val chosen = seg.ifEmpty { lastPartial }
                lastPartial = ""
                if (chosen.isNotEmpty()) {
                    if (buffer.isNotEmpty()) buffer.append(' ')
                    buffer.append(chosen)
                    onPartial(combinedText())
                    if (singleShotMode) {
                        // Single-shot reply mode: submit IMMEDIATELY with zero second mic ding!
                        handler.removeCallbacks(finalizeRunnable)
                        handler.post(finalizeRunnable)
                    } else {
                        val quietForMs = System.currentTimeMillis() - lastSpeechEnergyMs
                        handler.removeCallbacks(finalizeRunnable)
                        val waitMs = if (quietForMs > 1200L) 700L else pauseTimeoutMs
                        handler.postDelayed(finalizeRunnable, waitMs)
                        // Only silently restart if user might still be actively talking (never restart on quiet ambient hum!)
                        if (sawSpeechEnergy && quietForMs < 1500L) {
                            handler.removeCallbacks(restartRunnable)
                            handler.postDelayed(restartRunnable, 180L)
                        }
                    }
                } else if (buffer.isNotEmpty()) {
                    handler.removeCallbacks(finalizeRunnable)
                    handler.postDelayed(finalizeRunnable, 400L)
                } else {
                    stopInternal()
                    onState(false, "Didn't catch anything.")
                }
            }

            override fun onError(error: Int) {
                if (!active) return
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        if (buffer.isNotEmpty() || lastPartial.isNotBlank()) {
                            handler.removeCallbacks(finalizeRunnable)
                            handler.post(finalizeRunnable)
                        } else {
                            stopInternal()
                            onState(false, "No speech detected.")
                        }
                    }
                    else -> {
                        if (buffer.isNotEmpty()) {
                            handler.removeCallbacks(finalizeRunnable)
                            handler.post(finalizeRunnable)
                        } else {
                            stopInternal()
                            onState(false, "Mic paused ($error).")
                        }
                    }
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val effectivePause = if (singleShotMode) 1400L else pauseTimeoutMs
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, effectivePause + 600L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, effectivePause)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, if (singleShotMode) 900L else 1400L)
        }
        try {
            sr.startListening(intent)
        } catch (_: Exception) {
            stopInternal()
            onState(false, "Failed to start mic.")
        }
    }
}
