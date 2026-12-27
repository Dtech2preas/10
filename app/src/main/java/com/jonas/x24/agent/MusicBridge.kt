package com.jonas.x24.agent

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

data class MusicCommandResult(
    val ok: Boolean,
    val message: String,
    val title: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false,
    val queueSize: Int = 0
)

/**
 * Headless background bridge to D-TECH Music (com.dtech.ourmusic).
 * Plays/queues/controls songs directly inside MusicService WITHOUT opening Music
 * or taking over the user's screen!
 */
object MusicBridge {
    const val MUSIC_PKG = "com.dtech.ourmusic"
    const val MUSIC_SERVICE = "com.example.musicdownloader.MusicService"
    const val ACTION_JARVIS_CMD = "com.dtech.ourmusic.JARVIS_CMD"
    const val ACTION_MUSIC_RESULT = "com.jonas.x24.MUSIC_RESULT"

    private val pending = ConcurrentHashMap<String, CompletableDeferred<MusicCommandResult>>()

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(MUSIC_PKG, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun onResultReceived(reqId: String, result: MusicCommandResult) {
        pending.remove(reqId)?.complete(result)
    }

    suspend fun sendCommand(
        context: Context,
        cmd: String,
        query: String = "",
        timeoutMs: Long = if (cmd in setOf("play", "queue", "artist_radio", "lyrics", "download", "shared_queue_add")) 15_000L else 4_500L
    ): MusicCommandResult {
        if (!isInstalled(context)) {
            return MusicCommandResult(false, "D-TECH Music (com.dtech.ourmusic) is not installed.")
        }
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<MusicCommandResult>()
        pending[reqId] = deferred

        val intent = Intent(ACTION_JARVIS_CMD).apply {
            component = ComponentName(MUSIC_PKG, MUSIC_SERVICE)
            putExtra("cmd", cmd.trim().lowercase())
            putExtra("query", query.trim())
            putExtra("request_id", reqId)
            putExtra("reply_package", context.packageName)
            putExtra("reply_action", ACTION_MUSIC_RESULT)
        }

        return try {
            DiagnosticLog.log("MUSIC", "Dispatch $cmd '$query' -> $MUSIC_PKG/$MUSIC_SERVICE")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            val res = withTimeoutOrNull(timeoutMs) { deferred.await() }
            pending.remove(reqId)
            res ?: MusicCommandResult(
                false,
                "D-TECH Music didn't reply (update to the latest Mus APK with headless Jarvis support)."
            )
        } catch (e: Exception) {
            pending.remove(reqId)
            MusicCommandResult(false, "Could not reach D-TECH Music: ${e.message}")
        }
    }
}

class MusicResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != MusicBridge.ACTION_MUSIC_RESULT) return
        val reqId = intent.getStringExtra("request_id").orEmpty()
        if (reqId.isEmpty()) return
        val result = MusicCommandResult(
            ok = intent.getBooleanExtra("ok", false),
            message = intent.getStringExtra("message").orEmpty().ifBlank { "Done." },
            title = intent.getStringExtra("title").orEmpty(),
            artist = intent.getStringExtra("artist").orEmpty(),
            isPlaying = intent.getBooleanExtra("is_playing", false),
            queueSize = intent.getIntExtra("queue_size", 0)
        )
        DiagnosticLog.log("MUSIC", "Result [$reqId] ok=${result.ok}: ${result.message}")
        MusicBridge.onResultReceived(reqId, result)
    }
}
