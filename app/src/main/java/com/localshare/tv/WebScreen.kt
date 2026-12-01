package com.localshare.tv

import android.annotation.SuppressLint
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/** What the built-in browser opens: a phone's (or this TV's own) LocalShare page, already signed in. */
data class WebTarget(val url: String, val cookie: String = "", val title: String = "")

/** The guest page (chat, Arcade, Orb Arena) in a WebView, plus assets/tv.js for remote and gamepad control. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebScreen(t: WebTarget, onClose: () -> Unit) {
    var web by remember { mutableStateOf<WebView?>(null) }
    // Back first closes a game, the Arcade or the chat inside the page; only then leaves the page.
    BackHandler {
        val w = web
        if (w == null) onClose() else w.evaluateJavascript("(window.tvBack&&tvBack())===true") { r -> if (r != "true") onClose() }
    }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val js = try { ctx.assets.open("tv.js").use { String(it.readBytes()) } } catch (e: java.io.IOException) { "" }
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                setBackgroundColor(0xFF0C0C0D.toInt())
                isFocusable = true
                isFocusableInTouchMode = true
                if (t.cookie.isNotEmpty()) CookieManager.getInstance().setCookie(t.url, t.cookie + "; path=/")
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView, url: String?) { v.evaluateJavascript(js, null); v.requestFocus(View.FOCUS_DOWN) }
                }
                loadUrl(if ("tv=1" in t.url) t.url else t.url + (if ("?" in t.url) "&" else "?") + "tv=1") // tells the page to use its TV layout
                requestFocus()
                web = this
            }
        },
        onRelease = { it.destroy(); web = null },
    )
}
