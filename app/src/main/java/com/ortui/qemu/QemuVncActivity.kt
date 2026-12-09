package com.ortui.qemu

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.ortui.OrtApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs one VM with QEMU in VNC mode and shows the picture.
 *
 * Display fallback order: native Kotlin RFB client -> self-written WebView JS
 * RFB client -> noVNC (all three consume the same QEMU VNC socket; the two
 * WebView paths go through the local TCP↔WebSocket bridge). QEMU stays a
 * separate process: this activity only talks to it over 127.0.0.1.
 */
class QemuVncActivity : ComponentActivity() {

    private enum class DisplayMode { NATIVE, WEB_CUSTOM, NOVNC }

    companion object {
        private const val TAG = "QemuVnc"
        private const val EXTRA_IMAGE = "image"
        private const val NATIVE_TIMEOUT_MS = 30_000L
        private const val WEB_TIMEOUT_MS = 20_000L

        fun open(context: Context, imageId: String) {
            context.startActivity(
                Intent(context, QemuVncActivity::class.java)
                    .putExtra(EXTRA_IMAGE, imageId)
            )
        }
    }

    private val frame = FrameBuffer()
    private val status = mutableStateOf("准备启动 QEMU…")
    private val mode = mutableStateOf(DisplayMode.NATIVE)
    private val modeReason = mutableStateOf("")
    private val webUrl = mutableStateOf("")
    private var qemu: QemuProcess.Handle? = null
    private var client: RfbClient? = null
    private var bridge: VncWebSocketBridge? = null
    private var fullscreen = false
    private var nativeFrameSeen = false
    private val handler = Handler(Looper.getMainLooper())

    private val webJs by lazy {
        VncJsInterface(
            readyCallback = {
                runOnUiThread {
                    handler.removeCallbacksAndMessages(null)
                    modeReason.value = "自研 WebView RFB 已连接"
                }
                Unit
            },
            errorCallback = { message ->
                runOnUiThread { fallbackToNoVnc("自研 WebView RFB 失败：$message") }
                Unit
            }
        )
    }

    private val nativeTimeout = Runnable {
        if (!nativeFrameSeen) {
            fallbackToWeb("原生 RFB ${NATIVE_TIMEOUT_MS / 1000}s 内没有收到像素")
        } else if (frame.brightPixels() == 0) {
            fallbackToWeb("原生 RFB 收到画面但全黑，自动切换 WebView RFB")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as OrtApp
        setContent {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                when (mode.value) {
                    DisplayMode.NATIVE -> VncScreen(
                        frame = frame,
                        status = status.value,
                        onPointer = { x, y, buttons -> client?.sendPointer(x, y, buttons) },
                        onKey = { key, down -> client?.sendKey(key, down) },
                        onDisconnect = { finish() },
                        onFullscreen = { toggleFullscreen() }
                    )
                    else -> VncWebView(
                        url = webUrl.value,
                        jsInterface = webJs,
                        onPageError = { error ->
                            if (mode.value == DisplayMode.NOVNC) {
                                modeReason.value = "noVNC 加载失败：$error"
                            } else {
                                fallbackToNoVnc("自研 WebView 加载失败：$error")
                            }
                        }
                    )
                }
                if (mode.value != DisplayMode.NATIVE) {
                    BasicText(
                        modeReason.value,
                        style = TextStyle(color = Color.White, fontSize = 12.sp),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .background(Color(0xAA000000))
                            .padding(6.dp)
                    )
                }
            }
        }

        val imageId = intent.getStringExtra(EXTRA_IMAGE)
        val image = imageId?.let { app.repo.byId(it) }
        if (image == null) {
            status.value = "镜像不存在"
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val config = QemuConfig.fromImage(this@QemuVncActivity, image)
                    .copy(dataDir = QemuLocator.dataDir(this@QemuVncActivity))
                withContext(Dispatchers.Main) { status.value = "启动 QEMU…" }
                val handle = QemuProcess(this@QemuVncActivity).start(
                    config,
                    object : QemuProcess.Listener {
                        override fun onLine(line: String) {
                            Log.i(TAG, line)
                        }

                        override fun onExit(code: Int) {
                            Log.i(TAG, "QEMU exited with $code")
                            runOnUiThread {
                                if (!isFinishing) status.value = "QEMU 已退出（$code）"
                            }
                        }
                    }
                )
                qemu = handle
                Log.i(TAG, "QEMU command: ${config.commandLine()}")
                startNative(handle.port)
            } catch (t: Throwable) {
                Log.e(TAG, "failed to start VM", t)
                withContext(Dispatchers.Main) {
                    status.value = "启动失败：${t.message}"
                }
            }
        }
    }

    private fun startNative(port: Int) {
        val rfb = RfbClient("127.0.0.1", port)
        client = rfb
        rfb.start(object : RfbClient.Listener {
            override fun onFramebuffer(width: Int, height: Int) {
                frame.resize(width, height)
            }

            override fun onPixels(x: Int, y: Int, width: Int, height: Int, argb: IntArray) {
                nativeFrameSeen = true
                frame.update(x, y, width, height, argb)
            }

            override fun onCopyRect(
                x: Int, y: Int, width: Int, height: Int, srcX: Int, srcY: Int
            ) {
                frame.copyRect(x, y, width, height, srcX, srcY)
            }

            override fun onDesktopSize(width: Int, height: Int) {
                frame.resize(width, height)
            }

            override fun onCursor(cursor: RfbProtocol.Rect.Cursor) {
                frame.setCursor(cursor)
            }

            override fun onDisconnected(reason: String) {
                Log.w(TAG, "VNC disconnected: $reason")
            }

            override fun onStatus(text: String) {
                runOnUiThread { status.value = text }
            }
        })
        handler.postDelayed(nativeTimeout, NATIVE_TIMEOUT_MS)
    }

    private fun fallbackToWeb(reason: String) {
        if (mode.value != DisplayMode.NATIVE) return
        modeReason.value = reason
        client?.stop()
        client = null
        switchWeb(DisplayMode.WEB_CUSTOM)
    }

    private fun fallbackToNoVnc(reason: String) {
        if (mode.value == DisplayMode.NOVNC) {
            modeReason.value = reason
            return
        }
        modeReason.value = reason
        switchWeb(DisplayMode.NOVNC)
    }

    private fun switchWeb(next: DisplayMode) {
        val port = qemu?.port ?: return
        handler.removeCallbacksAndMessages(null)
        bridge?.stop()
        val newBridge = VncWebSocketBridge("127.0.0.1", port)
        val bridgePort = newBridge.start()
        bridge = newBridge
        webUrl.value = if (next == DisplayMode.WEB_CUSTOM) {
            "file:///android_asset/qemu/webvnc/index.html?port=$bridgePort"
        } else {
            "file:///android_asset/novnc/vnc.html?host=127.0.0.1&port=$bridgePort" +
                "&autoconnect=true&resize=scale&reconnect=true"
        }
        mode.value = next
        if (next == DisplayMode.WEB_CUSTOM) {
            handler.postDelayed({
                if (mode.value == DisplayMode.WEB_CUSTOM &&
                    modeReason.value != "自研 WebView RFB 已连接"
                ) {
                    fallbackToNoVnc("自研 WebView RFB 20s 内没有画面")
                }
            }, WEB_TIMEOUT_MS)
        }
    }

    private fun toggleFullscreen() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        fullscreen = !fullscreen
        if (fullscreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        bridge?.stop()
        client?.stop()
        qemu?.stop()
        bridge = null
        client = null
        qemu = null
        super.onDestroy()
    }
}
