package com.jonas.x24.agent

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.jonas.x24.WebAgentActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class WebWatchEntry(
    val url: String,
    val label: String,
    val lastHash: String = "",
    val lastCheckedMs: Long = 0L
)

/**
 * Built-in Smart Web Agent powered by the user's webview-apps architecture:
 *  - Shadow-DOM piercing + stable CSS selector mapping (recorder.js / replayer.js)
 *  - Structured DOM extraction & page state verifier (verifier.js)
 *  - Shared CookieManager between invisible background WebView and visible WebAgentActivity
 *  - Standing zero-token webpage change watchers
 *  - Strictly pauses and hands CAPTCHAs / logins to the user via WebAgentActivity (never bypasses!)
 */
object WebAgentEngine {

    private const val PREFS = "jarvis_web_agent_prefs"
    private const val KEY_WATCHES = "web_watches_json"
    private const val KEY_LAST_WATCH_RUN = "last_web_watch_run"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val webMutex = Mutex()
    private val gson = Gson()
    private var cachedJs: String? = null
    private var headlessWebView: WebView? = null
    @Volatile var lastUrl: String = ""
        private set

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun loadAgentJs(context: Context): String {
        cachedJs?.let { return it }
        return try {
            context.assets.open("jarvis_web_agent.js").bufferedReader().use { it.readText() }.also {
                cachedJs = it
            }
        } catch (_: Exception) {
            ""
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun getOrCreateWebView(context: Context): WebView {
        headlessWebView?.let { return it }
        val appCtx = context.applicationContext
        val wv = WebView(appCtx)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = false
            blockNetworkImage = true
            userAgentString = "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        headlessWebView = wv
        return wv
    }

    private suspend fun ensureInjected(context: Context, wv: WebView) {
        val ready = evalJs(wv, "typeof window.JarvisWebAgent === 'object' ? '1' : '0'")
        if (ready == "1") return
        val js = loadAgentJs(context)
        if (js.isBlank()) return
        evalJs(wv, js)
    }

    /**
     * Waits up to maxWaitMs after onPageFinished for JS-rendered SPAs / Google Search results
     * to actually hydrate (`readyState === 'complete'` AND meaningful body text).
     */
    private suspend fun waitForHydratedInspect(context: Context, wv: WebView, maxWaitMs: Long = 4_500L): String {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var bestRaw = ""
        while (true) {
            ensureInjected(context, wv)
            val raw = evalJs(wv, "typeof window.JarvisWebAgent === 'object' ? window.JarvisWebAgent.inspect() : '{\"state\":\"loading\",\"textLen\":0}'")
            bestRaw = raw
            try {
                val obj = JsonParser.parseString(raw).asJsonObject
                val st = obj.get("state")?.asString.orEmpty()
                val textLen = obj.get("textLen")?.asInt ?: 0
                if (st in setOf("challenge", "login_required", "rate_limit")) return raw
                if (st == "ready" && textLen >= 180) return raw
            } catch (_: Exception) {
            }
            if (System.currentTimeMillis() >= deadline) return bestRaw
            delay(350L)
        }
    }

    private suspend fun evalJs(wv: WebView, script: String): String = withContext(Dispatchers.Main) {
        val def = CompletableDeferred<String>()
        try {
            wv.evaluateJavascript(script) { value ->
                def.complete(decodeJsString(value))
            }
        } catch (e: Exception) {
            def.complete("{\"ok\":false,\"error\":\"${e.message}\"}")
        }
        withTimeoutOrNull(8_000L) { def.await() } ?: "{\"ok\":false,\"error\":\"JS timeout\"}"
    }

    private fun decodeJsString(raw: String?): String {
        if (raw == null || raw == "null") return ""
        return try {
            JsonParser.parseString(raw).asString
        } catch (_: Exception) {
            raw
        }
    }

    private suspend fun loadUrl(context: Context, url: String, timeoutMs: Long = 20_000L): Pair<Boolean, String> =
        withContext(Dispatchers.Main) {
            val clean = if (url.startsWith("http://") || url.startsWith("https://")) url.trim() else "https://${url.trim()}"
            val wv = getOrCreateWebView(context)
            val done = CompletableDeferred<Pair<Boolean, String>>()
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                    if (!done.isCompleted) {
                        lastUrl = finishedUrl ?: clean
                        done.complete(true to (finishedUrl ?: clean))
                    }
                }
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
            }
            wv.loadUrl(clean)
            withTimeoutOrNull(timeoutMs) { done.await() } ?: (false to "Timed out loading $clean")
        }

    fun openVisible(context: Context, url: String = ""): String {
        val target = url.trim().ifBlank { lastUrl }
        if (target.isBlank()) return "No URL to display yet."
        val clean = if (target.startsWith("http://") || target.startsWith("https://")) target else "https://$target"
        lastUrl = clean
        val intent = Intent(context.applicationContext, WebAgentActivity::class.java).apply {
            putExtra(WebAgentActivity.EXTRA_URL, clean)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.applicationContext.startActivity(intent)
        return "Opened $clean in Jarvis Web Agent (cookies shared with background checks)."
    }

    suspend fun openAndInspect(context: Context, url: String): String = webMutex.withLock {
        val (ok, info) = loadUrl(context, url)
        if (!ok) return@withLock info
        val wv = withContext(Dispatchers.Main) { getOrCreateWebView(context) }
        val raw = waitForHydratedInspect(context, wv)
        formatInspection(raw)
    }

    suspend fun readCurrent(context: Context, url: String = ""): String = webMutex.withLock {
        if (url.isNotBlank()) {
            val (ok, info) = loadUrl(context, url)
            if (!ok) return@withLock info
        }
        val wv = withContext(Dispatchers.Main) { headlessWebView }
            ?: return@withLock "No active web page loaded. Call web_open first."
        formatInspection(waitForHydratedInspect(context, wv))
    }

    suspend fun act(context: Context, target: String, action: String, value: String = ""): String = webMutex.withLock {
        val wv = withContext(Dispatchers.Main) { headlessWebView }
            ?: return@withLock "No active web page loaded. Call web_open first."
        ensureInjected(context, wv)
        val tJson = gson.toJson(target)
        val aJson = gson.toJson(action.lowercase())
        val vJson = gson.toJson(value)
        val raw = evalJs(wv, "window.JarvisWebAgent.act($tJson, $aJson, $vJson)")
        if (action.equals("click", true) || action.equals("submit", true)) {
            delay(1200L)
            val after = formatInspection(waitForHydratedInspect(context, wv, maxWaitMs = 3_500L))
            "Action: $raw\n\n$after"
        } else {
            raw
        }
    }

    suspend fun extractPoints(context: Context, url: String, pointsJson: String): String = webMutex.withLock {
        if (url.isNotBlank()) {
            val (ok, info) = loadUrl(context, url)
            if (!ok) return@withLock info
        }
        val wv = withContext(Dispatchers.Main) { headlessWebView }
            ?: return@withLock "No active web page loaded. Call web_open first."
        waitForHydratedInspect(context, wv, maxWaitMs = 3_000L)
        ensureInjected(context, wv)
        evalJs(wv, "window.JarvisWebAgent.extractPoints($pointsJson)")
    }

    suspend fun verify(context: Context, successKwJson: String, failKwJson: String): String = webMutex.withLock {
        val wv = withContext(Dispatchers.Main) { headlessWebView }
            ?: return@withLock "No active web page loaded."
        ensureInjected(context, wv)
        evalJs(wv, "window.JarvisWebAgent.verify($successKwJson, $failKwJson)")
    }

    private fun formatInspection(rawJson: String): String {
        return try {
            val obj = JsonParser.parseString(rawJson).asJsonObject
            val state = obj.get("state")?.asString.orEmpty()
            val title = obj.get("title")?.asString.orEmpty()
            val url = obj.get("url")?.asString.orEmpty()
            val text = obj.get("text")?.asString.orEmpty().take(3600)
            val inputs = obj.getAsJsonArray("inputs")?.toString().orEmpty().take(900)
            val actions = obj.getAsJsonArray("actions")?.toString().orEmpty().take(2000)
            val alert = when (state) {
                "challenge" -> "\n[CHALLENGE/CAPTCHA DETECTED — do NOT bypass! Call web_show so the user can complete it directly.]"
                "login_required" -> "\n[LOGIN REQUIRED — call web_show so the user signs in directly; cookies will persist!]"
                "rate_limit" -> "\n[RATE LIMITED — back off and inform the user.]"
                else -> ""
            }
            "=== WEB AGENT ($state) ===\nTitle: $title\nURL: $url$alert\n\nTEXT:\n$text\n\nINPUTS: $inputs\n\nACTIONS: $actions"
        } catch (_: Exception) {
            rawJson.take(3000)
        }
    }

    // --- Standing Zero-Token Webpage Change Watchers ---

    fun addWatch(context: Context, url: String, label: String): String {
        val clean = if (url.startsWith("http://") || url.startsWith("https://")) url.trim() else "https://${url.trim()}"
        val list = loadWatches(context).toMutableList()
        list.removeAll { it.url.equals(clean, ignoreCase = true) }
        list.add(WebWatchEntry(clean, label.ifBlank { clean.removePrefix("https://").take(35) }))
        saveWatches(context, list)
        return "Watching webpage '${label.ifBlank { clean }}' for updates."
    }

    fun removeWatch(context: Context, url: String): String {
        val list = loadWatches(context).toMutableList()
        if (url.isBlank()) {
            saveWatches(context, emptyList())
            return "Cleared all webpage watchers."
        }
        val removed = list.removeAll { it.url.contains(url.trim(), ignoreCase = true) || it.label.contains(url.trim(), ignoreCase = true) }
        saveWatches(context, list)
        return if (removed) "Stopped watching '$url'." else "No webpage watcher matched '$url'."
    }

    fun loadWatches(context: Context): List<WebWatchEntry> {
        val raw = prefs(context).getString(KEY_WATCHES, "[]") ?: "[]"
        return try {
            val type = object : TypeToken<List<WebWatchEntry>>() {}.type
            gson.fromJson(raw, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveWatches(context: Context, list: List<WebWatchEntry>) {
        prefs(context).edit().putString(KEY_WATCHES, gson.toJson(list)).apply()
    }

    suspend fun maybeCheckWatches(context: Context): String? = webMutex.withLock {
        val list = loadWatches(context).toMutableList()
        if (list.isEmpty()) return@withLock null
        val p = prefs(context)
        val now = System.currentTimeMillis()
        if ((now - p.getLong(KEY_LAST_WATCH_RUN, 0L)) < 15 * 60_000L) return@withLock null
        p.edit().putLong(KEY_LAST_WATCH_RUN, now).apply()

        var changedMsg: String? = null
        for (i in list.indices) {
            val entry = list[i]
            val (ok, _) = loadUrl(context, entry.url, timeoutMs = 15_000L)
            if (!ok) continue
            val wv = withContext(Dispatchers.Main) { headlessWebView } ?: continue
            waitForHydratedInspect(context, wv, maxWaitMs = 3_000L)
            ensureInjected(context, wv)
            val raw = evalJs(wv, "window.JarvisWebAgent.textHash()")
            try {
                val obj = JsonParser.parseString(raw).asJsonObject
                val st = obj.get("state")?.asString.orEmpty()
                if (st == "challenge" || st == "login_required") continue
                val h = obj.get("hash")?.asString.orEmpty()
                if (entry.lastHash.isNotEmpty() && h.isNotEmpty() && h != entry.lastHash) {
                    changedMsg = "Heads up — your watched page '${entry.label}' just updated."
                }
                list[i] = entry.copy(lastHash = h, lastCheckedMs = now)
            } catch (_: Exception) {
            }
        }
        saveWatches(context, list)
        changedMsg
    }

    fun destroy() {
        mainHandler.post {
            try { headlessWebView?.destroy() } catch (_: Exception) {}
            headlessWebView = null
        }
    }
}
