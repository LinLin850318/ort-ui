// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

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
        private const val ADB_HOST_PORT = 5555
        private const val ADB_HINT = "ADB：在电脑上执行 adb forward tcp:5555 tcp:5555，再 adb connect 127.0.0.1:5555"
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
    private var halBridge: com.ortui.hal.HalBridge? = null
    private var qmpPath: String? = null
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
                    onAdb = { controlNote.value = ADB_HINT },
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
                // 运行时读取策略与 root 状态：引擎不是界面开关，是启动路径的一部分。
                val policy = com.ortui.hal.DevicePolicy.parse(
                    getSharedPreferences("ort-ui", MODE_PRIVATE).getString("device-policy", null)
                )
                val root = com.ortui.vm.RootProbe.inspect()
                val plan = com.ortui.vm.FullSystemEngine.plan(root, policy, kvm = false)
                val guestFile = com.ortui.vm.EngineRouterGuest.of(this@QemuVncActivity, image)
                val choice = com.ortui.vm.EngineRouter.choose(
                    root, guestFile, com.ortui.vm.VenusEngine.available(this@QemuVncActivity)
                )
                Log.i(TAG, "engine=" + choice.kind + " reason=" + choice.reason)
                if ((choice.kind == com.ortui.vm.EngineKind.VENUS ||
                        choice.kind == com.ortui.vm.EngineKind.VENUS_KERNEL) && guestFile != null) {
                    // 无 root 的静态 ELF 客机：不走 QEMU，直接在进程内解释执行。
                    val venus = com.ortui.vm.VenusEngine.binary(this@QemuVncActivity)
                    // Aurora：Venus 自己起 RFB 服务，画面走同一套 RfbClient 显示，
                    // 不再依赖 QEMU 的 -vnc。
                    val vncPort = com.ortui.qemu.QemuConfig.freePort()
                    val gpu = com.ortui.vm.VenusEngine.DEFAULT_GPU_WIDTH to
                        com.ortui.vm.VenusEngine.DEFAULT_GPU_HEIGHT
                    val cmd = if (choice.kind == com.ortui.vm.EngineKind.VENUS_KERNEL)
                        com.ortui.vm.VenusEngine.kernelCommand(
                            venus, guestFile, memMb = 512, vncPort = vncPort, gpu = gpu
                        )
                    else
                        com.ortui.vm.VenusEngine.command(
                            venus, guestFile, vncPort = vncPort, gpu = gpu
                        )
                    val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                    // 等 RFB 端口真的起来再连：起来就立刻走，别空转满 4 秒。
                    var rfbUp = false
                    for (i in 0 until 60) {
                        if (!proc.isAlive) break
                        rfbUp = runCatching {
                            java.net.Socket("127.0.0.1", vncPort).use { }
                            true
                        }.getOrDefault(false)
                        if (rfbUp) break
                        Thread.sleep(100)
                    }
                    if (!rfbUp) Log.w(TAG, "venus: RFB $vncPort 未在 6s 内监听，仍尝试连接")
                    val reader = Thread {
                        proc.inputStream.bufferedReader().forEachLine { line ->
                            Log.i("venus", line)
                            runOnUiThread { status.value = "Venus: $line" }
                        }
                    }
                    reader.isDaemon = true
                    reader.start()
                    withContext(Dispatchers.Main) {
                        status.value = "Aurora 画面：127.0.0.1:$vncPort"
                        startNative(vncPort)
                    }
                    val code = proc.waitFor()
                    withContext(Dispatchers.Main) {
                        status.value = "Venus 客机退出（$code）"
                    }
                    return@launch
                }
                if (!plan.ready) {
                    Log.w(TAG, "整机引擎降级：" + plan.blockers.joinToString("; "))
                }
                var config = QemuConfig.fromImage(this@QemuVncActivity, image)
                    .copy(
                        dataDir = QemuLocator.dataDir(this@QemuVncActivity),
                        adbPort = ADB_HOST_PORT,
                        qmpSocket = socket,
                        policy = policy
                    )
                // 客机 HAL 桥先起：QEMU 的 chardev 是客户端，socket 不在会直接判失败。
                val halDir = java.io.File(filesDir, "hal/${image.id}")
                val hal = com.ortui.hal.HalBridge(this@QemuVncActivity, halDir, policy) { line ->
                    Log.i(TAG, "hal: $line")
                }
                halBridge = hal
                hal.start()
                // 只把策略允许的口交给 QEMU，DENY 的设备不进命令行。
                config = config.copy(
                    halPorts = com.ortui.qemu.HalPort.standard(halDir).filter { port ->
                        port.channel == com.ortui.hal.HalProtocol.CH_CONTROL ||
                            com.ortui.hal.GuestDevice.ofChannel(port.channel)
                                ?.let { policy.allows(it) } != false
                    }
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
                    val gate = if (plan.ready) null
                    else "整机引擎需要 root；当前以 TCG 兼容模式启动（无 KVM、SurfaceFlinger 可能较慢）"
                    status.value = listOfNotNull(config.experimentalNote, gate).joinToString(" · ")
                        .ifEmpty { "启动 QEMU…" }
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
        halBridge?.stop()
        halBridge = null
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

    override fun onDestroy() {
        capture?.stop()
        capture = null
        runCatching { qmp?.close() }
        qmp = null
        qmpReady.value = false
        qmpPath?.let { runCatching { java.io.File(it).delete() } }
        handler.removeCallbacksAndMessages(null)
        halBridge?.stop()
        halBridge = null
        bridge?.stop()
        client?.stop()
        qemu?.stop()
        bridge = null
        client = null
        qemu = null
        super.onDestroy()
    }
}

/** 右上角的一条控制条：暂停 / 继续、快照、ADB 提示。没连上 QMP 时按钮是灰的。 */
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
    onAdb: () -> Unit,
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
            ControlChip("ADB", true, onAdb)
        }
        snapshots.forEach { name ->
            androidx.compose.foundation.layout.Spacer(Modifier.size(4.dp))
            ControlChip("↺ $name", true) { onRestore(name) }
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
