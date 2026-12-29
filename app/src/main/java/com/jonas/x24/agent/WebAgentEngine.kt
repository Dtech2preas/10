package com.jonas.x24.agent

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.jonas.x24.WebAgentActivity
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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

data class WebRecipeStep(
    val action: String, // "fill" | "click" | "submit" | "extract"
    val target: String,
    val value: String = ""
)

/**
 * Smart Web Agent v3 (derived from Dtech2preas/webview-apps):
 *  - #2 Multi-tab headless WebView pool (3 slots, per-tab Mutex for true parallel fetches)
 *  - #3 Auto-follow subpage links (/contact, /about, /hours, /pricing) in one step
 *  - #4 Saved Web Recipes in BrainStore (selector sequences for ~1s $0 repeat tasks)
 *  - #5 Clean Reader Mode (strips menus/ads/footers, cuts tokens ~60%)
 *  - #6 Screenshot-on-WebView proof saved cleanly with timestamps
 *  - Standing zero-token webpage change watchers (battery/thermal throttled!)
 *  - Strictly hands CAPTCHAs & logins to the user via WebAgentActivity (never bypasses!)
 */
object WebAgentEngine {

    private const val PREFS = "jarvis_web_agent_prefs"
    private const val KEY_WATCHES = "web_watches_json"
    private const val KEY_LAST_WATCH_RUN = "last_web_watch_run"
    private const val POOL_SIZE = 3

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tabMutexes = Array(POOL_SIZE) { Mutex() }
    private val tabWebViews = arrayOfNulls<WebView>(POOL_SIZE)
    private val tabUrls = Array(POOL_SIZE) { "" }
    private val gson = Gson()
    private var cachedJs: String? = null
    @Volatile var lastUrl: String = ""
        private set
    @Volatile var lastTab: Int = 0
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
    private fun getOrCreateWebView(context: Context, tab: Int): WebView {
        val idx = tab.coerceIn(0, POOL_SIZE - 1)
        tabWebViews[idx]?.let { return it }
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
        wv.layout(0, 0, 1080, 1920)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        tabWebViews[idx] = wv
        return wv
    }

    private fun normalizeUrl(raw: String): String {
        val t = raw.trim()
        return when {
            t.startsWith("https://", ignoreCase = true) -> t
            // Android 15 blocks cleartext http:// by default — auto-upgrade to https://
            t.startsWith("http://", ignoreCase = true) -> "https://" + t.substring(7)
            else -> "https://$t"
        }
    }

    private suspend fun ensureInjected(context: Context, wv: WebView) {
        val ready = evalJs(wv, "typeof window.JarvisWebAgent === 'object' ? '1' : '0'")
        if (ready == "1") return
        val js = loadAgentJs(context)
        if (js.isBlank()) return
        evalJs(wv, js)
    }

    private suspend fun waitForHydratedInspect(
        context: Context,
        wv: WebView,
        maxWaitMs: Long = 4_500L,
        readerMode: Boolean = false
    ): String {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var bestRaw = ""
        val fn = if (readerMode) "readerText()" else "inspect()"
        while (true) {
            ensureInjected(context, wv)
            val raw = evalJs(wv, "typeof window.JarvisWebAgent === 'object' ? window.JarvisWebAgent.$fn : '{\"state\":\"loading\",\"textLen\":0}'")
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

    private suspend fun loadUrl(context: Context, tab: Int, url: String, timeoutMs: Long = 20_000L): Pair<Boolean, String> =
        withContext(Dispatchers.Main) {
            val clean = normalizeUrl(url)
            val wv = getOrCreateWebView(context, tab)
            val done = CompletableDeferred<Pair<Boolean, String>>()
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                    if (!done.isCompleted) {
                        val finalUrl = finishedUrl ?: clean
                        tabUrls[tab] = finalUrl
                        lastUrl = finalUrl
                        lastTab = tab
                        done.complete(true to finalUrl)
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
        val clean = normalizeUrl(target)
        lastUrl = clean
        val intent = Intent(context.applicationContext, WebAgentActivity::class.java).apply {
            putExtra(WebAgentActivity.EXTRA_URL, clean)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.applicationContext.startActivity(intent)
        return "Opened $clean in Jarvis Web Agent (cookies shared with background checks)."
    }

    private fun pickFreeTab(requested: Int): Int {
        if (requested in 0 until POOL_SIZE) return requested
        val free = (0 until POOL_SIZE).firstOrNull { !tabMutexes[it].isLocked }
        return free ?: ((lastTab + 1) % POOL_SIZE)
    }

    suspend fun openAndInspect(context: Context, url: String, tab: Int = -1): String {
        val slot = pickFreeTab(tab)
        return tabMutexes[slot].withLock {
            val (ok, info) = loadUrl(context, slot, url)
            if (!ok) return@withLock info
            val wv = withContext(Dispatchers.Main) { getOrCreateWebView(context, slot) }
            val raw = waitForHydratedInspect(context, wv)
            "[Tab $slot]\n${formatInspection(raw)}"
        }
    }

    /** #2 Parallel multi-tab inspection (up to 3 URLs simultaneously!). */
    suspend fun openBatch(context: Context, urls: List<String>): String = coroutineScope {
        val cleanList = urls.map { it.trim() }.filter { it.isNotBlank() }.take(POOL_SIZE)
        if (cleanList.isEmpty()) return@coroutineScope "No URLs provided."
        val results = cleanList.mapIndexed { idx, u ->
            async {
                tabMutexes[idx].withLock {
                    val (ok, info) = loadUrl(context, idx, u, timeoutMs = 16_000L)
                    if (!ok) return@withLock "=== TAB $idx ERROR: $info ==="
                    val wv = withContext(Dispatchers.Main) { getOrCreateWebView(context, idx) }
                    val raw = waitForHydratedInspect(context, wv, maxWaitMs = 3_800L, readerMode = true)
                    formatReader(raw, tab = idx, maxChars = 1800)
                }
            }
        }.awaitAll()
        results.joinToString("\n\n")
    }

    suspend fun readCurrent(context: Context, url: String = "", tab: Int = -1): String {
        val slot = if (tab in 0 until POOL_SIZE) tab else lastTab
        return tabMutexes[slot].withLock {
            if (url.isNotBlank()) {
                val (ok, info) = loadUrl(context, slot, url)
                if (!ok) return@withLock info
            }
            val wv = withContext(Dispatchers.Main) { tabWebViews[slot] }
                ?: return@withLock "No active web page loaded. Call web_open first."
            formatInspection(waitForHydratedInspect(context, wv))
        }
    }

    /**
     * #3 + #5 Reader Mode with optional auto-follow of /contact, /about, /hours, /pricing subpages!
     */
    suspend fun readClean(context: Context, url: String = "", autoFollow: Boolean = false, hints: String = ""): String {
        val slot = lastTab
        return tabMutexes[slot].withLock {
            if (url.isNotBlank()) {
                val (ok, info) = loadUrl(context, slot, url)
                if (!ok) return@withLock info
            }
            val wv = withContext(Dispatchers.Main) { tabWebViews[slot] }
                ?: return@withLock "No active web page loaded. Call web_open first."
            val mainRaw = waitForHydratedInspect(context, wv, readerMode = true)
            val mainOut = formatReader(mainRaw, tab = slot, maxChars = 3200)
            if (!autoFollow) return@withLock mainOut

            val subLinks = extractSubLinks(mainRaw, hints)
            if (subLinks.isEmpty()) return@withLock mainOut
            val extraOut = StringBuilder()
            for ((lbl, href) in subLinks.take(2)) {
                val (ok, _) = loadUrl(context, slot, href, timeoutMs = 12_000L)
                if (!ok) continue
                val subRaw = waitForHydratedInspect(context, wv, maxWaitMs = 3_200L, readerMode = true)
                extraOut.append("\n\n--- AUTO-FOLLOWED SUBPAGE: $lbl ($href) ---\n")
                extraOut.append(formatReader(subRaw, tab = slot, maxChars = 1600))
            }
            mainOut + extraOut.toString()
        }
    }

    private fun extractSubLinks(rawJson: String, hints: String): List<Pair<String, String>> {
        return try {
            val obj = JsonParser.parseString(rawJson).asJsonObject
            val arr = obj.getAsJsonArray("subLinks") ?: return emptyList()
            val hintTokens = hints.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }
            val all = arr.mapNotNull { el ->
                val o = el.asJsonObject
                val l = o.get("label")?.asString.orEmpty()
                val h = o.get("href")?.asString.orEmpty()
                if (h.startsWith("http")) l to h else null
            }
            if (hintTokens.isEmpty()) all
            else all.sortedByDescending { (l, h) ->
                val hay = "${l.lowercase()} ${h.lowercase()}"
                hintTokens.count { hay.contains(it) }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun act(context: Context, target: String, action: String, value: String = "", tab: Int = -1): String {
        val slot = if (tab in 0 until POOL_SIZE) tab else lastTab
        return tabMutexes[slot].withLock {
            val wv = withContext(Dispatchers.Main) { tabWebViews[slot] }
                ?: return@withLock "No active web page loaded. Call web_open first."
            ensureInjected(context, wv)
            val tJson = gson.toJson(target)
            val aJson = gson.toJson(action.lowercase())
            val vJson = gson.toJson(value)
            val raw = evalJs(wv, "window.JarvisWebAgent.act($tJson, $aJson, $vJson)")
            if (action.equals("click", true) || action.equals("submit", true)) {
                delay(1200L)
                val after = formatInspection(waitForHydratedInspect(context, wv, maxWaitMs = 3_500L))
                val proofNote = if (action.equals("submit", true)) {
                    val (_, pMsg) = captureProofInternal(context, wv, "submit")
                    "\n[Proof: $pMsg]"
                } else ""
                "Action: $raw$proofNote\n\n$after"
            } else {
                raw
            }
        }
    }

    /** #6 Captures a timestamped PNG proof screenshot of the active WebView. */
    suspend fun captureProof(context: Context, label: String = "proof", tab: Int = -1): String {
        val slot = if (tab in 0 until POOL_SIZE) tab else lastTab
        return tabMutexes[slot].withLock {
            val wv = withContext(Dispatchers.Main) { tabWebViews[slot] }
                ?: return@withLock "No active web page loaded. Call web_open first."
            val (_, msg) = captureProofInternal(context, wv, label)
            msg
        }
    }

    private suspend fun captureProofInternal(context: Context, wv: WebView, label: String): Pair<Boolean, String> =
        withContext(Dispatchers.Main) {
            try {
                val w = wv.width.coerceAtLeast(1080)
                val h = wv.height.coerceAtLeast(1920)
                wv.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
                )
                wv.layout(0, 0, w, h)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                wv.draw(canvas)

                val safe = label.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "web" }
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "jarvis_${safe}_$ts.png"

                withContext(Dispatchers.IO) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val cv = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/JarvisProofs")
                        }
                        val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), cv)
                        if (uri != null) {
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                bmp.compress(Bitmap.CompressFormat.PNG, 92, out)
                            }
                            bmp.recycle()
                            return@withContext true to "Saved proof screenshot: Documents/JarvisProofs/$fileName"
                        }
                    }
                    val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "JarvisProofs").apply { mkdirs() }
                    val file = File(dir, fileName)
                    FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
                    bmp.recycle()
                    true to "Saved proof screenshot: ${file.absolutePath}"
                }
            } catch (e: Exception) {
                false to "Proof screenshot failed: ${e.message}"
            }
        }

    /** #4 Saved Web Recipes (cached selector sequence in BrainStore for ~$0 instant replay). */
    fun saveRecipe(context: Context, name: String, url: String, stepsJson: String): String {
        val cleanName = name.trim()
        val cleanUrl = normalizeUrl(url)
        if (cleanName.isEmpty() || cleanUrl.isEmpty() || stepsJson.isBlank()) {
            return "Need name, url, and steps_json (array of {action,target,value})."
        }
        val host = try { Uri.parse(cleanUrl).host.orEmpty() } catch (_: Exception) { "" }
        val payload = gson.toJson(mapOf("url" to cleanUrl, "steps_json" to stepsJson))
        val id = BrainStore.get(context).addRecipe(
            name = cleanName,
            triggerText = "web:$host",
            steps = payload,
            appPkg = "web:$host"
        )
        return if (id > 0) "Saved web recipe #$id '$cleanName' for $host." else "Failed to save web recipe."
    }

    suspend fun runRecipe(context: Context, name: String): String {
        val recipe = BrainStore.get(context).listRecipes(100)
            .firstOrNull { it.appPkg.startsWith("web:") && it.name.equals(name.trim(), ignoreCase = true) }
            ?: return "Web recipe '$name' not found."
        return try {
            val outer = JsonParser.parseString(recipe.steps).asJsonObject
            val url = outer.get("url")?.asString.orEmpty()
            val stepsArr = JsonParser.parseString(outer.get("steps_json")?.asString ?: "[]").asJsonArray
            val slot = pickFreeTab(-1)
            tabMutexes[slot].withLock {
                val (ok, info) = loadUrl(context, slot, url)
                if (!ok) return@withLock info
                val wv = withContext(Dispatchers.Main) { getOrCreateWebView(context, slot) }
                waitForHydratedInspect(context, wv, maxWaitMs = 3_500L)
                val log = StringBuilder("Ran web recipe '${recipe.name}' on $url:\n")
                for (el in stepsArr) {
                    val o = el.asJsonObject
                    val act = o.get("action")?.asString.orEmpty()
                    val tgt = o.get("target")?.asString.orEmpty()
                    val valStr = o.get("value")?.asString.orEmpty()
                    val res = evalJs(wv, "window.JarvisWebAgent.act(${gson.toJson(tgt)}, ${gson.toJson(act)}, ${gson.toJson(valStr)})")
                    log.append("• $act($tgt): $res\n")
                    if (act == "click" || act == "submit") {
                        delay(1000L)
                        waitForHydratedInspect(context, wv, maxWaitMs = 3_000L)
                    }
                }
                log.append("\n").append(formatReader(waitForHydratedInspect(context, wv, readerMode = true), slot, 2000))
                log.toString()
            }
        } catch (e: Exception) {
            "Web recipe error: ${e.message}"
        }
    }

    suspend fun extractPoints(context: Context, url: String, pointsJson: String): String {
        val slot = lastTab
        return tabMutexes[slot].withLock {
            if (url.isNotBlank()) {
                val (ok, info) = loadUrl(context, slot, url)
                if (!ok) return@withLock info
            }
            val wv = withContext(Dispatchers.Main) { tabWebViews[slot] }
                ?: return@withLock "No active web page loaded. Call web_open first."
            waitForHydratedInspect(context, wv, maxWaitMs = 3_000L)
            ensureInjected(context, wv)
            evalJs(wv, "window.JarvisWebAgent.extractPoints($pointsJson)")
        }
    }

    suspend fun verify(context: Context, successKwJson: String, failKwJson: String): String {
        val slot = lastTab
        return tabMutexes[slot].withLock {
            val wv = withContext(Dispatchers.Main) { tabWebViews[slot] }
                ?: return@withLock "No active web page loaded."
            ensureInjected(context, wv)
            evalJs(wv, "window.JarvisWebAgent.verify($successKwJson, $failKwJson)")
        }
    }

    private fun formatReader(rawJson: String, tab: Int, maxChars: Int = 3600): String {
        return try {
            val obj = JsonParser.parseString(rawJson).asJsonObject
            val state = obj.get("state")?.asString.orEmpty()
            val title = obj.get("title")?.asString.orEmpty()
            val url = obj.get("url")?.asString.orEmpty()
            val text = obj.get("text")?.asString.orEmpty().take(maxChars)
            val subs = obj.getAsJsonArray("subLinks")?.toString().orEmpty().take(500)
            val alert = stateAlert(state)
            "=== READER [Tab $tab] ($state) ===\nTitle: $title\nURL: $url$alert\n\n$text" +
                if (subs.isNotBlank() && subs != "[]") "\n\nSUBPAGES: $subs" else ""
        } catch (_: Exception) {
            rawJson.take(maxChars)
        }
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
            "=== WEB AGENT ($state) ===\nTitle: $title\nURL: $url${stateAlert(state)}\n\nTEXT:\n$text\n\nINPUTS: $inputs\n\nACTIONS: $actions"
        } catch (_: Exception) {
            rawJson.take(3000)
        }
    }

    private fun stateAlert(state: String): String = when (state) {
        "challenge" -> "\n[CHALLENGE/CAPTCHA DETECTED — do NOT bypass! Call web_show so the user can complete it directly.]"
        "login_required" -> "\n[LOGIN REQUIRED — call web_show so the user signs in directly; cookies will persist!]"
        "rate_limit" -> "\n[RATE LIMITED — back off and inform the user.]"
        else -> ""
    }

    // --- Standing Zero-Token Webpage Change Watchers ---

    fun addWatch(context: Context, url: String, label: String): String {
        val clean = normalizeUrl(url)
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

    suspend fun maybeCheckWatches(context: Context): String? {
        val slot = POOL_SIZE - 1 // Dedicate last tab slot to background watchers so interactive tabs stay untouched!
        return tabMutexes[slot].withLock {
            val list = loadWatches(context).toMutableList()
            if (list.isEmpty()) return@withLock null
            val p = prefs(context)
            val now = System.currentTimeMillis()
            val minIntervalMs = BatteryThrottle.getWebWatchIntervalMs(context)
            if ((now - p.getLong(KEY_LAST_WATCH_RUN, 0L)) < minIntervalMs) return@withLock null
            p.edit().putLong(KEY_LAST_WATCH_RUN, now).apply()

            var changedMsg: String? = null
            for (i in list.indices) {
                val entry = list[i]
                val (ok, _) = loadUrl(context, slot, entry.url, timeoutMs = 15_000L)
                if (!ok) continue
                val wv = withContext(Dispatchers.Main) { tabWebViews[slot] } ?: continue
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
    }

    fun destroy() {
        mainHandler.post {
            for (i in tabWebViews.indices) {
                try { tabWebViews[i]?.destroy() } catch (_: Exception) {}
                tabWebViews[i] = null
            }
        }
    }
}
