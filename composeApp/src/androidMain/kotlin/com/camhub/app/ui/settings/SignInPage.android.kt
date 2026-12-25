package com.camhub.app.ui.settings

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

private fun forget() { CookieManager.getInstance().removeAllCookies(null); WebStorage.getInstance().deleteAllData() }

@SuppressLint("SetJavaScriptEnabled")
@Composable
actual fun SignInPage(url: String, modifier: Modifier, onShown: (String) -> Unit, onAddress: (String) -> Boolean) {
    val ask by rememberUpdatedState(onAddress)
    val show by rememberUpdatedState(onShown)
    AndroidView(
        factory = { c ->
            forget()
            WebView(c).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = r.isForMainFrame && (ask(r.url.toString()) || r.url.scheme != "https")
                    // Not every way there is asked about above.
                    override fun onPageStarted(v: WebView, u: String, icon: Bitmap?) { if (ask(u)) v.stopLoading() else show(u) }
                }
                loadUrl(url)
            }
        },
        modifier = modifier,
        onRelease = { it.stopLoading(); it.destroy(); forget() },
    )
}
