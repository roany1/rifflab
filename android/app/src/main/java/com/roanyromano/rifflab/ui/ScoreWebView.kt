package com.roanyromano.rifflab.ui

import android.annotation.SuppressLint
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject

/**
 * Spartito + tablatura disegnati da alphaTab (libreria open source) dentro una WebView.
 * Il testo alphaTex arriva dal server; la pagina è in assets/tab_viewer.html.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ScoreWebView(alphaTex: String, modifier: Modifier = Modifier) {
    val state = remember { object { var loaded = false; var pending: String? = null; var shown: String? = null } }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                setBackgroundColor(android.graphics.Color.WHITE)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        state.loaded = true
                        state.pending?.let { state.shown = it; view.evaluateJavascript("render(${JSONObject.quote(it)})", null) }
                    }
                }
                loadUrl("file:///android_asset/tab_viewer.html")
            }
        },
        update = { view ->
            state.pending = alphaTex
            if (state.loaded && state.shown != alphaTex) {
                state.shown = alphaTex
                view.evaluateJavascript("render(${JSONObject.quote(alphaTex)})", null)
            }
        },
    )
}
