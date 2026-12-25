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
 * Patient Android SpeechRecognizer wrapper that avoids cutting the user off
 * during natural breaths or thinking pauses.
 *
 * Accumulates partial/final segments and waits [pauseTimeoutMs] of quiet
 * before finalizing and calling [onFinal].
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
    private val buffer = StringBuilder()
    private var lastPartial = ""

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
        if (active) startSegment()
    }

    fun isListening(): Boolean = active

    fun start() {
        handler.post {
            stopInternal()
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onState(false, "Speech recognition unavailable.")
                return@post
            }
            buffer.clear()
            lastPartial = ""
            active = true
            onState(true, "Listening... (take your time)")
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

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                // Don't finalize immediately — give the user breathing room!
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
                    // Re-open listening silently while waiting for the pause window to expire
                    handler.removeCallbacks(finalizeRunnable)
                    handler.postDelayed(finalizeRunnable, pauseTimeoutMs)
                    handler.removeCallbacks(restartRunnable)
                    handler.postDelayed(restartRunnable, 120L)
                } else if (buffer.isNotEmpty()) {
                    handler.removeCallbacks(finalizeRunnable)
                    handler.postDelayed(finalizeRunnable, 700L)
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
                            // User finished speaking after their pause — submit!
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

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, pauseTimeoutMs + 800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, pauseTimeoutMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
        }
        try {
            sr.startListening(intent)
        } catch (_: Exception) {
            stopInternal()
            onState(false, "Failed to start mic.")
        }
    }
}
