package com.jonas.x24.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred

data class TermuxCommandOutput(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val errorCode: Int,
    val errorMessage: String
) {
    fun formatForAgent(): String {
        val sb = StringBuilder()
        if (errorCode != 0 || errorMessage.isNotBlank()) {
            sb.append("Termux error ($errorCode): $errorMessage\n")
        }
        sb.append("exit_code: $exitCode\n")
        if (stdout.isNotBlank()) sb.append("stdout:\n").append(stdout.take(4000)).append('\n')
        if (stderr.isNotBlank()) sb.append("stderr:\n").append(stderr.take(2000)).append('\n')
        if (stdout.isBlank() && stderr.isBlank() && errorMessage.isBlank()) {
            sb.append("(no output)")
        }
        return sb.toString().trim()
    }
}

/**
 * Receives command results sent back by Termux's official RUN_COMMAND PendingIntent callback.
 */
class TermuxResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null || intent.action != ACTION_TERMUX_RESULT) return
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
        val bundle = intent.getBundleExtra("result")

        val output = if (bundle != null) {
            TermuxCommandOutput(
                exitCode = bundle.getInt("exitCode", -1),
                stdout = bundle.getString("stdout", "") ?: "",
                stderr = bundle.getString("stderr", "") ?: "",
                errorCode = bundle.getInt("err", 0),
                errorMessage = bundle.getString("errmsg", "") ?: ""
            )
        } else {
            TermuxCommandOutput(
                exitCode = -1,
                stdout = "",
                stderr = "",
                errorCode = -1,
                errorMessage = "Termux returned no result bundle."
            )
        }

        pending.remove(requestId)?.complete(output)
    }

    companion object {
        const val ACTION_TERMUX_RESULT = "com.jonas.x24.TERMUX_RESULT"
        const val EXTRA_REQUEST_ID = "request_id"
        private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxCommandOutput>>()

        fun register(requestId: String): CompletableDeferred<TermuxCommandOutput> {
            val deferred = CompletableDeferred<TermuxCommandOutput>()
            pending[requestId] = deferred
            return deferred
        }

        fun unregister(requestId: String) {
            pending.remove(requestId)
        }
    }
}
