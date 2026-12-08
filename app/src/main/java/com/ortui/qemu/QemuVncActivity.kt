package com.ortui.qemu

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.ortui.OrtApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs one VM with QEMU in VNC mode and shows the framebuffer through the
 * built-in RFB client. QEMU stays a separate process: this activity only talks
 * to it over 127.0.0.1.
 */
class QemuVncActivity : ComponentActivity() {

    companion object {
        private const val TAG = "QemuVnc"
        private const val EXTRA_IMAGE = "image"

        fun open(context: Context, imageId: String) {
            context.startActivity(
                Intent(context, QemuVncActivity::class.java)
                    .putExtra(EXTRA_IMAGE, imageId)
            )
        }
    }

    private val frame = FrameBuffer()
    private val status = mutableStateOf("准备启动 QEMU…")
    private var qemu: QemuProcess.Handle? = null
    private var client: RfbClient? = null
    private var fullscreen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as OrtApp
        setContent {
            VncScreen(
                frame = frame,
                status = status.value,
                onPointer = { x, y, buttons -> client?.sendPointer(x, y, buttons) },
                onKey = { key, down -> client?.sendKey(key, down) },
                onDisconnect = { finish() },
                onFullscreen = { toggleFullscreen() }
            )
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

                val rfb = RfbClient("127.0.0.1", handle.port)
                client = rfb
                rfb.start(object : RfbClient.Listener {
                    override fun onFramebuffer(width: Int, height: Int) {
                        frame.resize(width, height)
                    }

                    override fun onPixels(
                        x: Int, y: Int, width: Int, height: Int, argb: IntArray
                    ) {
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

                    override fun onDisconnected(reason: String) {
                        Log.w(TAG, "VNC disconnected: $reason")
                    }

                    override fun onStatus(text: String) {
                        runOnUiThread { status.value = text }
                    }
                })
            } catch (t: Throwable) {
                Log.e(TAG, "failed to start VM", t)
                withContext(Dispatchers.Main) {
                    status.value = "启动失败：${t.message}"
                }
            }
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
        client?.stop()
        qemu?.stop()
        client = null
        qemu = null
        super.onDestroy()
    }
}
