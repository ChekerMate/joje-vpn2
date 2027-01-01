package ir.joje.vpn2

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.HttpAuthHandler
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * thefeed local UI host. Upstream client serves its web UI on loopback
 * with a per-launch HTTP Basic secret (loopback is not private on a
 * phone), so an external browser would get 401. This WebView answers
 * the auth challenge only for 127.0.0.1 with the secret the engine
 * process stored in app-private prefs; non-loopback links go to the
 * system browser. Password never goes in a URL/intent/log.
 */
class FeedActivity : Activity() {
    private lateinit var web: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val port = intent.getIntExtra("port", 18080)
        val password = getSharedPreferences("thefeed", Context.MODE_PRIVATE)
            .getString("password", "") ?: ""
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun onReceivedHttpAuthRequest(
                view: WebView, handler: HttpAuthHandler, host: String, realm: String
            ) {
                if (host == "127.0.0.1" && password.isNotEmpty() && !handler.useHttpAuthUsernamePassword())
                    handler.proceed("thefeed", password)
                else handler.cancel()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView, request: WebResourceRequest
            ): Boolean {
                val u: Uri = request.url
                if (u.host == "127.0.0.1" || u.host == "localhost") return false
                startActivity(Intent(Intent.ACTION_VIEW, u))
                return true
            }
        }
        setContentView(web)
        web.loadUrl("http://127.0.0.1:$port/")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::web.isInitialized && web.canGoBack()) web.goBack()
        else super.onBackPressed()
    }
}
