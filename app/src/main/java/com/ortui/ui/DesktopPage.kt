// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.native.GuestAudio
import com.ortui.native.RfbClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min

/**
 * 桌面页：客机的图形界面。
 *
 * 画面来自我们自己写的 RFB 客户端（[RfbClient]）——客机里 Xvfb 出画面、x11vnc 按
 * copyrect/hextile/raw 编码发过来，这里解成 Bitmap 直接画；手指的移动、点击、滚轮、
 * 键盘按键再按同一套协议发回去。
 *
 * 这一页不做"假装连上了"：连不上就说连不上，并给出客机里那三行日志的位置。
 */
@Composable
fun DesktopPage(app: OrtApp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by app.rootfs.entries.collectAsState()
    val session by app.session.collectAsState()
    val client by app.desktop.client.collectAsState()
    val audio by app.desktop.audio.collectAsState()
    val keyboard = LocalSoftwareKeyboardController.current

    var phase by remember { mutableStateOf(Phase.NONE) }
    var note by remember { mutableStateOf<String?>(null) }
    // 默认用手机自己的分辨率与 DPI：桌面和屏幕 1:1，字才不糊；以前固定 1280×720 会被拉伸。
    val dm = context.resources.displayMetrics
    val screenGeom = remember(dm.widthPixels, dm.heightPixels) {
        val w = dm.widthPixels.coerceIn(480, 1920)
        val h = (dm.heightPixels.toLong() * w / dm.widthPixels).toInt().coerceIn(480, 1920)
        "${w}x$h"
    }
    val screenDpi = dm.densityDpi.coerceIn(120, 320)
    var geometry by remember { mutableStateOf(screenGeom) }
    var dpi by remember { mutableStateOf(screenDpi) }
    var profile by remember { mutableStateOf("light") }
    var showKeys by remember { mutableStateOf(false) }
    var rightClick by remember { mutableStateOf(false) }
    var typed by remember { mutableStateOf(TextFieldValue("")) }
    // 自动连接只做一次：用户主动断开后不该被"贴心"地又连回去。
    var autoTried by remember { mutableStateOf(false) }
    // 全屏：把工具条收起来，画面铺满；点右上角的小块退出。
    var immersive by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }

    // 有 rootfs 才谈得上桌面；有会话才知道装没装。
    LaunchedEffect(entries.size) {
        if (entries.isEmpty()) {
            phase = Phase.NONE
            return@LaunchedEffect
        }
        phase = Phase.CHECKING
        if (app.session.value == null) {
            entries.firstOrNull()?.let { app.startGuest(java.io.File(it.dir)) }
        }
    }

    // 用一条命令问客机：桌面装了没有。装了就读出配置，没装就报一个哨兵。
    LaunchedEffect(session) {
        val s = session ?: return@LaunchedEffect
        delay(1200)
        s.send("cat /etc/yg-desktop.conf 2>/dev/null | tr '\\n' ' '; echo; test -f /etc/yg-desktop.conf && echo __YG_DESKTOP_YES__ || echo __YG_DESKTOP_NO__")
    }

    // 会话输出的标记驱动状态机，不猜。
    val lines = session?.lines?.collectAsState()?.value.orEmpty()
    LaunchedEffect(lines.lastOrNull()?.text, lines.size) {
        val tail = lines.takeLast(3).joinToString("\n") { it.text }
        when {
            tail.contains("__YG_DESKTOP_NO__") -> if (phase == Phase.CHECKING || phase == Phase.NONE) phase = Phase.NEED_INSTALL
            tail.contains("__YG_DESKTOP_YES__") -> if (phase != Phase.INSTALLING && phase != Phase.STARTING) phase = Phase.INSTALLED
            tail.contains("[yg-desktop] 装好了") -> phase = Phase.INSTALLED
            else -> Unit
        }
    }

    val state = client?.state?.collectAsState()?.value ?: RfbClient.State.Idle

    // 连接成功后就进入 LIVE；失败时把原因摆出来，别让人对着黑屏猜。
    LaunchedEffect(state) {
        when (state) {
            is RfbClient.State.Live -> {
                phase = Phase.LIVE
                note = null
            }
            is RfbClient.State.Failed -> {
                if (phase == Phase.STARTING) note = state.reason
            }
            else -> Unit
        }
    }

    fun runInGuest(command: String) {
        val s = app.session.value ?: app.startGuest(
            entries.firstOrNull()?.let { java.io.File(it.dir) } ?: return
        ) ?: return
        s.send(command)
    }

    fun startDesktop() {
        if (entries.isEmpty()) return
        phase = Phase.STARTING
        note = "接上客机里的桌面（没有就起一个）…"
        // revive 而不是 start：X 还活着、只是 VNC 那层没了的时候，只重启 VNC，
        // 正在跑的窗口和程序原样留着——这才是"和在自己电脑上一样"。
        runInGuest("/usr/local/bin/yg-desktop revive $geometry $dpi; echo __YG_START_DONE__")
        scope.launch {
            // x11vnc 起来要一两秒，连不上就重试，最多 30 秒。
            repeat(30) { attempt ->
                val c = app.desktop.connect(app.desktop.activePort)
                delay(1000)
                if (c.state.value is RfbClient.State.Live) return@launch
                if (attempt == 29) {
                    note = (c.state.value as? RfbClient.State.Failed)?.reason
                        ?: "连不上 127.0.0.1:5900，看客机里 /var/log/yg-x11vnc.log"
                    phase = Phase.FAILED
                }
            }
        }
    }

    // 装过就直接连，和开机自动进桌面一样；没装才让人看到安装引导。
    LaunchedEffect(phase, session) {
        if (phase == Phase.INSTALLED && app.desktop.client.value == null && !autoTried) {
            autoTried = true
            delay(300)
            // 先纯连一次：App 被系统杀掉过、客机里的 X 还活着的场景，这样能原样接回去，
            // 不用重启桌面、也不会丢掉刚才开着的窗口。
            phase = Phase.STARTING
            note = "看看之前的桌面还在不在…"
            val probe = app.desktop.connect(app.desktop.activePort)
            repeat(4) {
                delay(400)
                if (probe.state.value is RfbClient.State.Live) {
                    note = null
                    return@LaunchedEffect
                }
            }
            if (probe.state.value is RfbClient.State.Live) return@LaunchedEffect
            app.desktop.disconnect()
            startDesktop()
        }
    }

    // 掉线（x11vnc 崩了、切后台被杀）自动接两次，仍不成才把原因摊出来。
    LaunchedEffect(phase, state) {
        if (phase == Phase.LIVE && state is RfbClient.State.Failed) {
            note = "画面断了，正在重连…"
            repeat(2) { round ->
                delay(1200L * (round + 1))
                val c = app.desktop.connect(app.desktop.activePort)
                delay(900)
                if (c.state.value is RfbClient.State.Live) {
                    note = null
                    return@LaunchedEffect
                }
            }
            phase = Phase.FAILED
            note = (app.desktop.client.value?.state?.value as? RfbClient.State.Failed)?.reason
                ?: "重连失败：看「终端」页里 yg-desktop status 的输出"
        }
    }

    // 手机 → 客机：轮询系统剪贴板，变了就按 ClientCutText 送进去（客机里 Ctrl+V 就能粘）。
    // 客机 → 手机在 DesktopRuntime 里由 ServerCutText 直接写进系统剪贴板，两个方向都通。
    LaunchedEffect(phase, client) {
        val c = client ?: return@LaunchedEffect
        if (phase != Phase.LIVE) return@LaunchedEffect
        var last = app.bridge.clipboardText()
        while (true) {
            delay(1200)
            val now = runCatching { app.bridge.clipboardText() }.getOrDefault(last)
            if (now != last) {
                last = now
                if (now.isNotEmpty() && (c.state.value is RfbClient.State.Live)) c.cutText(now)
            }
        }
    }

    // 桌面在跑就别让屏幕自己灭：看着编译输出、等安装，屏幕一黑体验就断了。
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(phase) {
        val window = (view.context as? android.app.Activity)?.window
        if (phase == Phase.LIVE) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    Box(Modifier.fillMaxSize().background(Color(0xFF05080C))) {
        // 外接键盘：直接按 Android 键值转发，方向键、Tab、Ctrl 都能用。
        if (phase == Phase.LIVE && client != null) {
            androidx.compose.foundation.layout.Box(
                Modifier
                    .fillMaxSize()
                    .focusRequester(focus)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        val native = event.nativeKeyEvent
                        val keysym = RfbClient.Keys.fromAndroid(native.keyCode, native.unicodeChar)
                        if (keysym == 0) return@onPreviewKeyEvent false
                        when (event.type) {
                            androidx.compose.ui.input.key.KeyEventType.KeyDown -> client!!.key(keysym, true)
                            androidx.compose.ui.input.key.KeyEventType.KeyUp -> client!!.key(keysym, false)
                            else -> return@onPreviewKeyEvent false
                        }
                        true
                    }
            )
        }

        when {
            phase == Phase.NONE -> SetupCard(
                title = "先装一套 Linux",
                body = "桌面需要一个 Linux 用户空间。到「系统」页装一套：内置 Alpine 最快，也可以装 Ubuntu 24.04、Deepin 25、openKylin。"
            )
            phase == Phase.LIVE && client != null -> DesktopSurface(
                client = client!!,
                rightButton = rightClick
            )
            else -> SetupCard(
                title = when (phase) {
                    Phase.STARTING -> "正在启动桌面"
                    Phase.FAILED -> "没起来"
                    Phase.INSTALLING -> "正在安装桌面"
                    else -> "装桌面"
                },
                body = when (phase) {
                    Phase.CHECKING -> "看一下客机里装没装桌面…"
                    Phase.INSTALLING -> note ?: "apk 正在下载安装，进度在「终端」页能看到。"
                    Phase.STARTING -> note ?: "等一下…"
                    Phase.FAILED -> note ?: "看客机里 /var/log/yg-x11vnc.log"
                    else -> "客机里有 Alpine 了，但还没有 X 服务器与窗口管理器。装一次就够，之后每次进来都是秒开。"
                },
                action = if (phase == Phase.FAILED) "重试" else null,
                onAction = { startDesktop() },
                extra = {
                    if (phase != Phase.STARTING && phase != Phase.INSTALLING && phase != Phase.CHECKING) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SmallPill("轻量 IceWM", profile == "light") { profile = "light" }
                            SmallPill("Xfce4 全套", profile == "full") { profile = "full" }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(
                                screenGeom to "本机",
                                "1024x768" to "1024×768",
                                "1280x720" to "1280×720",
                                "1600x900" to "1600×900",
                                "1920x1080" to "1920×1080"
                            ).forEach { (g, label) ->
                                SmallPill(label, geometry == g) { geometry = g }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        ActionButton("安装桌面环境", Modifier.fillMaxWidth(), primary = true) {
                            phase = Phase.INSTALLING
                            note = "apk 正在下载并安装，慢的话几分钟；进度在「终端」页能看到。"
                            runInGuest("/usr/local/bin/yg-desktop install $profile; echo __YG_INSTALL_DONE__")
                        }
                        Spacer(Modifier.height(8.dp))
                        ActionButton("已经装过，直接启动", Modifier.fillMaxWidth(), primary = false) {
                            startDesktop()
                        }
                    } else {
                        ActionButton("取消等待", Modifier.fillMaxWidth(), primary = false) {
                            autoTried = true
                            app.desktop.disconnect()
                            phase = Phase.INSTALLED
                            note = null
                        }
                    }
                }
            )
        }

        // 顶部工具条：只在有画面时才铺，免得挡住安装引导。
        if (phase == Phase.LIVE && client != null && !immersive) {
            DesktopToolbar(
                client = client!!,
                audio = audio,
                showKeys = showKeys,
                rightClick = rightClick,
                onKeyboard = {
                    showKeys = !showKeys
                    if (showKeys) {
                        focus.requestFocus()
                        keyboard?.show()
                    } else {
                        keyboard?.hide()
                    }
                },
                onRightClick = { rightClick = !rightClick },
                onPaste = {
                    val text = app.bridge.clipboardText()
                    if (text.isNotEmpty()) {
                        client!!.cutText(text)
                        note = "已把手机的剪贴板送进客机（客机里 Ctrl+V 粘贴）"
                    } else {
                        note = "手机剪贴板是空的"
                    }
                },
                onCopy = {
                    note = "客机里 Ctrl+C 的内容会自动写进手机剪贴板；直接用手机的粘贴即可"
                },
                onStatus = {
                    val c = client!!
                    val a = audio
                    note = "画面：等待 ${c.waitP50}ms · 绘制 ${c.paintP50}ms（p95 ${c.paintP95}ms）· 编码 ${c.encodingName} · 脏区 ${c.dirtyAvg / 10}%" +
                        " ｜ 声音：延迟 ${a?.latencyMs ?: 0}ms · 缓冲 ${a?.bufferMs ?: 0}ms" +
                        " ｜ 诊断已打到「终端」页"
                    runInGuest("/usr/local/bin/yg-desktop status; echo __YG_STATUS_DONE__")
                },
                onLogs = {
                    runInGuest("/usr/local/bin/yg-desktop logs 12; echo __YG_LOGS_DONE__")
                    note = "最近日志已打到「终端」页"
                },
                onReconnect = {
                    note = "重连中…"
                    scope.launch {
                        val c = app.desktop.connect(app.desktop.activePort)
                        delay(1200)
                        if (c.state.value is RfbClient.State.Live) note = null
                        else note = (c.state.value as? RfbClient.State.Failed)?.reason ?: "还是连不上"
                    }
                },
                onImmersive = { immersive = true },
                onClose = {
                    autoTried = true
                    app.desktop.disconnect()
                    runInGuest("/usr/local/bin/yg-desktop stop")
                    phase = Phase.INSTALLED
                    note = "已断开；点「已经装过，直接启动」可以再接回来"
                }
            )
        }

        // 软键盘的中转：IME 打的字逐字转成 keysym 发进客机。
        if (phase == Phase.LIVE && client != null && showKeys) {
            BasicTextField(
                value = typed,
                onValueChange = { value ->
                    val old = typed.text
                    val new = value.text
                    if (new.length > old.length) {
                        new.removePrefix(old).forEach { ch ->
                            val cp = ch.code
                            if (cp > 0) {
                                // Latin-1 直接用码点；中文等用 X11 的 Unicode keysym 形式。
                                val keysym = if (cp <= 0xFF) cp else 0x01000000 or cp
                                client!!.keyTap(keysym)
                            }
                        }
                    } else if (new.length < old.length) {
                        repeat(old.length - new.length) { client!!.keyTap(RfbClient.Keys.BACKSPACE) }
                    }
                    typed = TextFieldValue("")
                },
                modifier = Modifier
                    .size(1.dp, 1.dp)
                    .focusRequester(focus),
                textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
                cursorBrush = SolidColor(Color.Transparent)
            )
            SpecialKeysBar(
                modifier = Modifier.align(Alignment.BottomCenter),
                onKey = { down, keysym -> client!!.key(keysym, down) },
                onTap = { keysym -> client!!.keyTap(keysym) }
            )
        }

        if (phase == Phase.LIVE && immersive) {
            BasicText(
                "退出全屏",
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x99000000))
                    .clickable { immersive = false }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                style = TextStyle(color = Color(0xFFCFE3EC), fontSize = 10.sp)
            )
        }

        note?.let { text ->
            BasicText(
                text,
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 16.dp, vertical = 96.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xE60B1117))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
            )
        }
    }
}

private enum class Phase { NONE, CHECKING, NEED_INSTALL, INSTALLED, INSTALLING, STARTING, LIVE, FAILED }

/** 画面本体：位图 + 手势。 */
@Composable
private fun DesktopSurface(client: RfbClient, rightButton: Boolean) {
    val frame by client.frame.collectAsState()
    val state by client.state.collectAsState()
    val live = state as? RfbClient.State.Live ?: return
    val bitmap: Bitmap? = client.bitmap
    val rightMode = rightButton

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()
        val scale = min(boxW / live.width, boxH / live.height)
        val drawW = live.width * scale
        val drawH = live.height * scale
        val dx = (boxW - drawW) / 2f
        val dy = (boxH - drawH) / 2f

        fun toFb(pos: Offset): Pair<Int, Int> {
            val x = ((pos.x - dx) / scale).toInt().coerceIn(0, live.width - 1)
            val y = ((pos.y - dy) / scale).toInt().coerceIn(0, live.height - 1)
            return x to y
        }

        // tick 参与 key，让每帧都重新包一次 ImageBitmap（Bitmap 本身不重建）。
        val image = remember(frame) { bitmap?.asImageBitmap() }

        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(live.width, live.height, rightMode) {
                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        var lastPos = first.position
                        var moved = false
                        var twoFinger = false
                        var longDone = false
                        var lastScrollY = 0f
                        var maxPointers = 1
                        val downAt = System.currentTimeMillis()
                        // 按下即按下左键（或右键模式下的右键），拖拽就是拖拽。
                        client.pointer(
                            toFb(first.position).first,
                            toFb(first.position).second,
                            if (rightMode) 4 else 1
                        )
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.size > maxPointers) maxPointers = pressed.size
                            if (pressed.size >= 2) {
                                twoFinger = true
                                val avgY = pressed.map { it.position.y }.average().toFloat()
                                if (lastScrollY == 0f) {
                                    lastScrollY = avgY
                                } else {
                                    val dyScroll = avgY - lastScrollY
                                    if (abs(dyScroll) > 12f) {
                                        // RFB 滚轮：mask 8 = 上滚，16 = 下滚。手指往下拖=内容回看=上滚。
                                        val button = if (dyScroll > 0) 8 else 16
                                        client.pointer(toFb(lastPos).first, toFb(lastPos).second, button)
                                        client.pointer(toFb(lastPos).first, toFb(lastPos).second, 0)
                                        lastScrollY = avgY
                                    }
                                }
                                event.changes.forEach { it.consume() }
                                continue
                            }
                            if (pressed.isEmpty()) break
                            val change = pressed.first()
                            if ((change.position - lastPos).getDistance() > 2f) {
                                moved = true
                                lastPos = change.position
                                val (x, y) = toFb(change.position)
                                client.pointer(x, y, if (rightMode) 4 else 1)
                                change.consume()
                            } else if (!moved && !longDone &&
                                System.currentTimeMillis() - downAt > 600
                            ) {
                                // 长按 600ms = 右键菜单：松开左键，在原地单击右键。
                                // 不用先切「右键模式」再点，这是触屏用桌面最常做的一件事。
                                val (x, y) = toFb(lastPos)
                                client.pointer(x, y, 0)
                                client.pointer(x, y, 4)
                                client.pointer(x, y, 0)
                                longDone = true
                            }
                        }
                        val (x, y) = toFb(lastPos)
                        if (!longDone) {
                            client.pointer(x, y, 0)
                            if (maxPointers >= 3) {
                                // 三指轻点 = 中键（粘贴、关标签页这些习惯都靠它）。
                                client.pointer(x, y, 2)
                                client.pointer(x, y, 0)
                            } else if (!twoFinger && !rightMode) {
                                // 台面上点一下：按下已经发过了，这里补一次干净的单击。
                                client.pointer(x, y, 1)
                                client.pointer(x, y, 0)
                            }
                        }
                    }
                }
        ) {
            if (image != null) {
                drawImage(
                    image = image,
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(live.width, live.height),
                    dstOffset = IntOffset(dx.toInt(), dy.toInt()),
                    dstSize = IntSize(drawW.toInt(), drawH.toInt()),
                    filterQuality = FilterQuality.Low
                )
            }
        }

        // 画面外的留白画成深色，避免和桌面内容混在一起。
        // （用两个细边条而不是整块遮罩，省一层重绘。）
    }
}

@Composable
private fun SetupCard(
    title: String,
    body: String,
    action: String? = null,
    onAction: () -> Unit = {},
    extra: @Composable () -> Unit = {}
) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    title,
                    style = TextStyle(color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                )
                Spacer(Modifier.height(8.dp))
                BasicText(
                    body,
                    style = TextStyle(color = TextMuted, fontSize = 12.sp, lineHeight = 18.sp)
                )
                if (action != null) {
                    Spacer(Modifier.height(12.dp))
                    ActionButton(action, Modifier.fillMaxWidth(), primary = true, onClick = onAction)
                }
                Spacer(Modifier.height(12.dp))
                extra()
            }
        }
    }
}

@Composable
private fun DesktopToolbar(
    client: RfbClient,
    audio: GuestAudio?,
    showKeys: Boolean,
    rightClick: Boolean,
    onKeyboard: () -> Unit,
    onRightClick: () -> Unit,
    onPaste: () -> Unit,
    onCopy: () -> Unit,
    onStatus: () -> Unit,
    onLogs: () -> Unit,
    onReconnect: () -> Unit,
    onImmersive: () -> Unit,
    onClose: () -> Unit
) {
    val state by client.state.collectAsState()
    val live = state as? RfbClient.State.Live
    Row(
        Modifier
            .fillMaxWidth()
            .padding(8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xCC0B1117))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatusChip(
            text = live?.let { "${it.width}×${it.height}" } ?: "连接中",
            active = live != null,
            warn = live == null
        )
        Spacer(Modifier.width(6.dp))
        ToolChip("键盘", showKeys, onKeyboard)
        ToolChip("右键", rightClick, onRightClick)
        ToolChip("粘贴", false, onPaste)
        ToolChip("状态", false, onStatus)
        ToolChip("日志", false, onLogs)
        ToolChip("重连", false, onReconnect)
        ToolChip("全屏", false, onImmersive)
        // 声音：点一下静音/取消静音；右边那条小电平只说明"客机到底有没有在响"。
        AudioChip(audio)
        Spacer(Modifier.weight(1f))
        BasicText(
            "${client.updates}f · ${client.bytesIn / 1024}KB · ${client.encodingName} · 脏 ${client.dirtyAvg / 10}% · 画 ${client.paintP50}ms" +
                (audio?.let { " · 声 ${it.latencyMs}ms" } ?: ""),
            style = TextStyle(color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        )
        Spacer(Modifier.width(8.dp))
        ToolChip("断开", false, onClose)
    }
}

/** 声音开关 + 电平条。电平条存在的意义：静音时也能确认客机在放东西（而不是没装 pulseaudio）。 */
@Composable
private fun AudioChip(audio: GuestAudio?) {
    val level by (audio?.level ?: remember { kotlinx.coroutines.flow.MutableStateFlow(0f) }).collectAsState()
    val state by (audio?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow<GuestAudio.State>(GuestAudio.State.Idle) }).collectAsState()
    var muted by remember(audio) { mutableStateOf(audio?.muted ?: false) }
    val live = state is GuestAudio.State.Live
    Row(verticalAlignment = Alignment.CenterVertically) {
        BasicText(
            if (muted) "静音" else "声音",
            Modifier
                .padding(horizontal = 2.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (live && !muted) Jade.copy(alpha = 0.2f) else Color(0x14FFFFFF))
                .clickable {
                    muted = !muted
                    audio?.muted = muted
                }
                .padding(horizontal = 8.dp, vertical = 6.dp),
            style = TextStyle(color = if (muted) TextMuted else if (live) Jade else TextMain, fontSize = 11.sp)
        )
        Spacer(Modifier.width(4.dp))
        Box(
            Modifier
                .width(26.dp)
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Color(0x22FFFFFF))
        ) {
            Box(
                Modifier
                    .fillMaxWidth(level.coerceIn(0f, 1f))
                    .height(3.dp)
                    .background(if (muted) TextMuted.copy(alpha = 0.4f) else Jade)
            )
        }
    }
}

@Composable
private fun ToolChip(label: String, active: Boolean, onClick: () -> Unit) {
    BasicText(
        label,
        Modifier
            .padding(horizontal = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) Jade.copy(alpha = 0.2f) else Color(0x14FFFFFF))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        style = TextStyle(color = if (active) Jade else TextMain, fontSize = 11.sp)
    )
}

@Composable
private fun SmallPill(label: String, active: Boolean, onClick: () -> Unit) {
    BasicText(
        label,
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) Jade.copy(alpha = 0.18f) else InkRaised)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp),
        style = TextStyle(color = if (active) Jade else TextMuted, fontSize = 10.sp)
    )
}

/** 特殊键行：手机键盘上没有 Esc/Tab/Ctrl/方向键，这一行补上。 */
@Composable
private fun SpecialKeysBar(
    modifier: Modifier = Modifier,
    onKey: (Boolean, Int) -> Unit,
    onTap: (Int) -> Unit
) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xE60B1117))
            .padding(horizontal = 6.dp, vertical = 6.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        listOf(
            "Esc" to RfbClient.Keys.ESCAPE,
            "Tab" to RfbClient.Keys.TAB,
            "Ctrl" to RfbClient.Keys.CTRL_L,
            "Alt" to RfbClient.Keys.ALT_L,
            "Win" to RfbClient.Keys.SUPER_L,
            "←" to RfbClient.Keys.LEFT,
            "↑" to RfbClient.Keys.UP,
            "↓" to RfbClient.Keys.DOWN,
            "→" to RfbClient.Keys.RIGHT,
            "Home" to RfbClient.Keys.HOME,
            "End" to RfbClient.Keys.END,
            "PgUp" to RfbClient.Keys.PAGE_UP,
            "PgDn" to RfbClient.Keys.PAGE_DOWN,
            "Del" to RfbClient.Keys.DELETE,
            "Enter" to RfbClient.Keys.RETURN,
            "⌫" to RfbClient.Keys.BACKSPACE
        ).forEach { (label, keysym) ->
            if (label == "Ctrl" || label == "Alt" || label == "Win") {
                // 修饰键要按下-抬起分开，才能和后面的字母组合。
                ModifierKey(label) { down -> onKey(down, keysym) }
            } else {
                BasicText(
                    label,
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0x14FFFFFF))
                        .clickable { onTap(keysym) }
                        .padding(horizontal = 9.dp, vertical = 8.dp),
                    style = TextStyle(color = TextMain, fontSize = 11.sp)
                )
            }
        }
    }
}

@Composable
private fun ModifierKey(label: String, onChange: (Boolean) -> Unit) {
    // 点一下按住、再点一下松开：触屏上没法同时按住 Ctrl 再敲软键盘，锁存比长按实用。
    var down by remember { mutableStateOf(false) }
    BasicText(
        label,
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (down) Jade.copy(alpha = 0.3f) else Color(0x14FFFFFF))
            .clickable {
                down = !down
                onChange(down)
            }
            .padding(horizontal = 9.dp, vertical = 8.dp),
        style = TextStyle(color = if (down) Jade else TextMain, fontSize = 11.sp)
    )
}
