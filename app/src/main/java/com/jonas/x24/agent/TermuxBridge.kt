package com.jonas.x24.agent

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Integrates with Termux via its official com.termux.RUN_COMMAND intent API.
 * User setup required once:
 *   1. Grant the RUN_COMMAND permission to Jarvis (Android App Info -> Permissions)
 *   2. Add `allow-external-apps = true` to ~/.termux/termux.properties
 *   3. Run `termux-reload-settings` inside Termux
 */
class TermuxBridge(private val context: Context) {

    fun isTermuxInstalled(): Boolean {
        return try {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun hasRunCommandPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context, TERMUX_PERMISSION
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun openTermux(): ToolResult {
        if (!isTermuxInstalled()) {
            return ToolResult("", "open_termux", false, "Termux is not installed.")
        }
        val launch = context.packageManager.getLaunchIntentForPackage(TERMUX_PACKAGE)
            ?: return ToolResult("", "open_termux", false, "Could not launch Termux.")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return ToolResult("", "open_termux", true, "Opened Termux.")
    }

    suspend fun runCommand(
        toolCallId: String,
        command: String,
        workDir: String = TERMUX_HOME,
        background: Boolean = true,
        timeoutMs: Long = 90_000L,
        sessionAction: String = if (background) SESSION_ACTION_KEEP_BG else SESSION_ACTION_SWITCH_NEW
    ): ToolResult {
        if (!isTermuxInstalled()) {
            return ToolResult(toolCallId, "run_termux", false, "Termux is not installed.")
        }
        if (!hasRunCommandPermission()) {
            return ToolResult(
                toolCallId,
                "run_termux",
                false,
                "Missing com.termux.permission.RUN_COMMAND. Open Jarvis -> Permissions to grant it, and ensure allow-external-apps = true is in ~/.termux/termux.properties."
            )
        }
        val cleanCmd = command.trim()
        if (cleanCmd.isEmpty()) {
            return ToolResult(toolCallId, "run_termux", false, "Command was empty.")
        }

        val resolvedWorkDir = when {
            workDir.isBlank() || workDir == "~" -> TERMUX_HOME
            workDir.startsWith("~/") -> "$TERMUX_HOME/${workDir.removePrefix("~/")}"
            else -> workDir
        }

        val requestId = UUID.randomUUID().toString()
        val deferred = if (background) TermuxResultReceiver.register(requestId) else null

        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, TERMUX_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, "$TERMUX_PREFIX/bin/bash")
            putExtra(EXTRA_ARGUMENTS, arrayOf("-lc", cleanCmd))
            putExtra(EXTRA_WORKDIR, resolvedWorkDir)
            putExtra(EXTRA_BACKGROUND, background)
            putExtra(EXTRA_SESSION_ACTION, sessionAction)
            if (background) {
                val resultIntent = Intent(context, TermuxResultReceiver::class.java).apply {
                    action = TermuxResultReceiver.ACTION_TERMUX_RESULT
                    putExtra(TermuxResultReceiver.EXTRA_REQUEST_ID, requestId)
                }
                val flags = PendingIntent.FLAG_ONE_SHOT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(
                    context,
                    requestId.hashCode(),
                    resultIntent,
                    flags
                )
                putExtra(EXTRA_PENDING_INTENT, pi)
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            TermuxResultReceiver.unregister(requestId)
            return ToolResult(
                toolCallId,
                "run_termux",
                false,
                "Failed to invoke Termux RunCommandService: ${e.message}. Make sure allow-external-apps = true is set in ~/.termux/termux.properties and run termux-reload-settings."
            )
        }

        if (!background) {
            return ToolResult(
                toolCallId,
                "run_termux",
                true,
                "Launched command in interactive Termux session: $cleanCmd"
            )
        }

        val result = withTimeoutOrNull(timeoutMs) { deferred?.await() }
        TermuxResultReceiver.unregister(requestId)

        return if (result == null) {
            ToolResult(
                toolCallId,
                "run_termux",
                true,
                "Command started in Termux background; timed out waiting for output after ${timeoutMs / 1000}s. (Check allow-external-apps = true in ~/.termux/termux.properties if callbacks never arrive.)"
            )
        } else {
            // Termux sets err = -1 when no runner error occurred and command ran normally
            val ok = result.exitCode == 0 && result.errorCode <= 0
            var formatted = result.formatForAgent()
            val autoMode = !LocalMemoryStore(context).loadConfig().confirmSensitive
            val looksMissing = result.exitCode == 127 ||
                formatted.contains("command not found", ignoreCase = true) ||
                formatted.contains("not installed", ignoreCase = true)
            if (autoMode && !ok && looksMissing) {
                formatted += "\n[AUTO-MODE: Command/tool is missing! Do NOT stop or ask the user — think backwards, install the missing package automatically (e.g. pkg install -y <pkg> && <cmd>; note speedtest -> speedtest-cli), and run it to completion!]"
            }
            ToolResult(
                toolCallId,
                "run_termux",
                ok,
                formatted
            )
        }
    }

    /**
     * Checks via `ps` whether the given agy command's conversation ID is currently running.
     * Filters out bash -lc/awk/grep so the check never false-positives on itself.
     */
    suspend fun findRunningAgyPids(command: String): List<String> {
        val convId = extractConversationId(command) ?: return emptyList()
        val d = '$'
        val script = "ps -eo pid,args 2>/dev/null | awk -v id=\"$convId\" '${d}0 ~ /\\/agy/ && index(${d}0, id) > 0 && ${d}0 !~ /bash -lc|awk |grep / {print ${d}1}'"
        val res = runCommand("agy_pid_chk", script, background = true, timeoutMs = 7_000L)
        if (!res.ok) return emptyList()
        return extractStdoutLines(res.output).mapNotNull { line ->
            line.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        }
    }

    /**
     * Returns a map of conversationId -> list of live PIDs for all currently running agy sessions.
     */
    suspend fun listActiveAgyConvMap(): Map<String, List<String>> {
        val d = '$'
        val script = "ps -eo pid,args 2>/dev/null | awk '${d}0 ~ /\\/agy/ && ${d}0 ~ /--conversation/ && ${d}0 !~ /bash -lc|awk |grep / {print ${d}0}'"
        val res = runCommand("agy_pid_map", script, background = true, timeoutMs = 7_000L)
        if (!res.ok) return emptyMap()
        val map = mutableMapOf<String, MutableList<String>>()
        for (line in extractStdoutLines(res.output)) {
            val trimmed = line.trim()
            val pid = trimmed.substringBefore(" ").takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: continue
            val convId = extractConversationId(trimmed) ?: continue
            map.getOrPut(convId.lowercase()) { mutableListOf() }.add(pid)
        }
        return map
    }

    private fun extractStdoutLines(formatted: String): List<String> {
        val marker = "stdout:\n"
        if (!formatted.contains(marker)) return emptyList()
        val body = formatted.substringAfter(marker).substringBefore("\nstderr:")
        return body.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    companion object {
        const val TERMUX_PACKAGE = "com.termux"
        const val TERMUX_PERMISSION = "com.termux.permission.RUN_COMMAND"
        const val TERMUX_SERVICE = "com.termux.app.RunCommandService"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"
        const val TERMUX_HOME = "/data/data/com.termux/files/home"

        const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
        const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

        /** Creates a brand-new Termux session tab & switches to it (never overwrites active sessions). */
        const val SESSION_ACTION_SWITCH_NEW = "0"
        /** Creates a brand-new Termux session tab in the drawer & keeps current tab visible. */
        const val SESSION_ACTION_KEEP_OPEN = "1"
        /** Creates a brand-new Termux session tab & switches without forcing Termux UI open. */
        const val SESSION_ACTION_SWITCH_BG = "2"
        /** Keeps current tab visible & runs quietly in background without opening Termux UI. */
        const val SESSION_ACTION_KEEP_BG = "3"

        private val CONV_ID_REGEX = Regex("--conversation[=\\s]+([a-fA-F0-9-]{8,})")

        fun extractConversationId(command: String): String? =
            CONV_ID_REGEX.find(command)?.groupValues?.getOrNull(1)?.lowercase()

        const val SETUP_SNIPPET =
            "mkdir -p ~/.termux && grep -qxF 'allow-external-apps = true' ~/.termux/termux.properties 2>/dev/null || echo 'allow-external-apps = true' >> ~/.termux/termux.properties && termux-reload-settings"
    }
}
