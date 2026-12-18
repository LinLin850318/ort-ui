// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context
import android.util.Log
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Creates the WebView used by the two WebView display paths. Shared with the
 * emulator instrumentation test so it drives the production configuration,
 * not a look-alike.
 */
fun createVncWebView(
    context: Context,
    jsInterface: Any,
    onPageError: (String) -> Unit
): WebView = WebView(context).apply {
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.mediaPlaybackRequiresUserGesture = false
    // The TCG CI emulator has no reliable GPU; software layers keep the
    // WebView renderer from crashing on it.
    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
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

        /**
         * A crashed renderer must not take the whole app down: report it so
         * the activity can fall back to the next display path.
         */
        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail
        ): Boolean {
            Log.w("VncWebView", "render process gone, didCrash=${detail.didCrash()}")
            onPageError("WebView 渲染进程崩溃（didCrash=${detail.didCrash()}）")
            return true
        }
    }
}

/** Hosts one of the WebView display paths (our JS RFB client or noVNC). */
@Composable
fun VncWebView(
    url: String,
    jsInterface: Any,
    onPageError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    // Keyed by url: after a failed path (or a crashed renderer) the next path
    // gets a fresh WebView instead of reusing a dead one.
    key(url) {
        AndroidView(
            modifier = modifier.fillMaxSize(),
            factory = { context ->
                createVncWebView(context, jsInterface, onPageError).apply {
                    loadUrl(url)
                }
            }
        )
    }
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
