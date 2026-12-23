// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.ortui.OrtApp
import java.io.File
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

    companion object {
        private const val TAG = "QemuVnc"
        private const val EXTRA_IMAGE = "image"
        private const val NATIVE_TIMEOUT_MS = 30_000L
        private const val WEB_TIMEOUT_MS = 20_000L
        /** 自动现场的名字：离开应用时存，下次进来"回到上次"读它。 */
        const val AUTO_SNAPSHOT = "auto"

        fun open(context: Context, imageId: String) {
            context.startActivity(
                Intent(context, QemuVncActivity::class.java)
                    .putExtra(EXTRA_IMAGE, imageId)
            )
        }
    }

    private val frame = FrameBuffer()
    private val fallback = VncDisplayFallback()
    private val status = mutableStateOf("准备启动 QEMU…")
    private val mode = mutableStateOf(fallback.path)
    private val modeReason = mutableStateOf(fallback.reason)
    private val webUrl = mutableStateOf("")
    private var qemu: QemuProcess.Handle? = null
    private var serialLog: java.io.File? = null
    private var client: RfbClient? = null
    private var bridge: VncWebSocketBridge? = null
    private var fullscreen = false
    private var nativeFrameSeen = false
    private var qmp: QmpClient? = null
    private var qmpPath: String? = null
    private var hostBridge: com.ortui.host.HostBridge? = null
    private val bridgeUrl = mutableStateOf("")
    private val paused = mutableStateOf(false)
    private val qmpReady = mutableStateOf(false)

    /** GLES 直通：帧上 GL 纹理而不是走 Compose Canvas。 */
    private val glMode = mutableStateOf(true)
    /** 与 VNC 并行的 QMP 直采画面；不为空时覆盖在上面。 */
    private val captureBitmap = mutableStateOf<Bitmap?>(null)
    private val captureOn = mutableStateOf(false)
    private val captureNote = mutableStateOf("")
    private var capture: QmpFrameCapture? = null
    private val controlNote = mutableStateOf("")
    private val snapshots = mutableStateOf(emptyList<String>())
    private val handler = Handler(Looper.getMainLooper())
    /** 剪贴板双向同步开关：默认开，客机里 Ctrl+V 能直接贴手机上复制的东西。 */
    private val clipboardOn = mutableStateOf(true)
    private var clipWatch: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var lastClipText: String = ""
    private val forwardsNote = mutableStateOf("")

    private val webJs by lazy {
        VncJsInterface(
            readyCallback = {
                runOnUiThread {
                    handler.removeCallbacksAndMessages(null)
                    fallback.webConnected()
                    modeReason.value = fallback.reason
                }
                Unit
            },
            errorCallback = { message ->
                runOnUiThread { fallbackToNoVnc("自研 WebView RFB 失败：$message") }
                Unit
            }
        )
    }

    /** Eight seconds of black is long enough to say why, without waiting for the fallback. */
    /** 一行能截图发回来的现场：QEMU 活着没、退出码、固件在不在、端口占没占。 */
    private fun bootSummary(): String {
        val h = qemu
        val dir = runCatching { QemuLocator.dataDir(this) }.getOrNull()
        val code = dir?.resolve("edk2-aarch64-code.fd")
        val vars = dir?.resolve("vars-aarch64.fd")
        val state = when {
            h == null -> "QEMU 未启动"
            h.running -> "QEMU 在跑"
            else -> "QEMU 已退出（${h.exitCode() ?: "?"}）"
        }
        val fw = if (code?.isFile == true) "${code.length() / 1048576}MB" else "缺失"
        val vm = if (vars?.isFile == true) "有" else "缺失"
        val tail = h?.tail(1)?.firstOrNull()?.take(60).orEmpty()
        return "$state · 固件 $fw · vars $vm · 端口 ${h?.port ?: vncPortIfKnown()}" +
            if (tail.isNotBlank()) "\n$tail" else ""
    }

    private fun vncPortIfKnown(): Int = qemu?.port ?: 0

    private val slowHint = Runnable {
        if (!nativeFrameSeen) status.value = bootSummary() + "\n" + guestHint()
    }

    private val nativeTimeout = Runnable {
        if (!nativeFrameSeen) {
            status.value = bootSummary() + "\n" + guestHint()
            fallbackToWeb("原生 RFB ${NATIVE_TIMEOUT_MS / 1000}s 内没有收到像素")
        } else if (frame.brightPixels() == 0) {
            fallbackToWeb("原生 RFB 收到画面但全黑，自动切换 WebView RFB")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        glMode.value = getSharedPreferences("ort-ui", MODE_PRIVATE).getBoolean("gl_display", true)
        val app = application as OrtApp
        setContent {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                when (mode.value) {
                    VncDisplayFallback.Path.NATIVE -> VncScreen(
                        frame = frame,
                        status = status.value,
                        onPointer = { x, y, buttons -> client?.sendPointer(x, y, buttons) },
                        onKey = { key, down -> client?.sendKey(key, down) },
                        onDisconnect = { finish() },
                        onFullscreen = { toggleFullscreen() },
                        useGl = glMode.value,
                        onToggleGl = {
                            glMode.value = !glMode.value
                            getSharedPreferences("ort-ui", MODE_PRIVATE).edit()
                                .putBoolean("gl_display", glMode.value).apply()
                        }
                    )
                    else -> VncWebView(
                        url = webUrl.value,
                        jsInterface = webJs,
                        onPageError = { error ->
                            if (mode.value == VncDisplayFallback.Path.NOVNC) {
                                fallback.noVncFailed("noVNC 加载失败：$error")
                                modeReason.value = fallback.reason
                            } else {
                                fallbackToNoVnc("自研 WebView 加载失败：$error")
                            }
                        }
                    )
                }
                val captured = captureBitmap.value
                if (captureOn.value && captured != null) {
                    // 第三条取帧路有自己的坐标系，点击/拖动不会再回到 RFB 的映射，
                    // 所以它只作"看得见"的兜底，恢复交互要点"回到 VNC"。
                    Image(
                        captured.asImageBitmap(),
                        contentDescription = "QMP 直采画面",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                ControlStrip(
                    paused = paused.value,
                    note = controlNote.value,
                    hasQmp = qmpReady.value,
                    onPause = { togglePause() },
                    onSnapshot = { snapshot() },
                    onSnapshots = { listSnapshots() },
                    onRestore = { loadSnapshot(it) },
                    snapshots = snapshots.value,
                    onBridge = {
                        controlNote.value = if (bridgeUrl.value.isNotBlank())
                            "宿主桥：${bridgeUrl.value}/v1/host（token 在「宿主」页）"
                        else "宿主桥未启动"
                    },
                    clipboardOn = clipboardOn.value,
                    onClipboard = {
                        clipboardOn.value = !clipboardOn.value
                        controlNote.value = if (clipboardOn.value) "剪贴板双向同步已开" else "剪贴板同步已关"
                    },
                    onFloat = { enterFloat() },
                    onResumeLast = { flingLastSnapshot() },
                    hasLast = snapshots.value.any { it == AUTO_SNAPSHOT },
                    forwards = forwardsNote.value,
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 74.dp, end = 8.dp)
                )
                if (qmpReady.value) {
                    BasicText(
                        if (captureOn.value) "回到 VNC" else "直采画面",
                        style = TextStyle(color = Color.White, fontSize = 12.sp),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(12.dp)
                            .background(Color(0xAA000000))
                            .clickable {
                                if (captureOn.value) {
                                    captureOn.value = false
                                } else {
                                    captureOn.value = true
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
                if (captureNote.value.isNotBlank()) {
                    BasicText(
                        captureNote.value,
                        style = TextStyle(color = Color(0xFFFFB86B), fontSize = 10.sp),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 12.dp, bottom = 44.dp)
                            .background(Color(0xAA000000))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
                if (mode.value != VncDisplayFallback.Path.NATIVE) {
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

        val clipManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipWatch = ClipboardManager.OnPrimaryClipChangedListener {
            if (!clipboardOn.value) return@OnPrimaryClipChangedListener
            val text = clipManager?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (text.isBlank() || text == lastClipText) return@OnPrimaryClipChangedListener
            lastClipText = text
            client?.sendClipboard(text)
            controlNote.value = "已把剪贴板推给客机（${text.length} 字）"
        }.also { listener -> clipManager?.addPrimaryClipChangedListener(listener) }

        val imageId = intent.getStringExtra(EXTRA_IMAGE)
        val image = imageId?.let { app.repo.byId(it) }
        if (image == null) {
            status.value = "镜像不存在"
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // QEMU 的 unix socket 路径上限 108 字节：长 id 直接拼接会被 QEMU 拒绝，
                // 换成一个短哈希名，长度稳定在 40 字节左右。
                val shortId = Integer.toHexString(image.id.hashCode())
                val socket = java.io.File(cacheDir, "q$shortId.sock").apply {
                    delete()
                    parentFile?.mkdirs()
                }
                // 上一次没退干净的 QEMU 可能还占着 5900，先清掉再选端口。
                runCatching { QemuProcess(this@QemuVncActivity).reapOrphans() }
                // 宿主桥：客机经 10.0.2.2 直接读宿主设备信息、收发文件、读写剪贴板。
                val bridge = (application as com.ortui.OrtApp).bridge
                hostBridge = bridge
                val bridgeStatus = runCatching {
                    if (bridge.status.running) bridge.status else bridge.start(com.ortui.host.HostBridge.PORT)
                }.getOrNull()
                withContext(Dispatchers.Main) {
                    bridgeUrl.value = bridgeStatus?.guestUrl.orEmpty()
                    if (bridgeStatus != null) {
                        controlNote.value = "宿主桥 ${bridgeStatus.guestUrl}（客机里直接访问）"
                    }
                }
                var config = QemuConfig.fromImage(this@QemuVncActivity, image)
                    .copy(
                        dataDir = QemuLocator.dataDir(this@QemuVncActivity),
                        qmpSocket = socket
                    )
                // raw 盘加一层 qcow2 覆盖层：原镜像不动，同时让 savevm 有地方落。
                val baseDisk = config.disk
                if (baseDisk != null && config.diskFormat == "raw") {
                    val overlay = DiskOverlay.overlayFor(this@QemuVncActivity, baseDisk, "raw")
                    if (overlay != null) {
                        config = config.copy(disk = overlay, diskFormat = "qcow2")
                    }
                }
                qmpPath = socket.absolutePath
                serialLog = config.serialLog
                withContext(Dispatchers.Main) {
                    status.value = listOfNotNull(
                        config.experimentalNote,
                        "TCG 多线程 · ${config.cpus} vCPU · ${config.memoryMb} MB"
                    ).joinToString(" · ")
                }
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
                qmp = QmpClient(socket.absolutePath).also { client ->
                    var tries = 0
                    while (tries < 20 && !client.connect()) {
                        tries++
                        Thread.sleep(150)
                    }
                    if (tries >= 20) runCatching { client.close() }
                    runOnUiThread { qmpReady.value = client.isConnected() }
                    if (client.isConnected()) startCapture(client)
                }
                Log.i(TAG, "QEMU command: ${config.commandLine()}")
                // 进程起来不等于端口起来：先等 VNC 真正监听，否则客户端只会一直重连失败。
                val vncReady = runCatching {
                    QemuProcess(this@QemuVncActivity).awaitPort(handle)
                }.getOrDefault(false)
                if (!vncReady) {
                    val diag = runCatching {
                        QemuDiagnostics.write(this@QemuVncActivity, image, config, handle)
                    }.getOrNull()
                    val why = if (handle.running)
                        "QEMU 在跑，但 ${handle.port} 端口没有监听"
                    else
                        "QEMU 已退出（${handle.exitCode()}）"
                    Log.w(TAG, "vnc not ready: $why")
                    withContext(Dispatchers.Main) {
                        status.value = "$why · 诊断已保存：${diag?.absolutePath ?: "未生成"}"
                        controlNote.value = handle.tail(3).joinToString(" · ").ifBlank { "QEMU 没有输出" }
                        // VNC 没起来时把 QMP 直采打开：只要 QEMU 还活着，用户至少能看到画面。
                        if (qmp?.isConnected() == true) captureOn.value = true
                    }
                }
                QemuSessionService.start(this@QemuVncActivity, image.name)
                runCatching { (application as OrtApp).repo.markBooted(image.id) }
                forwardsNote.value = config.hostForwards
                    .joinToString(" · ") { (host, guest) -> "127.0.0.1:$host→客机:$guest" }
                // 上次的场景还在盘上就提示一声，让"回来接着跑"是一下点击的事。
                qmp?.takeIf { it.isConnected() }?.let { control ->
                    Thread {
                        val list = runCatching { QmpSnapshots.parse(control.listsnapshots()) }.getOrDefault(emptyList())
                        if (list.isNotEmpty()) runOnUiThread { snapshots.value = list }
                        if (list.contains(AUTO_SNAPSHOT)) {
                            runOnUiThread {
                                controlNote.value = "上次的运行现场还在（$AUTO_SNAPSHOT），点「回到上次」秒开"
                            }
                        }
                    }.start()
                }
                startNative(handle.port)
            } catch (t: Throwable) {
                Log.e(TAG, "failed to start VM", t)
                withContext(Dispatchers.Main) {
                    status.value = "启动失败：${t.message}"
                }
            }
        }
    }

    /**
     * 与 VNC 同时开一条直采通道。它不抢占 VNC：只有用户点"直采画面"才盖在上面，
     * 用来覆盖 VNC 握手卡住、WebView 也起不来的那一段。
     */
    private fun startCapture(client: QmpClient) {
        val file = File(cacheDir, "screendump.ppm")
        capture?.stop()
        capture = QmpFrameCapture(
            qmp = client,
            file = file,
            onFrame = { bitmap ->
                runOnUiThread {
                    captureBitmap.value = bitmap
                    captureNote.value = ""
                }
            },
            onStopped = { reason ->
                runOnUiThread { captureNote.value = "直采已停：$reason" }
            }
        ).also { it.start() }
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

            override fun onCursor(
                hotX: Int, hotY: Int, width: Int, height: Int, argb: IntArray
            ) {
                frame.setCursor(hotX, hotY, width, height, argb)
            }

            override fun onDisconnected(reason: String) {
                Log.w(TAG, "VNC disconnected: $reason")
            }

            override fun onStatus(text: String) {
                runOnUiThread { status.value = text }
            }

            override fun onClipboard(text: String) {
                if (!clipboardOn.value || text.isBlank() || text == lastClipText) return
                lastClipText = text
                runOnUiThread {
                    runCatching {
                        (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                            ?.setPrimaryClip(ClipData.newPlainText("guest", text))
                    }
                    controlNote.value = "客机剪贴板已同步到手机（${text.length} 字）"
                }
            }
        })
        handler.postDelayed(slowHint, 8_000L)
        handler.postDelayed(nativeTimeout, NATIVE_TIMEOUT_MS)
    }

    /** Why a started VM shows nothing: the serial log says more than a black rectangle. */
    private fun togglePause() {
        val client = qmp ?: run {
            controlNote.value = "没有控制通道（QMP 未连上）"
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val wantPause = !paused.value
            val ok = if (wantPause) client.pause() else client.resume()
            val state = client.status()
            withContext(Dispatchers.Main) {
                paused.value = state == "paused"
                controlNote.value = if (ok) "QEMU：$state" else "QEMU 没接受这条命令"
            }
        }
    }

    private fun snapshot() {
        val client = qmp ?: run {
            controlNote.value = "没有控制通道（QMP 未连上）"
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val name = "ort-${System.currentTimeMillis() / 1000}"
            val result = client.saveSnapshot(name)
            withContext(Dispatchers.Main) {
                controlNote.value = result.fold(
                    onSuccess = { "快照已存：$name" },
                    onFailure = { it.message ?: "快照失败" }
                )
            }
        }
    }

    private fun listSnapshots() {
        val client = qmp ?: run {
            controlNote.value = "没有控制通道（QMP 未连上）"
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val names = QmpSnapshots.parse(client.listsnapshots())
            withContext(Dispatchers.Main) {
                snapshots.value = names
                controlNote.value = when {
                    names.isEmpty() -> "这块盘上没有快照（raw 盘需要覆盖层才能存）"
                    else -> "选中一个快照即可回滚"
                }
            }
        }
    }

    private fun loadSnapshot(name: String) {
        val client = qmp ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val result = client.loadSnapshot(name)
            val state = client.status()
            withContext(Dispatchers.Main) {
                snapshots.value = emptyList()
                paused.value = state == "paused"
                controlNote.value = result.fold(
                    onSuccess = { "已回滚到 $name（QEMU）" },
                    onFailure = { it.message ?: "回滚失败" }
                )
            }
        }
    }

    private fun guestHint(): String {
        val log = serialLog ?: return "QEMU 已启动，客户机尚未输出画面"
        val tail = runCatching { log.readLines().takeLast(3).joinToString(" · ") }.getOrDefault("")
        return if (tail.isBlank()) "QEMU 已启动，客户机尚未输出画面（串口无输出）"
        else "客户机尚未输出画面 · 串口：$tail"
    }

    private fun fallbackToWeb(reason: String) {
        if (fallback.path != VncDisplayFallback.Path.NATIVE) return
        fallback.nativeFailed(reason)
        modeReason.value = fallback.reason
        client?.stop()
        client = null
        switchWeb(VncDisplayFallback.Path.WEB_CUSTOM)
    }

    private fun fallbackToNoVnc(reason: String) {
        if (fallback.path == VncDisplayFallback.Path.NATIVE) {
            fallback.nativeFailed(reason)
        }
        val alreadyNoVnc = mode.value == VncDisplayFallback.Path.NOVNC
        fallback.webFailed(reason)
        modeReason.value = fallback.reason
        if (alreadyNoVnc) return
        switchWeb(VncDisplayFallback.Path.NOVNC)
    }

    private fun switchWeb(next: VncDisplayFallback.Path) {
        val port = qemu?.port ?: return
        handler.removeCallbacksAndMessages(null)
        bridge?.stop()
        val newBridge = VncWebSocketBridge("127.0.0.1", port)
        val bridgePort = newBridge.start()
        bridge = newBridge
        webUrl.value = if (next == VncDisplayFallback.Path.WEB_CUSTOM) {
            "file:///android_asset/qemu/webvnc/index.html?port=$bridgePort"
        } else {
            "file:///android_asset/novnc/vnc.html?host=127.0.0.1&port=$bridgePort" +
                "&autoconnect=true&resize=scale&reconnect=true"
        }
        mode.value = next
        if (next == VncDisplayFallback.Path.WEB_CUSTOM) {
            handler.postDelayed({
                if (mode.value == VncDisplayFallback.Path.WEB_CUSTOM) {
                    fallback.webTimedOut()
                    if (fallback.path == VncDisplayFallback.Path.NOVNC) {
                        modeReason.value = fallback.reason
                        switchWeb(VncDisplayFallback.Path.NOVNC)
                    }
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

    /**
     * 离开应用时把现场存一份到 `auto` 快照（只对 qcow2 有意义）。
     *
     * 这是 AndVM"暂停保存、回来接着跑"在 PC 上的等价物：下次启动点一下就回到桌面，
     * 不用再等一遍开机。raw 盘已经有 qcow2 覆盖层，所以这里实际总能存。
     */
    override fun onStop() {
        super.onStop()
        val control = qmp ?: return
        if (!control.isConnected() || paused.value) return
        Thread {
            runCatching { control.saveSnapshot(AUTO_SNAPSHOT) }
            val list = runCatching { QmpSnapshots.parse(control.listsnapshots()) }.getOrDefault(emptyList())
            runOnUiThread { if (list.isNotEmpty()) snapshots.value = list }
        }.start()
    }

    /** 画中画：客机画面浮在当前应用之上，和 AndVM 的悬浮窗一个意思，不用弹窗权限。 */
    private fun enterFloat() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
            controlNote.value = "这台设备不支持画中画"
            return
        }
        runCatching {
            enterPictureInPictureMode(
                android.app.PictureInPictureParams.Builder()
                    .setAspectRatio(android.util.Rational(16, 9))
                    .build()
            )
        }.onFailure { controlNote.value = "进入画中画失败：${it.message}" }
    }

    private fun flingLastSnapshot() {
        val control = qmp ?: return
        val name = snapshots.value.firstOrNull { it == AUTO_SNAPSHOT } ?: snapshots.value.lastOrNull() ?: return
        Thread {
            val result = control.loadSnapshot(name)
            runOnUiThread {
                if (result.isSuccess) {
                    paused.value = false
                    controlNote.value = "已回到 $name"
                } else {
                    controlNote.value = "恢复失败：${result.exceptionOrNull()?.message}"
                }
            }
        }.start()
    }

    override fun onDestroy() {
        capture?.stop()
        capture = null
        runCatching { qmp?.close() }
        qmp = null
        qmpReady.value = false
        qmpPath?.let { runCatching { java.io.File(it).delete() } }
        handler.removeCallbacksAndMessages(null)
        QemuSessionService.stop(this)
        clipWatch?.let { listener ->
            runCatching {
                (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                    ?.removePrimaryClipChangedListener(listener)
            }
        }
        clipWatch = null
        hostBridge = null
        bridge?.stop()
        client?.stop()
        qemu?.stop()
        bridge = null
        client = null
        qemu = null
        super.onDestroy()
    }
}

/** 右上角的一条控制条：暂停 / 继续、快照、宿主桥地址。没连上 QMP 时按钮是灰的。 */
@androidx.compose.runtime.Composable
private fun ControlStrip(
    paused: Boolean,
    note: String,
    hasQmp: Boolean,
    onPause: () -> Unit,
    onSnapshot: () -> Unit,
    onSnapshots: () -> Unit,
    onRestore: (String) -> Unit,
    snapshots: List<String>,
    onBridge: () -> Unit,
    clipboardOn: Boolean,
    onClipboard: () -> Unit,
    onFloat: () -> Unit,
    onResumeLast: () -> Unit,
    hasLast: Boolean,
    forwards: String,
    modifier: Modifier = Modifier
) {
    androidx.compose.foundation.layout.Column(
        modifier,
        horizontalAlignment = Alignment.End
    ) {
        androidx.compose.foundation.layout.Row(
            Modifier.horizontalScroll(rememberScrollState())
        ) {
            ControlChip(if (paused) "继续" else "暂停", hasQmp, onPause)
            androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp))
            ControlChip("快照", hasQmp, onSnapshot)
            androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp))
            ControlChip("回滚", hasQmp, onSnapshots)
            androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp))
            ControlChip("宿主桥", true, onBridge)
            androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp))
            ControlChip(if (clipboardOn) "剪贴板 开" else "剪贴板 关", true, onClipboard)
            androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp))
            ControlChip("悬浮", true, onFloat)
            androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp))
            ControlChip("回到上次", hasLast, onResumeLast)
        }
        snapshots.forEach { name ->
            androidx.compose.foundation.layout.Spacer(Modifier.size(4.dp))
            ControlChip("↺ $name", true) { onRestore(name) }
        }
        if (forwards.isNotBlank()) {
            androidx.compose.foundation.layout.Spacer(Modifier.size(4.dp))
            BasicText(
                forwards,
                style = TextStyle(color = Color.White, fontSize = 10.sp),
                modifier = Modifier
                    .background(Color(0xAA000000))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
        if (note.isNotBlank()) {
            BasicText(
                note,
                style = TextStyle(color = Color.White, fontSize = 11.sp),
                modifier = Modifier
                    .padding(top = 6.dp)
                    .background(Color(0xAA000000))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

@androidx.compose.runtime.Composable
private fun ControlChip(text: String, enabled: Boolean, onClick: () -> Unit) {
    BasicText(
        text,
        style = TextStyle(
            color = if (enabled) Color.White else Color(0x66FFFFFF),
            fontSize = 11.sp
        ),
        modifier = Modifier
            .background(Color(0xAA000000))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    )
}
