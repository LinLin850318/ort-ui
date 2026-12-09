package com.ortui.qemu

import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ortui.ui.MainActivity
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Drives the two WebView display paths against a real QEMU VNC server on the
 * emulator and asserts the canvas really received a non-black framebuffer.
 *
 * The WebView is hosted in the app's own activity because WebView needs a
 * window; the page runs the same assets and the same TCP↔WebSocket bridge as
 * production. The canvas is saved as PNG evidence for CI.
 */
@RunWith(AndroidJUnit4::class)
class VncWebViewSmokeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /**
     * Control: proves whether WebView can render at all on this emulator. If
     * this crashes too, the WebView display paths cannot be driven here and
     * that boundary is documented instead of pretending they were verified.
     */
    @Test
    fun webViewControlPageLoads() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val pageError = AtomicReference<String?>(null)
            lateinit var web: WebView
            scenario.onActivity { activity ->
                web = createVncWebView(activity, Any()) { error -> pageError.set(error) }
                activity.setContentView(web)
                web.loadUrl(
                    "data:text/html,<html><body><div id='probe'>webview-control-ok</div></body></html>"
                )
            }
            val deadline = System.currentTimeMillis() + 60_000
            var text: String? = null
            while (
                text != "webview-control-ok" && pageError.get() == null &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(1000)
                text = unquote(
                    evaluate(
                        scenario, web,
                        "document.getElementById('probe') && " +
                            "document.getElementById('probe').textContent"
                    )
                )
            }
            assertEquals(
                "control page did not load, renderer error: ${pageError.get()}",
                "webview-control-ok",
                text
            )
        }
    }

    @Test
    fun selfWrittenWebRfbRendersTheGuestScreen() {
        renderPath("webvnc", "#screen")
    }

    @Test
    fun noVncFallbackRendersTheGuestScreen() {
        renderPath("novnc", "#noVNC_container canvas")
    }

    private fun renderPath(name: String, canvasSelector: String) {
        val qemu = VncTestSupport.startQemu(context, "vnc-web-$name") { Log.i(TAG, it) }
        val bridge = VncWebSocketBridge("127.0.0.1", qemu.port)
        val bridgePort = bridge.start()
        try {
            val url = if (name == "webvnc") {
                "file:///android_asset/qemu/webvnc/index.html?port=$bridgePort"
            } else {
                "file:///android_asset/novnc/vnc.html?host=127.0.0.1&port=$bridgePort" +
                    "&autoconnect=true&resize=scale&reconnect=true"
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val pageError = AtomicReference<String?>(null)
                lateinit var web: WebView
                scenario.onActivity { activity ->
                    web = createVncWebView(activity, Any()) { error ->
                        pageError.set(error)
                    }
                    web.webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                            Log.i(TAG, "console: ${message.message()}")
                            return true
                        }
                    }
                    activity.setContentView(web)
                    web.loadUrl(url)
                }

                val deadline = System.currentTimeMillis() + TIMEOUT_MS
                var bright = 0
                while (bright <= 0 && pageError.get() == null &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(1000)
                    bright = evaluate(scenario, web, brightPixelsScript(canvasSelector))
                        ?.toIntOrNull() ?: 0
                }
                assertTrue(
                    "$name: $canvasSelector stayed empty or black for ${TIMEOUT_MS / 1000}s" +
                        (pageError.get()?.let { ", page error: $it" } ?: ""),
                    bright > 0
                )

                val dataUrl = unquote(evaluate(scenario, web, canvasDataUrlScript(canvasSelector)))
                if (dataUrl != null && dataUrl.startsWith("data:image/png;base64,")) {
                    val png = Base64.decode(dataUrl.substringAfter(','), Base64.DEFAULT)
                    val out = File(context.getExternalFilesDir(null), "$name-canvas.png")
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { it.write(png) }
                    Log.i(TAG, "$name: $bright bright pixels, screenshot ${out.absolutePath}")
                }
            }
        } finally {
            bridge.stop()
            qemu.stop()
        }
    }

    /** Runs [script] on the WebView's thread and waits for the JS result. */
    private fun evaluate(
        scenario: ActivityScenario<MainActivity>,
        web: WebView,
        script: String
    ): String? {
        val latch = CountDownLatch(1)
        val result = AtomicReference<String?>(null)
        scenario.onActivity {
            web.evaluateJavascript(script) { value ->
                result.set(value)
                latch.countDown()
            }
        }
        return if (latch.await(20, TimeUnit.SECONDS)) result.get() else null
    }

    private fun unquote(value: String?): String? {
        if (value == null || value == "null") return null
        return JSONTokener(value).nextValue() as? String
    }

    /** Counts opaque, non-black pixels of the canvas; -1 until it exists. */
    private fun brightPixelsScript(selector: String): String = """
        (function () {
          var c = document.querySelector('$selector');
          if (!c || !c.width || !c.height) return -1;
          var d = c.getContext('2d').getImageData(0, 0, c.width, c.height).data;
          var n = 0;
          for (var i = 0; i < d.length; i += 4) {
            if (d[i + 3] > 0 && (d[i] > 16 || d[i + 1] > 16 || d[i + 2] > 16)) n++;
          }
          return n;
        })()
    """.trimIndent()

    private fun canvasDataUrlScript(selector: String): String = """
        (function () {
          var c = document.querySelector('$selector');
          if (!c || !c.width) return null;
          return c.toDataURL('image/png');
        })()
    """.trimIndent()

    private companion object {
        const val TAG = "VncWebViewSmokeTest"
        const val TIMEOUT_MS = 180_000L
    }
}
