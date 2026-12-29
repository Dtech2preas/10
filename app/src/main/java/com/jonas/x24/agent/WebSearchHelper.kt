package com.jonas.x24.agent

import android.text.Html
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

data class SearchHit(
    val title: String,
    val url: String,
    val snippet: String
)

/**
 * #1 Built-in fast web_search helper (DuckDuckGo HTML -> Bing HTML fallback).
 * Returns clean top 8 titles + snippets + direct URLs in ~400-700ms with zero
 * JS rendering overhead and minimal CAPTCHA friction.
 */
object WebSearchHelper {

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private const val UA =
        "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    suspend fun search(query: String, maxResults: Int = 8): String = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext "Empty search query."
        val started = System.currentTimeMillis()
        val ddgHits = searchDuckDuckGoHtml(q, maxResults)
        if (ddgHits.isNotEmpty()) {
            val ms = System.currentTimeMillis() - started
            return@withContext formatResults(q, "DuckDuckGo", ms, ddgHits)
        }
        val bingHits = searchBingHtml(q, maxResults)
        val ms = System.currentTimeMillis() - started
        if (bingHits.isNotEmpty()) {
            return@withContext formatResults(q, "Bing", ms, bingHits)
        }
        "No instant search hits found for \"$q\" (${ms}ms). Try web_open with a direct URL or search_app(\"web\", \"$q\")."
    }

    private fun searchDuckDuckGoHtml(query: String, limit: Int): List<SearchHit> {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val req = Request.Builder()
                .url("https://html.duckduckgo.com/html/?q=$enc")
                .header("User-Agent", UA)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            val html = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string().orEmpty()
            }
            if (html.contains("anomaly-modal") || html.contains("challenge-form")) return emptyList()
            val blockRegex = Regex(
                "<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>[\\s\\S]{0,900}?(?:class=\"result__snippet\"[^>]*>([\\s\\S]*?)</(?:a|div)>)?",
                RegexOption.IGNORE_CASE
            )
            val hits = mutableListOf<SearchHit>()
            for (m in blockRegex.findAll(html)) {
                if (hits.size >= limit) break
                val rawHref = stripHtml(m.groupValues[1])
                val url = unwrapDdgUrl(rawHref)
                val title = stripHtml(m.groupValues[2])
                val snippet = stripHtml(m.groupValues.getOrNull(3).orEmpty())
                if (title.isNotBlank() && url.startsWith("http")) {
                    hits.add(SearchHit(title.take(140), url, snippet.take(260)))
                }
            }
            hits
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun searchBingHtml(query: String, limit: Int): List<SearchHit> {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val req = Request.Builder()
                .url("https://www.bing.com/search?q=$enc&count=$limit")
                .header("User-Agent", UA)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            val html = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string().orEmpty()
            }
            val blockRegex = Regex(
                "<li[^>]*class=\"b_algo\"[^>]*>[\\s\\S]{0,600}?<a[^>]*href=\"(https?://[^\"]+)\"[^>]*>([\\s\\S]*?)</a>[\\s\\S]{0,1200}?(?:<p[^>]*>([\\s\\S]*?)</p>)?",
                RegexOption.IGNORE_CASE
            )
            val hits = mutableListOf<SearchHit>()
            for (m in blockRegex.findAll(html)) {
                if (hits.size >= limit) break
                val url = stripHtml(m.groupValues[1])
                val title = stripHtml(m.groupValues[2])
                val snippet = stripHtml(m.groupValues.getOrNull(3).orEmpty())
                if (title.isNotBlank() && url.startsWith("http")) {
                    hits.add(SearchHit(title.take(140), url, snippet.take(260)))
                }
            }
            hits
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun unwrapDdgUrl(href: String): String {
        val m = Regex("[?&]uddg=([^&]+)").find(href)
        if (m != null) {
            return try { URLDecoder.decode(m.groupValues[1], "UTF-8") } catch (_: Exception) { href }
        }
        return if (href.startsWith("//")) "https:$href" else href
    }

    private fun stripHtml(raw: String): String {
        val noTags = raw.replace(Regex("<[^>]+>"), " ")
        val decoded = try {
            Html.fromHtml(noTags, Html.FROM_HTML_MODE_LEGACY).toString()
        } catch (_: Exception) {
            noTags
        }
        return decoded.replace(Regex("\\s+"), " ").trim()
    }

    private fun formatResults(query: String, engine: String, ms: Long, hits: List<SearchHit>): String {
        val sb = StringBuilder()
        sb.append("=== WEB SEARCH ($engine, ${ms}ms, ${hits.size} hits) for \"$query\" ===\n")
        hits.forEachIndexed { i, h ->
            sb.append("${i + 1}. ${h.title}\n   URL: ${h.url}\n")
            if (h.snippet.isNotBlank()) sb.append("   ${h.snippet}\n")
        }
        return sb.toString().trim()
    }
}
