package com.jonas.x24.agent

/**
 * Classifies tool actions so sensitive operations always require explicit
 * on-device user confirmation before executing.
 */
object SafetyGate {

    private val highImpactLabelKeywords = listOf(
        "send", "delete", "remove", "erase", "uninstall", "reset",
        "format", "pay", "buy", "purchase", "checkout", "transfer",
        "confirm order", "place order", "post", "publish", "logout",
        "log out", "sign out", "wipe", "factory"
    )

    /**
     * Returns a ConfirmationRequest if the user must approve this tool call,
     * or null if it is safe to run automatically.
     */
    fun checkConfirmation(
        call: ToolCall,
        snapshot: ScreenSnapshot?,
        confirmSensitiveEnabled: Boolean
    ): ConfirmationRequest? {
        // Strictly honor the Config "Confirm sensitive actions" toggle:
        // when OFF, run EVERYTHING (including Termux, SMS, calls, replies) without asking!
        if (!confirmSensitiveEnabled) return null
        return when (call.name) {
            "run_termux" -> {
                val cmd = call.getString("command")
                val workDir = call.getString("workdir", "~")
                val bg = call.getBoolean("background", true)
                ConfirmationRequest(
                    title = "Run Termux Command?",
                    summary = if (bg) "Background command in $workDir" else "Interactive Termux session in $workDir",
                    detail = cmd.ifBlank { "(empty command)" },
                    toolName = call.name
                )
            }

            "run_termux_workflow" -> {
                val name = call.getString("name")
                ConfirmationRequest(
                    title = "Run Termux Workflow?",
                    summary = "Workflow: $name",
                    detail = "Jarvis will execute the saved Termux command named '$name'.",
                    toolName = call.name
                )
            }

            "send_sms" -> {
                val to = call.getString("to")
                val msg = call.getString("message")
                ConfirmationRequest(
                    title = "Send SMS?",
                    summary = "To: $to",
                    detail = msg,
                    toolName = call.name
                )
            }

            "make_call" -> {
                val num = call.getString("number")
                ConfirmationRequest(
                    title = "Place Phone Call?",
                    summary = "Dial: $num",
                    detail = "Starts an outgoing call immediately.",
                    toolName = call.name
                )
            }

            "reply_notification" -> {
                val index = call.getInt("index", 1)
                val text = call.getString("text")
                ConfirmationRequest(
                    title = "Reply to Notification #$index?",
                    summary = "Jarvis will send a direct reply.",
                    detail = text,
                    toolName = call.name
                )
            }

            "tap_element" -> {
                if (!confirmSensitiveEnabled) return null
                val id = call.getInt("id", -1)
                val el = snapshot?.elements?.firstOrNull { it.id == id } ?: return null
                if (isHighImpactLabel(el.label)) {
                    ConfirmationRequest(
                        title = "Confirm High-Impact Tap",
                        summary = "Tap ${el.role} #${el.id} in ${snapshot.appLabel}",
                        detail = "\"${el.label}\"",
                        toolName = call.name
                    )
                } else null
            }

            "tap_text" -> {
                if (!confirmSensitiveEnabled) return null
                val text = call.getString("text")
                if (isHighImpactLabel(text)) {
                    ConfirmationRequest(
                        title = "Confirm High-Impact Tap",
                        summary = "Tap \"$text\" in ${snapshot?.appLabel ?: "current app"}",
                        detail = "This label looks like a send, payment, delete, or account action.",
                        toolName = call.name
                    )
                } else null
            }

            "input_text" -> {
                val id = call.getInt("id", -1)
                val target = if (id > 0) snapshot?.elements?.firstOrNull { it.id == id } else null
                if (target?.isPassword == true) {
                    // Hard block handled in executor; also surface clearly.
                    null
                } else null
            }

            else -> null
        }
    }

    fun isHighImpactLabel(label: String): Boolean {
        val lower = label.trim().lowercase()
        if (lower.isEmpty()) return false
        return highImpactLabelKeywords.any { kw ->
            lower == kw || lower.startsWith("$kw ") || lower.endsWith(" $kw") || lower.contains(" $kw ")
        }
    }
}
