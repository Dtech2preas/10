package com.jonas.x24.agent

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Direct AI provider client supporting:
 *   1. Google AI Studio (Gemini API) — default, native vision & JSON mode
 *   2. Azure AI / Azure OpenAI       — direct chat completions endpoint
 *   3. Cloudflare Worker (worker.js) — optional proxy/Workers AI backend
 */
class AgentClient(private val context: Context? = null) {

    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activeCall: okhttp3.Call? = null
    @Volatile
    private var lastUsageLog: String = ""
    private val thinkingLevelUnsupportedModels = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val thinkingBudgetUnsupportedModels = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val azureNoReasoningModels = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val azureNoTempModels = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val azureLegacyTokenModels = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val azureForceCompletionTokenModels = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun cancelInFlight() {
        try {
            activeCall?.cancel()
        } catch (_: Exception) {
        } finally {
            activeCall = null
        }
    }

    suspend fun step(
        config: AgentConfig,
        history: JsonArray,
        screenSummary: String,
        deviceSummary: String,
        memoryNotes: String,
        appLayoutMemory: String,
        screenshotBase64: String?,
        recentChanges: String = "",
        onReplySentence: ((String) -> Unit)? = null
    ): AgentApiResponse = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        DiagnosticLog.log(
            "REQ",
            "provider=${config.provider.id} model=${config.model} history=${history.size()} screenChars=${screenSummary.length} layoutMemChars=${appLayoutMemory.length} changesChars=${recentChanges.length} hasShot=${screenshotBase64 != null}${if (onReplySentence != null) " sse=true" else ""}"
        )
        val result = when (config.provider) {
            AiProvider.GEMINI -> callGemini(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges)
            AiProvider.AZURE -> callAzure(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, onReplySentence = onReplySentence)
            AiProvider.WORKER -> callWorker(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges)
        }
        val elapsed = System.currentTimeMillis() - startedAt
        val toolsStr = result.toolCalls.joinToString(",") { "${it.name}(${it.args})" }
        DiagnosticLog.log(
            "RES",
            "${elapsed}ms done=${result.done}${if (lastUsageLog.isNotEmpty()) " [$lastUsageLog]" else ""} tools=[$toolsStr] reply=\"${result.reply.take(300)}\"${if (result.rawError != null) " err=${result.rawError.take(200)}" else ""}"
        )
        lastUsageLog = ""
        result
    }

    // --- Google AI Studio (Gemini Developer API) ---

    private fun callGemini(
        config: AgentConfig,
        history: JsonArray,
        screenSummary: String,
        deviceSummary: String,
        memoryNotes: String,
        appLayoutMemory: String,
        screenshotBase64: String?,
        recentChanges: String = "",
        isRetry: Boolean = false,
        skipThinkingConfig: Boolean = false
    ): AgentApiResponse {
        val apiKey = config.apiKey.trim()
        if (apiKey.isEmpty()) {
            return AgentApiResponse(
                reply = "Add your Google AI Studio API key in Jarvis → Config first.",
                toolCalls = emptyList(),
                done = true,
                rawError = "Missing Gemini API key"
            )
        }

        val model = config.model.trim().ifEmpty { LocalMemoryStore.DEFAULT_GEMINI_MODEL }
            .removePrefix("models/")
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        // Keep systemInstruction 100% STATIC so Gemini implicit caching hits at $0.075/1M (20x cheaper!)
        val staticSystemPrompt = AgentPrompt.buildStaticSystemPrompt()
        val dynamicContext = AgentPrompt.buildDynamicContextBlock(
            screenSummary, deviceSummary, memoryNotes, appLayoutMemory, recentChanges
        )

        val contents = JsonArray()
        for (el in history) {
            if (!el.isJsonObject) continue
            val msg = el.asJsonObject
            val role = if (msg.get("role")?.asString == "assistant") "model" else "user"
            val text = msg.get("content")?.asString.orEmpty()
            if (text.isBlank()) continue
            contents.add(JsonObject().apply {
                addProperty("role", role)
                add("parts", JsonArray().apply {
                    add(JsonObject().apply { addProperty("text", text) })
                })
            })
        }

        // Attach dynamic context block ONLY to the latest user turn
        if (contents.size() > 0 && contents.get(contents.size() - 1).asJsonObject.get("role").asString == "user") {
            contents.get(contents.size() - 1).asJsonObject.getAsJsonArray("parts").add(
                JsonObject().apply { addProperty("text", "\n\n$dynamicContext") }
            )
        } else {
            contents.add(JsonObject().apply {
                addProperty("role", "user")
                add("parts", JsonArray().apply {
                    add(JsonObject().apply { addProperty("text", dynamicContext) })
                })
            })
        }

        // Attach screenshot inline to the latest user turn when present
        if (!screenshotBase64.isNullOrBlank()) {
            val cleanB64 = screenshotBase64.replace(Regex("^data:image/\\w+;base64,"), "")
            val imagePart = JsonObject().apply {
                add("inline_data", JsonObject().apply {
                    addProperty("mime_type", "image/jpeg")
                    addProperty("data", cleanB64)
                })
            }
            contents.get(contents.size() - 1).asJsonObject.getAsJsonArray("parts").add(imagePart)
        }

        val desiredLevel = config.thinkingLevel.trim().lowercase().ifEmpty { "minimal" }
        val sendThinkingLevel = !skipThinkingConfig && model !in thinkingLevelUnsupportedModels
        val sendThinkingBudget = !skipThinkingConfig && !sendThinkingLevel && model !in thinkingBudgetUnsupportedModels && desiredLevel == "minimal"
        val sentThinkingConfig = sendThinkingLevel || sendThinkingBudget
        val payload = JsonObject().apply {
            add("systemInstruction", JsonObject().apply {
                add("parts", JsonArray().apply {
                    add(JsonObject().apply { addProperty("text", staticSystemPrompt) })
                })
            })
            add("contents", contents)
            add("generationConfig", JsonObject().apply {
                if (!isRetry) addProperty("responseMimeType", "application/json")
                addProperty("temperature", 0.2)
                addProperty("maxOutputTokens", 8192)
                if (sendThinkingLevel) {
                    // Gemini 3+/4 API: lowest level is "minimal"
                    add("thinkingConfig", JsonObject().apply { addProperty("thinkingLevel", desiredLevel) })
                } else if (sendThinkingBudget) {
                    // Legacy Gemini 2.5 fallback
                    add("thinkingConfig", JsonObject().apply { addProperty("thinkingBudget", 0) })
                }
            })
        }

        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(gson.toJson(payload).toRequestBody(jsonMedia))
            .build()

        return try {
            val call = client.newCall(request)
            activeCall = call
            try {
                call.execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractApiError(body) ?: body.take(220)
                        if (resp.code == 429 && context != null) {
                            GoalManager.pauseBackoff(context, 60, "HTTP 429 rate-limit/spend cap")
                        }
                        val isThinkingError = errMsg.contains("thinking", true) ||
                            body.contains("thinkingLevel", true) ||
                            body.contains("thinkingBudget", true) ||
                            errMsg.contains("invalid argument", true) ||
                            body.contains("INVALID_ARGUMENT")
                        if (sentThinkingConfig && resp.code == 400 && isThinkingError) {
                            if (sendThinkingLevel && desiredLevel == "minimal") {
                                thinkingLevelUnsupportedModels.add(model)
                                DiagnosticLog.log("REQ", "Model $model rejected thinkingLevel=$desiredLevel (HTTP 400); retrying with legacy thinkingBudget=0")
                                return callGemini(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, isRetry, skipThinkingConfig = false)
                            } else {
                                thinkingLevelUnsupportedModels.add(model)
                                thinkingBudgetUnsupportedModels.add(model)
                                DiagnosticLog.log("REQ", "Model $model rejected thinkingConfig (HTTP 400); retrying without it")
                                return callGemini(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, isRetry, skipThinkingConfig = true)
                            }
                        }
                        return AgentApiResponse(
                            reply = "Gemini API HTTP ${resp.code}: $errMsg",
                            toolCalls = emptyList(),
                            done = true,
                            rawError = body
                        )
                    }
                    val parsed = parseGeminiResponse(body, model)
                    if (!isRetry && parsed.rawError?.contains("MALFORMED_FUNCTION_CALL") == true) {
                        DiagnosticLog.log("REQ", "Retrying Gemini once without responseMimeType after MALFORMED_FUNCTION_CALL")
                        return callGemini(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, isRetry = true, skipThinkingConfig = skipThinkingConfig)
                    }
                    parsed
                }
            } finally {
                if (activeCall === call) activeCall = null
            }
        } catch (e: Exception) {
            if (e is java.io.IOException && e.message?.contains("Canceled", true) == true) {
                AgentApiResponse("", emptyList(), true, "Cancelled")
            } else if (!isRetry && (e is java.net.UnknownHostException || e is java.net.SocketTimeoutException || e is java.net.ConnectException)) {
                DiagnosticLog.log("REQ", "Transient network error (${e.javaClass.simpleName}) — retrying once in 1.5s")
                try { Thread.sleep(1500L) } catch (_: InterruptedException) {}
                callGemini(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, isRetry = true, skipThinkingConfig = skipThinkingConfig)
            } else {
                AgentApiResponse("Could not reach Gemini API: ${e.message}", emptyList(), true, e.message)
            }
        }
    }

    private fun parseGeminiResponse(rawBody: String, model: String): AgentApiResponse {
        return try {
            val root = JsonParser.parseString(rawBody).asJsonObject
            if (root.has("usageMetadata") && root.get("usageMetadata").isJsonObject && context != null) {
                val u = root.getAsJsonObject("usageMetadata")
                val inTok = u.get("promptTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                val outTok = u.get("candidatesTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                val cachedTok = u.get("cachedContentTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                val thoughtTok = u.get("thoughtsTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                val cost = TokenTracker.record(context, model, inTok, outTok, cachedTok, thoughtTok)
                lastUsageLog = String.format(java.util.Locale.US, "in=%d cache=%d out=%d think=%d $%.5f", inTok, cachedTok, outTok, thoughtTok, cost)
            }
            if (root.has("error")) {
                val msg = extractApiError(rawBody) ?: "Unknown Gemini error"
                return AgentApiResponse("Gemini error: $msg", emptyList(), true, rawBody)
            }
            val candidates = root.getAsJsonArray("candidates")
            if (candidates == null || candidates.size() == 0) {
                return AgentApiResponse("Gemini returned no response candidates.", emptyList(), true, rawBody)
            }
            val cand = candidates.get(0).asJsonObject
            val parts = cand.getAsJsonObject("content")?.getAsJsonArray("parts")
            val nativeCalls = mutableListOf<ToolCall>()
            val text = buildString {
                if (parts != null) {
                    for (p in parts) {
                        val obj = p.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val t = obj.get("text")?.takeIf { !it.isJsonNull }?.asString
                        if (!t.isNullOrEmpty()) append(t)
                        if (obj.has("functionCall") && obj.get("functionCall").isJsonObject) {
                            val fc = obj.getAsJsonObject("functionCall")
                            val rawFnName = fc.get("name")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                            val fnName = AgentPrompt.normalizeToolName(rawFnName)
                            if (fnName.isNotEmpty()) {
                                val rawFnArgs = fc.get("args")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
                                val fnArgs = AgentPrompt.normalizeToolArgs(rawFnArgs)
                                nativeCalls.add(ToolCall(java.util.UUID.randomUUID().toString(), fnName, fnArgs))
                            }
                        }
                    }
                }
            }
            if (nativeCalls.isNotEmpty() && text.isBlank()) {
                return AgentApiResponse(reply = "", toolCalls = nativeCalls, done = false)
            }
            if (text.isBlank()) {
                val reason = cand.get("finishReason")?.asString ?: "empty"
                val hint = when (reason) {
                    "MAX_TOKENS" -> "Hit output/thinking token limit — try a faster non-thinking model like gemini-3.5-flash-lite or turn off screenshot."
                    "MALFORMED_FUNCTION_CALL" -> "Model emitted a malformed function call — rephrase briefly or try gemini-4-helium."
                    else -> ""
                }
                return AgentApiResponse(
                    reply = "Gemini returned empty text ($reason).${if (hint.isNotEmpty()) " $hint" else ""}",
                    toolCalls = emptyList(),
                    done = true,
                    rawError = rawBody
                )
            }
            val parsed = AgentPrompt.extractStructuredJson(text)
            if (nativeCalls.isNotEmpty() && parsed.toolCalls.isEmpty()) {
                return parsed.copy(toolCalls = nativeCalls, done = false)
            }
            parsed
        } catch (e: Exception) {
            AgentApiResponse("Failed to parse Gemini response: ${e.message}", emptyList(), true, rawBody)
        }
    }

    // --- Microsoft Foundry / Azure AI / Azure OpenAI ---

    private fun callAzure(
        config: AgentConfig,
        history: JsonArray,
        screenSummary: String,
        deviceSummary: String,
        memoryNotes: String,
        appLayoutMemory: String,
        screenshotBase64: String?,
        recentChanges: String = "",
        legacyMode: Boolean = false,
        forceCompletionTokens: Boolean = false,
        skipReasoningEffort: Boolean = false,
        skipTemperature: Boolean = false,
        isRetry: Boolean = false,
        onReplySentence: ((String) -> Unit)? = null
    ): AgentApiResponse {
        val rawEndpoint = config.workerUrl.trim().trimEnd('/')
        val apiKey = config.apiKey.trim()
        if (rawEndpoint.isEmpty() || apiKey.isEmpty()) {
            return AgentApiResponse(
                reply = "Set both Azure / Foundry Endpoint URL and API key in Jarvis → Config first.",
                toolCalls = emptyList(),
                done = true,
                rawError = "Missing Azure config"
            )
        }

        if (rawEndpoint.contains("/api/projects/")) {
            return AgentApiResponse(
                reply = "That's your Project endpoint. Use the 'Azure OpenAI endpoint' ending in /openai/v1 from Microsoft Foundry.",
                toolCalls = emptyList(),
                done = true,
                rawError = "Wrong Foundry URL: used /api/projects/ instead of /openai/v1"
            )
        }

        val model = config.model.trim().ifEmpty { LocalMemoryStore.DEFAULT_AZURE_MODEL }
        val url = when {
            rawEndpoint.contains("/chat/completions") -> rawEndpoint
            rawEndpoint.contains("/openai/v1") -> "$rawEndpoint/chat/completions"
            rawEndpoint.contains("openai.azure.com") ->
                "$rawEndpoint/openai/deployments/$model/chat/completions?api-version=2024-10-21"
            else -> "$rawEndpoint/models/chat/completions?api-version=2024-05-01-preview"
        }

        // Keep system message 100% STATIC so Foundry/Azure automatic prompt caching hits ($0.075/1M on gpt-5.4-mini!)
        val staticSystemPrompt = AgentPrompt.buildStaticSystemPrompt()
        val dynamicContext = AgentPrompt.buildDynamicContextBlock(
            screenSummary, deviceSummary, memoryNotes, appLayoutMemory, recentChanges
        )
        val messages = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("role", "system")
                addProperty("content", staticSystemPrompt)
            })
        }

        for (i in 0 until history.size()) {
            val msg = history.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val role = msg.get("role")?.asString ?: "user"
            val text = msg.get("content")?.asString.orEmpty()
            messages.add(JsonObject().apply {
                addProperty("role", role)
                addProperty("content", text)
            })
        }

        // Attach dynamic context (and optional screenshot) ONLY to the latest user turn
        val hasLastUser = messages.size() > 1 &&
            messages.get(messages.size() - 1).asJsonObject.get("role")?.asString == "user"
        if (hasLastUser) {
            val lastObj = messages.get(messages.size() - 1).asJsonObject
            val existing = lastObj.get("content")?.asString.orEmpty()
            val merged = "$existing\n\n$dynamicContext"
            if (!screenshotBase64.isNullOrBlank()) {
                val cleanB64 = screenshotBase64.replace(Regex("^data:image/\\w+;base64,"), "")
                lastObj.add("content", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("type", "text")
                        addProperty("text", merged)
                    })
                    add(JsonObject().apply {
                        addProperty("type", "image_url")
                        add("image_url", JsonObject().apply {
                            addProperty("url", "data:image/jpeg;base64,$cleanB64")
                        })
                    })
                })
            } else {
                lastObj.addProperty("content", merged)
            }
        } else {
            val userObj = JsonObject().apply {
                addProperty("role", "user")
                if (!screenshotBase64.isNullOrBlank()) {
                    val cleanB64 = screenshotBase64.replace(Regex("^data:image/\\w+;base64,"), "")
                    add("content", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("type", "text")
                            addProperty("text", dynamicContext)
                        })
                        add(JsonObject().apply {
                            addProperty("type", "image_url")
                            add("image_url", JsonObject().apply {
                                addProperty("url", "data:image/jpeg;base64,$cleanB64")
                            })
                        })
                    })
                } else {
                    addProperty("content", dynamicContext)
                }
            }
            messages.add(userObj)
        }

        val mLower = model.lowercase()
        val effectiveLegacy = legacyMode || model in azureLegacyTokenModels
        val effectiveForceCompletion = forceCompletionTokens || model in azureForceCompletionTokenModels
        val effectiveSkipReasoning = skipReasoningEffort || model in azureNoReasoningModels
        val effectiveSkipTemp = skipTemperature || model in azureNoTempModels
        val isModernModel = !effectiveLegacy &&
            (effectiveForceCompletion || Regex("^(gpt-5|gpt-6|o[134])").containsMatchIn(mLower))
        val desiredEffort = when (config.thinkingLevel.trim().lowercase()) {
            "low" -> "low"
            "medium" -> "medium"
            "high" -> "high"
            else -> "none"
        }

        val payload = JsonObject().apply {
            if (!url.contains("/deployments/")) {
                addProperty("model", model)
            }
            add("messages", messages)
            if (isModernModel) {
                addProperty("max_completion_tokens", 4096)
                if (!effectiveSkipReasoning) {
                    addProperty("reasoning_effort", desiredEffort)
                }
                if (desiredEffort == "none" && !effectiveSkipTemp) {
                    addProperty("temperature", 0.2)
                }
            } else {
                addProperty("max_tokens", 2048)
                if (!effectiveSkipTemp) {
                    addProperty("temperature", 0.2)
                }
            }
            add("response_format", JsonObject().apply { addProperty("type", "json_object") })
            if (onReplySentence != null && url.contains("/openai/v1")) {
                addProperty("stream", true)
                add("stream_options", JsonObject().apply { addProperty("include_usage", true) })
            }
        }

        val request = Request.Builder()
            .url(url)
            .header("api-key", apiKey)
            .post(gson.toJson(payload).toRequestBody(jsonMedia))
            .build()

        return try {
            val call = client.newCall(request)
            activeCall = call
            try {
                call.execute().use { resp ->
                    val contentType = resp.header("Content-Type").orEmpty()
                    if (resp.isSuccessful && onReplySentence != null && contentType.contains("text/event-stream", ignoreCase = true)) {
                        return parseAzureSse(resp, model, onReplySentence)
                    }
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractApiError(body) ?: body.take(220)
                        if (resp.code == 429 && context != null) {
                            GoalManager.pauseBackoff(context, 60, "HTTP 429 rate-limit/spend cap")
                        }
                        if (resp.code == 400 && (errMsg.contains("content management policy", true) || errMsg.contains("content filter", true))) {
                            DiagnosticLog.log("REQ", "Azure content filter blocked prompt/output — returning clean fallback")
                            return AgentApiResponse(
                                reply = "Azure's safety filter blocked that page's raw text. Let me summarize using a cleaner source or Reader Mode instead.",
                                toolCalls = emptyList(),
                                done = true,
                                rawError = "Azure content filter"
                            )
                        }
                        if (resp.code == 400) {
                            if (errMsg.contains("reasoning_effort", true) && !effectiveSkipReasoning) {
                                azureNoReasoningModels.add(model)
                                DiagnosticLog.log("REQ", "Azure model $model rejected reasoning_effort=$desiredEffort; remembering and retrying without it")
                                return callAzure(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, effectiveLegacy, effectiveForceCompletion, skipReasoningEffort = true, skipTemperature = effectiveSkipTemp, isRetry = isRetry)
                            }
                            if (errMsg.contains("temperature", true) && !effectiveSkipTemp) {
                                azureNoTempModels.add(model)
                                DiagnosticLog.log("REQ", "Azure model $model rejected temperature; remembering and retrying without it")
                                return callAzure(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, effectiveLegacy, effectiveForceCompletion, skipReasoningEffort = effectiveSkipReasoning, skipTemperature = true, isRetry = isRetry)
                            }
                            if (errMsg.contains("max_tokens", true) && !effectiveLegacy && !isModernModel) {
                                azureForceCompletionTokenModels.add(model)
                                azureNoReasoningModels.add(model)
                                azureNoTempModels.add(model)
                                DiagnosticLog.log("REQ", "Azure model $model rejected max_tokens; remembering max_completion_tokens")
                                return callAzure(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, legacyMode = false, forceCompletionTokens = true, skipReasoningEffort = true, skipTemperature = true, isRetry = isRetry)
                            }
                            if (errMsg.contains("max_completion_tokens", true) && !effectiveLegacy) {
                                azureLegacyTokenModels.add(model)
                                azureNoReasoningModels.add(model)
                                DiagnosticLog.log("REQ", "Azure model $model rejected max_completion_tokens; remembering legacy max_tokens")
                                return callAzure(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, legacyMode = true, forceCompletionTokens = false, skipReasoningEffort = true, skipTemperature = effectiveSkipTemp, isRetry = isRetry)
                            }
                        }
                        return AgentApiResponse("Azure AI HTTP ${resp.code}: $errMsg", emptyList(), true, body)
                    }
                    val root = JsonParser.parseString(body).asJsonObject
                    if (context != null && root.has("usage") && root.get("usage").isJsonObject) {
                        val u = root.getAsJsonObject("usage")
                        val inTok = u.get("prompt_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                        val completionTok = u.get("completion_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                        val cachedTok = u.getAsJsonObject("prompt_tokens_details")
                            ?.get("cached_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                        val thoughtTok = u.getAsJsonObject("completion_tokens_details")
                            ?.get("reasoning_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                        // OpenAI/Azure completion_tokens ALREADY includes reasoning_tokens — don't double-count!
                        val visibleOutTok = (completionTok - thoughtTok).coerceAtLeast(0)
                        val cost = TokenTracker.record(context, model, inTok, visibleOutTok, cachedTok, thoughtTok)
                        lastUsageLog = String.format(java.util.Locale.US, "in=%d cache=%d out=%d think=%d $%.5f", inTok, cachedTok, visibleOutTok, thoughtTok, cost)
                    }
                    val content = root.getAsJsonArray("choices")
                        ?.get(0)?.asJsonObject
                        ?.getAsJsonObject("message")
                        ?.get("content")?.asString.orEmpty()
                    AgentPrompt.extractStructuredJson(content)
                }
            } finally {
                if (activeCall === call) activeCall = null
            }
        } catch (e: Exception) {
            if (e is java.io.IOException && e.message?.contains("Canceled", true) == true) {
                AgentApiResponse("", emptyList(), true, "Cancelled")
            } else if (!isRetry && (e is java.net.UnknownHostException || e is java.net.SocketTimeoutException || e is java.net.ConnectException)) {
                DiagnosticLog.log("REQ", "Azure transient network error (${e.javaClass.simpleName}) — retrying once in 1.5s")
                try { Thread.sleep(1500L) } catch (_: InterruptedException) {}
                callAzure(config, history, screenSummary, deviceSummary, memoryNotes, appLayoutMemory, screenshotBase64, recentChanges, legacyMode, forceCompletionTokens, skipReasoningEffort, skipTemperature, isRetry = true)
            } else {
                AgentApiResponse("Could not reach Azure AI: ${e.message}", emptyList(), true, e.message)
            }
        }
    }

    // --- Cloudflare Worker (optional proxy/Workers AI) ---

    private fun callWorker(
        config: AgentConfig,
        history: JsonArray,
        screenSummary: String,
        deviceSummary: String,
        memoryNotes: String,
        appLayoutMemory: String,
        screenshotBase64: String?,
        recentChanges: String = ""
    ): AgentApiResponse {
        val baseUrl = config.workerUrl.trim().trimEnd('/')
        if (baseUrl.isEmpty()) {
            return AgentApiResponse(
                reply = "Set your Cloudflare Worker URL in Jarvis → Config first.",
                toolCalls = emptyList(),
                done = true,
                rawError = "Missing Worker URL"
            )
        }

        val payload = JsonObject().apply {
            addProperty("model", if (screenshotBase64 != null) config.visionModel else config.model)
            add("messages", history)
            addProperty("screen_context", screenSummary)
            addProperty("device_status", deviceSummary)
            addProperty("memory", memoryNotes)
            addProperty("app_layout_memory", appLayoutMemory)
            if (recentChanges.isNotBlank()) addProperty("recent_changes", recentChanges)
            if (screenshotBase64 != null) {
                addProperty("screenshot_base64", screenshotBase64)
            }
        }

        val endpoint = if (baseUrl.endsWith("/v1/agent")) baseUrl else "$baseUrl/v1/agent"
        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(gson.toJson(payload).toRequestBody(jsonMedia))
        if (config.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }

        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return AgentApiResponse(
                        reply = "Worker returned HTTP ${resp.code}: ${body.take(200)}",
                        toolCalls = emptyList(),
                        done = true,
                        rawError = body
                    )
                }
                AgentPrompt.extractStructuredJson(body)
            }
        } catch (e: Exception) {
            AgentApiResponse("Could not reach Worker: ${e.message}", emptyList(), true, e.message)
        }
    }

    /**
     * Queries the Google AI Studio `v1beta/models` endpoint so the user can pick
     * any model their own API key has access to (including preview/new models).
     * Returns a pair of (models, errorMessage). Each entry is Pair(modelId, displayName).
     */
    suspend fun fetchGeminiModels(apiKey: String): Pair<List<Pair<String, String>>, String?> =
        withContext(Dispatchers.IO) {
            val key = apiKey.trim()
            if (key.isEmpty()) return@withContext emptyList<Pair<String, String>>() to "Enter your API key first."
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200")
                .header("x-goog-api-key", key)
                .get()
                .build()
            try {
                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val err = extractApiError(body) ?: "HTTP ${resp.code}"
                        return@withContext emptyList<Pair<String, String>>() to err
                    }
                    val root = JsonParser.parseString(body).asJsonObject
                    val arr = root.getAsJsonArray("models") ?: return@withContext emptyList<Pair<String, String>>() to "No models returned."
                    val out = mutableListOf<Pair<String, String>>()
                    for (el in arr) {
                        val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val methods = obj.getAsJsonArray("supportedGenerationMethods")
                        val canGenerate = methods?.any { it.asString == "generateContent" } == true
                        if (!canGenerate) continue
                        val id = obj.get("name")?.asString?.removePrefix("models/")?.trim().orEmpty()
                        if (id.isEmpty()) continue
                        val display = obj.get("displayName")?.asString?.trim().orEmpty().ifEmpty { id }
                        out.add(id to display)
                    }
                    out.sortedBy { it.first } to null
                }
            } catch (e: Exception) {
                emptyList<Pair<String, String>>() to (e.message ?: "Network error")
            }
        }

    private fun extractApiError(body: String): String? {
        return try {
            val root = JsonParser.parseString(body).asJsonObject
            root.getAsJsonObject("error")?.get("message")?.asString
                ?: root.get("error")?.asString
        } catch (_: Exception) {
            null
        }
    }

    /**
     * #7 Parses Azure OpenAI SSE stream, extracts the JSON `"reply"` field sentence-by-sentence
     * in real time, and invokes [onReplySentence] so Azure Neural TTS speaks immediately!
     */
    private fun parseAzureSse(
        resp: okhttp3.Response,
        model: String,
        onReplySentence: (String) -> Unit
    ): AgentApiResponse {
        val fullJson = StringBuilder()
        var emittedUpTo = 0
        var replyClosed = false
        var lastUsageObj: JsonObject? = null
        val source = resp.body?.source() ?: return AgentApiResponse("Empty SSE stream", emptyList(), true, "empty stream")

        val replyStartRegex = Regex("\"reply\"\\s*:\\s*\"")

        fun flushSentences(flushAll: Boolean) {
            if (replyClosed) return
            val s = fullJson.toString()
            val m = replyStartRegex.find(s) ?: return
            val start = m.range.last + 1
            val sb = StringBuilder()
            var i = start
            var escaped = false
            var ended = false
            while (i < s.length) {
                val ch = s[i]
                if (escaped) {
                    when (ch) {
                        'n' -> sb.append(' ')
                        'r' -> {}
                        't' -> sb.append(' ')
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        else -> sb.append(ch)
                    }
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    ended = true
                    break
                } else {
                    sb.append(ch)
                }
                i++
            }
            val decoded = sb.toString()
            if (decoded.length <= emittedUpTo) {
                if (ended) replyClosed = true
                return
            }
            val unseen = decoded.substring(emittedUpTo)
            if (ended || flushAll) {
                val tail = unseen.trim()
                if (tail.isNotEmpty()) onReplySentence(tail)
                emittedUpTo = decoded.length
                replyClosed = true
                return
            }
            // Emit complete sentence boundaries (. ! ? followed by whitespace)
            val sentEnd = Regex("[.!?]\\s+").findAll(unseen).lastOrNull()
            if (sentEnd != null) {
                val cut = sentEnd.range.last + 1
                val chunk = unseen.substring(0, cut).trim()
                if (chunk.length >= 6) {
                    onReplySentence(chunk)
                    emittedUpTo += cut
                }
            }
        }

        while (!source.exhausted()) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload == "[DONE]") break
            if (payload.isEmpty()) continue
            try {
                val obj = JsonParser.parseString(payload).asJsonObject
                if (obj.has("usage") && obj.get("usage").isJsonObject) {
                    lastUsageObj = obj.getAsJsonObject("usage")
                }
                val choices = obj.getAsJsonArray("choices")
                if (choices != null && choices.size() > 0) {
                    val delta = choices.get(0).asJsonObject.getAsJsonObject("delta")
                    val piece = delta?.get("content")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                    if (piece.isNotEmpty()) {
                        fullJson.append(piece)
                        flushSentences(flushAll = false)
                    }
                }
            } catch (_: Exception) {
            }
        }
        flushSentences(flushAll = true)

        if (context != null && lastUsageObj != null) {
            val u = lastUsageObj!!
            val inTok = u.get("prompt_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val completionTok = u.get("completion_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val cachedTok = u.getAsJsonObject("prompt_tokens_details")
                ?.get("cached_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val thoughtTok = u.getAsJsonObject("completion_tokens_details")
                ?.get("reasoning_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val visibleOutTok = (completionTok - thoughtTok).coerceAtLeast(0)
            val cost = TokenTracker.record(context, model, inTok, visibleOutTok, cachedTok, thoughtTok)
            lastUsageLog = String.format(java.util.Locale.US, "in=%d cache=%d out=%d think=%d $%.5f sse", inTok, cachedTok, visibleOutTok, thoughtTok, cost)
        }
        return AgentPrompt.extractStructuredJson(fullJson.toString())
    }
}
