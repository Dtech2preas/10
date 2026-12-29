package com.jonas.x24

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

/**
 * Visible WebView screen for Jarvis Web Agent.
 * Shares cookies with the headless background WebAgentEngine so once the user signs in,
 * solves a CAPTCHA, or reviews a form, future background checks stay authenticated.
 */
class WebAgentActivity : AppCompatActivity() {

    private lateinit var wv: WebView
    private lateinit var tvUrl: TextView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_web_agent)

        wv = findViewById(R.id.wvJarvisAgent)
        tvUrl = findViewById(R.id.tvWebAgentUrl)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            builtInZoomControls = true
            displayZoomControls = false
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                tvUrl.text = url.orEmpty()
                CookieManager.getInstance().flush()
            }
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
        }

        findViewById<MaterialButton>(R.id.btnWebAgentDone).setOnClickListener {
            CookieManager.getInstance().flush()
            finish()
        }

        val url = intent.getStringExtra(EXTRA_URL).orEmpty().ifBlank { "https://www.google.com" }
        tvUrl.text = url
        wv.loadUrl(url)
    }

    override fun onBackPressed() {
        if (wv.canGoBack()) wv.goBack() else super.onBackPressed()
    }

    companion object {
        const val EXTRA_URL = "extra_url"
    }
}
