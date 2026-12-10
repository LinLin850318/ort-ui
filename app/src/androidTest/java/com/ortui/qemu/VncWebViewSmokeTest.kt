package com.ortui.qemu

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Drives the two WebView display paths against a real QEMU VNC server on the
 * emulator and asserts the WebView really painted a non-black framebuffer.
 *
 * The WebView is hosted in the app's own activity because WebView needs a
 * window; the page runs the same assets, bridge and WebView configuration as
 * production. Pixels are captured with View.draw() instead of a JS canvas
 * readback, which crashes the renderer on the TCG CI emulator. The capture is
 * saved as PNG evidence for CI.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class VncWebViewSmokeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /**
     * Control: proves whether WebView can render at all on this emulator. If
     * this fails too, the WebView display paths cannot be driven here and
     * that boundary is documented instead of pretending they were verified.
     */
    @Test
    fun aWebViewControlPageLoads() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var web: WebView
            scenario.onActivity { activity ->
                web = createVncWebView(activity, Any()) { error ->
                    Log.w(TAG, "control page error: $error")
                }
                activity.setContentView(web)
                web.loadUrl(
                    "data:text/html,<html><body><div id='probe'>webview-control-ok</div></body></html>"
                )
            }
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            var text: String? = null
            while (text != "webview-control-ok" && System.currentTimeMillis() < deadline) {
                Thread.sleep(1000)
                text = unquote(
                    evaluate(
                        scenario, web,
                        "document.getElementById('probe') && " +
                            "document.getElementById('probe').textContent"
                    )
                )
            }
            assertEquals("control page did not load", "webview-control-ok", text)
        }
    }

    @Test
    fun bSelfWrittenWebRfbRendersTheGuestScreen() {
        renderPath("webvnc", "#screen")
    }

    @Test
    fun cNoVncFallbackRendersTheGuestScreen() {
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
                lateinit var web: WebView
                scenario.onActivity { activity ->
                    web = createVncWebView(activity, Any()) { error ->
                        Log.w(TAG, "$name page error: $error")
                    }
                    web.setBackgroundColor(Color.BLACK)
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
                var capture: Bitmap? = null
                var bright = 0
                while (bright <= 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(5000)
                    if (!canvasExists(scenario, web, canvasSelector)) continue
                    capture = drawToBitmap(scenario, web)
                    bright = capture?.let { brightPixels(it) } ?: 0
                }
                assertTrue(
                    "$name: no non-black pixel was painted on $canvasSelector " +
                        "within ${TIMEOUT_MS / 1000}s",
                    bright > 0
                )
                capture?.let { bitmap ->
                    val out = File(context.getExternalFilesDir(null), "$name-canvas.png")
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    Log.i(TAG, "$name: $bright bright pixels, screenshot ${out.absolutePath}")
                }
            }
        } finally {
            bridge.stop()
            qemu.stop()
        }
    }

    /** Draws the WebView into a bitmap on its UI thread (no JS readback). */
    private fun drawToBitmap(
        scenario: ActivityScenario<MainActivity>,
        web: WebView
    ): Bitmap? {
        var bitmap: Bitmap? = null
        scenario.onActivity {
            if (web.width > 0 && web.height > 0) {
                val target = Bitmap.createBitmap(web.width, web.height, Bitmap.Config.ARGB_8888)
                web.draw(Canvas(target))
                bitmap = target
            }
        }
        return bitmap
    }

    private fun brightPixels(bitmap: Bitmap): Int {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.count { pixel ->
            Color.red(pixel) > 16 || Color.green(pixel) > 16 || Color.blue(pixel) > 16
        }
    }

    private fun canvasExists(
        scenario: ActivityScenario<MainActivity>,
        web: WebView,
        selector: String
    ): Boolean {
        val script = """
            (function () {
              var c = document.querySelector('$selector');
              return !!(c && c.width && c.height);
            })()
        """.trimIndent()
        return unquote(evaluate(scenario, web, script)) == "true"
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
        return JSONTokener(value).nextValue()?.toString()
    }

    private companion object {
        const val TAG = "VncWebViewSmokeTest"
        const val TIMEOUT_MS = 180_000L
    }
}
