package com.ortui.qemu

import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/** Hosts one of the WebView display paths (our JS RFB client or noVNC). */
@Composable
fun VncWebView(
    url: String,
    jsInterface: Any,
    onPageError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                addJavascriptInterface(jsInterface, "AndroidVnc")
                webViewClient = object : WebViewClient() {
                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError
                    ) {
                        if (request.isForMainFrame) {
                            onPageError("${error.errorCode}: ${error.description}")
                        }
                    }
                }
                loadUrl(url)
            }
        },
        update = { view ->
            if (view.tag != url) {
                view.tag = url
                view.loadUrl(url)
            }
        }
    )
}

/** The object exposed to the JS clients as `window.AndroidVnc`. */
class VncJsInterface(
    private val readyCallback: () -> Unit,
    private val errorCallback: (String) -> Unit
) {
    @JavascriptInterface
    fun onReady() {
        readyCallback()
    }

    @JavascriptInterface
    fun onError(message: String) {
        errorCallback(message)
    }
}
