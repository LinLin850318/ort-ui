// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui.pages

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.native.GuestAudio
import com.ortui.native.RfbClient
import com.ortui.ui.LocalSnack
import com.ortui.ui.UiNav
import com.ortui.ui.Tab
import com.ortui.ui.kit.GhostButton
import com.ortui.ui.kit.HeroCard
import com.ortui.ui.kit.KeyValue
import com.ortui.ui.kit.Panel
import com.ortui.ui.kit.PrimaryButton
import com.ortui.ui.kit.SectionTitle
import com.ortui.ui.kit.StatusPill
import com.ortui.ui.kit.Tone
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min

/**
 * 桌面页：客机画面。
 *
 * 逻辑沿用之前那套（先探测旧桌面 → 没有就 revive → 连 RFB），这里只把外壳换成
 * Material 3，并把上一版混在一起的状态彻底拆开：**未装 / 正在起 / 已连上 / 失败**
 * 四种状态各有一块自己的 UI，不再出现"黑屏但按钮都在"的情况。
 */
@Composable
fun DesktopPage(app: OrtApp) {
    val snack = LocalSnack.current
    val scope = rememberCoroutineScope()
    val entries by app.rootfs.entries.collectAsState()
    val client by app.desktop.client.collectAsState()
    val audio by app.desktop.audio.collectAsState()

    // 桌面按系统分开：每套系统有自己的会话、自己的显示号（5900+n）、自己的画面。
    // 选中的这套决定"这一页看谁"，切走别的系统的桌面不会被踢掉。
    var selectedId by remember { mutableStateOf<String?>(null) }
    // 默认挑"内置桌面版"（离线、图形栈齐全），而不是列表里随便第一套。
    // 之前装过 Ubuntu 的机器上，第一套往往是没有图形栈的旧环境，点进来必然连不上 :5900，
    // 用户看到的就是"桌面还是不行"。
    val selected = entries.firstOrNull { it.id == selectedId }
        ?: entries.firstOrNull { it.id == "alpine" }
        ?: entries.firstOrNull()
    // 会话在 LaunchedEffect 里起（后台线程），不在 composition 里起：在 remember 里直接
    // 拉 proot 会在切系统时把界面冻住几秒。
    var session by remember(selected?.id) { mutableStateOf<com.ortui.native.ShellSession?>(null) }

    var phase by remember { mutableStateOf(Phase.NONE) }
    var note by remember { mutableStateOf<String?>(null) }
    var showKeys by remember { mutableStateOf(false) }
    var rightClick by remember { mutableStateOf(false) }
    var typed by remember { mutableStateOf("") }
    var autoTried by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }

    val port = selected?.let { app.deskPortOf(it.id) } ?: 5900

    val dm = androidx.compose.ui.platform.LocalContext.current.resources.displayMetrics
    var geometry by remember(dm.widthPixels, dm.heightPixels) {
        val w = dm.widthPixels.coerceIn(480, 1920)
        val h = (dm.heightPixels.toLong() * w / dm.widthPixels).toInt().coerceIn(480, 1920)
        mutableStateOf("${w}x$h")
    }
    var dpi by remember(dm.densityDpi) { mutableStateOf(dm.densityDpi.coerceIn(120, 320)) }

    val state = client?.state?.collectAsState()?.value ?: RfbClient.State.Idle
    // 每帧都会刷新，这两个数字直接读就行（Int，不是 StateFlow）。
    val frameStats = client?.let { c -> "画 ${c.paintP50}ms · 等 ${c.waitP50}ms" } ?: ""

    fun runInGuest(command: String) {
        // 会话可能还在后台起（guestSessionFor 是异步启动），这时再问一次直接拿到对象，
        // 命令会排在握手完成后发出去，不会"点了没反应"。
        val s = app.session.value
            ?: selected?.let { app.guestSessionFor(java.io.File(it.dir), focus = true) }
            ?: return
        // 端口跟系统绑定：同一台手机上开两套系统的桌面，不会抢 5900。
        s.send("export YG_RFB_PORT=$port; " + command)
    }

    fun startDesktop() {
        if (selected == null) return
        phase = Phase.STARTING
        note = "接上 ${selected.name} 里的桌面（没有就起一个）…"
        app.guestSessionFor(java.io.File(selected.dir), focus = true)
        app.desktop.activePort = port
        runInGuest("/usr/local/bin/yg-desktop revive $geometry $dpi; echo __YG_START_DONE__")
        scope.launch {
            repeat(30) { i ->
                attempt = i + 1
                val c = app.desktop.connect(port)
                delay(1000)
                if (c.state.value is RfbClient.State.Live) {
                    phase = Phase.LIVE
                    note = null
                    return@launch
                }
                if (i == 29) {
                    note = (c.state.value as? RfbClient.State.Failed)?.reason
                        ?: "连不上 127.0.0.1:$port"
                    phase = Phase.FAILED
                }
            }
        }
    }

    // 一进来就问一次客机：这套系统的桌面装了没有。选别的系统要重新问。
    LaunchedEffect(selected?.id) {
        autoTried = false
        app.desktop.disconnect()
        if (entries.isEmpty() || selected == null) {
            phase = Phase.NONE
            return@LaunchedEffect
        }
        app.desktop.activePort = port
        // 选中哪套就把哪套接到前面来（别的系统的会话不动，它的桌面继续跑）。
        session = app.guestSessionFor(java.io.File(selected.dir), focus = true)
        phase = Phase.CHECKING
        // 客机要是根本不出声（rootfs 坏了 / proot 起不来），这里必须自己超时收场，
        // 不能把用户永远留在"正在问客机…"那条进度条上。
        delay(12_000)
        if (phase == Phase.CHECKING) {
            val tail = app.session.value?.lines?.value?.takeLast(2)?.joinToString(" / ") { it.text }
            note = "客机 12 秒没有回话" + if (tail.isNullOrBlank()) "（终端里也没有输出）" else "：${tail.take(120)}"
            phase = Phase.FAILED
        }
    }

    LaunchedEffect(session) {
        val s = session ?: return@LaunchedEffect
        delay(1200)
        s.send(
            "cat /etc/yg-desktop.conf 2>/dev/null | tr '\\n' ' '; echo; " +
                "test -f /etc/yg-desktop.conf && echo __YG_DESKTOP_YES__ || echo __YG_DESKTOP_NO__"
        )
    }

    // 会话自己报错（proot 起不来 / 15 秒没握手）就别干等了，直接把原因摆到页面上。
    val sessionFailure = session?.failure?.collectAsState()?.value
    LaunchedEffect(sessionFailure) {
        val f = sessionFailure ?: return@LaunchedEffect
        note = f
        if (phase == Phase.CHECKING || phase == Phase.STARTING || phase == Phase.INSTALLING) {
            phase = Phase.FAILED
        }
    }

    val lines = session?.lines?.collectAsState()?.value.orEmpty()
    LaunchedEffect(lines.size) {
        val tail = lines.takeLast(3).joinToString("\n") { it.text }
        when {
            tail.contains("__YG_DESKTOP_NO__") -> if (phase == Phase.CHECKING) phase = Phase.NEED_INSTALL
            tail.contains("__YG_DESKTOP_YES__") -> if (phase != Phase.INSTALLING) phase = Phase.INSTALLED
            tail.contains("[yg-desktop] 装好了") -> phase = Phase.INSTALLED
        }
    }

    LaunchedEffect(state) {
        when (state) {
            is RfbClient.State.Live -> {
                phase = Phase.LIVE
                note = null
            }
            is RfbClient.State.Failed -> if (phase == Phase.STARTING) note = state.reason
            else -> Unit
        }
    }

    // 装过就直接连（先纯连一次，能接回旧会话）。
    LaunchedEffect(phase, selected?.id) {
        if (phase == Phase.INSTALLED && app.desktop.client.value == null && !autoTried) {
            autoTried = true
            phase = Phase.STARTING
            note = "看看 ${selected?.name ?: ""} 之前的桌面还在不在…"
            val probe = app.desktop.connect(port)
            repeat(4) {
                delay(400)
                if (probe.state.value is RfbClient.State.Live) {
                    phase = Phase.LIVE
                    note = null
                    return@LaunchedEffect
                }
            }
            app.desktop.disconnect()
            startDesktop()
        }
    }

    // 剪贴板：手机 → 客机
    LaunchedEffect(phase, client) {
        val c = client ?: return@LaunchedEffect
        if (phase != Phase.LIVE) return@LaunchedEffect
        var last = runCatching { app.bridge.clipboardText() }.getOrDefault("")
        while (true) {
            delay(1200)
            val now = runCatching { app.bridge.clipboardText() }.getOrDefault(last)
            if (now != last) {
                last = now
                if (now.isNotEmpty() && c.state.value is RfbClient.State.Live) c.cutText(now)
            }
        }
    }

    // 桌面在跑就别让屏幕灭
    val view = LocalView.current
    DisposableEffect(phase) {
        val window = (view.context as? android.app.Activity)?.window
        val keepOn = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (phase == Phase.LIVE) window?.addFlags(keepOn) else window?.clearFlags(keepOn)
        onDispose { window?.clearFlags(keepOn) }
    }

    // 同终端页：底栏浮在画面之上，画面和操作条都要让出它的高度。
    Column(Modifier.fillMaxSize().padding(bottom = 88.dp)) {
    if (entries.isNotEmpty()) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            entries.forEach { e ->
                val on = e.id == selected?.id
                val p = app.deskPortOf(e.id)
                Surface(
                    onClick = { if (!on) selectedId = e.id },
                    shape = RoundedCornerShape(50),
                    color = if (on) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        "${e.name} · :${p}",
                        Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = TextStyle(
                            fontSize = 11.5.sp,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal
                        )
                    )
                }
            }
        }
    }

    when (phase) {
        Phase.NONE -> Panel {
            HeroCard {
                Text("还没有系统", style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold))
                Spacer(Modifier.height(4.dp))
                Text(
                    "桌面跑在客机里：先装一套系统，这里才有画面可连。",
                    style = TextStyle(fontSize = 12.sp, lineHeight = 18.sp)
                )
                Spacer(Modifier.height(10.dp))
                PrimaryButton("去装系统") { UiNav.go(Tab.SYSTEMS) }
            }
        }

        Phase.CHECKING -> Panel {
            Text("正在问客机：桌面装了没有…", fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        Phase.NEED_INSTALL, Phase.INSTALLING -> Column {
            Panel {
                Text(
                    "客机里还没装桌面",
                    style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium)
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "要装的是 X + VNC + 一个窗口管理器（约 60–400 MB，看发行版）。装完这里会自己连上。",
                    style = TextStyle(fontSize = 11.5.sp, lineHeight = 17.sp)
                )
                Spacer(Modifier.height(10.dp))
                PrimaryButton(
                    if (phase == Phase.INSTALLING) "正在装…" else "装桌面组件",
                    Modifier.fillMaxWidth(),
                    enabled = phase != Phase.INSTALLING
                ) {
                    phase = Phase.INSTALLING
                    runInGuest("/usr/local/bin/yg-desktop install; echo __YG_INSTALL_DONE__")
                    snack("开始装桌面组件，进度在「终端」页")
                }
            }
        }

        Phase.STARTING -> Column {
            Panel {
                Text("正在连画面", style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium))
                Spacer(Modifier.height(4.dp))
                Text(
                    note ?: "第 $attempt 次尝试…",
                    style = TextStyle(fontSize = 11.5.sp, lineHeight = 17.sp)
                )
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                GhostButton("看客机日志") { UiNav.go(Tab.TERMINAL) }
            }
        }

        Phase.FAILED -> Column {
            Panel {
                Text("没连上", style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium))
                Spacer(Modifier.height(4.dp))
                Text(note ?: "原因未知", style = TextStyle(fontSize = 11.5.sp, lineHeight = 17.sp))
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton("重试", Modifier.weight(1f)) { startDesktop() }
                    GhostButton("终端里看 status", Modifier.weight(1f)) {
                        runInGuest("/usr/local/bin/yg-desktop status")
                        UiNav.go(Tab.TERMINAL)
                    }
                }
                Spacer(Modifier.height(8.dp))
                GhostButton("去系统页看自检", Modifier.fillMaxWidth()) { UiNav.go(Tab.SYSTEMS) }
            }
        }

        Phase.INSTALLED -> Column {
            Panel {
                Text("桌面已就绪", style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium))
                Spacer(Modifier.height(4.dp))
                Text("点下面的按钮接上画面。", style = TextStyle(fontSize = 11.5.sp))
                Spacer(Modifier.height(10.dp))
                PrimaryButton("连接桌面", Modifier.fillMaxWidth()) { startDesktop() }
            }
        }

        Phase.LIVE -> {
            val c = client
            if (c == null) {
                Panel { Text("连接对象不在了，点下面重连", fontSize = 13.sp) }
            } else {
                Column(Modifier.fillMaxSize()) {
                    // 画面
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        DesktopSurface(c, rightClick)
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.86f),
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)
                        ) {
                            Row(
                                Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                StatusPill("已连接", Tone.OK)
                                if (frameStats.isNotBlank()) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        frameStats,
                                        style = TextStyle(fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        app.desktop.disconnect()
                                        phase = Phase.INSTALLED
                                        autoTried = true
                                    }
                                ) { Icon(Icons.Rounded.Close, "断开") }
                            }
                        }
                    }

                    // 工具条
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GhostButton(if (rightClick) "右键模式" else "左键模式") { rightClick = !rightClick }
                        GhostButton("键盘") { showKeys = !showKeys }
                        GhostButton(if (audio?.muted == true) "声音已关" else "声音") {
                            audio?.let { a -> a.muted = !a.muted }
                        }
                        GhostButton("重连") {
                            app.desktop.disconnect()
                            startDesktop()
                        }
                        GhostButton("回到客机 shell") { UiNav.go(Tab.TERMINAL) }
                        AudioChip(audio)
                    }

                    if (showKeys) {
                        SpecialKeysBar { keysym -> c.keyTap(keysym) }
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = typed,
                                onValueChange = { value ->
                                    // 逐字符发 keysym：中文靠客机里的输入法，这里只送可见字符。
                                    val old = typed
                                    typed = value
                                    if (value.length > old.length) {
                                        val added = value.substring(old.length)
                                        added.forEach { ch ->
                                            val cp = ch.code
                                            val keysym = if (cp <= 0xFF) cp else 0x01000000 or cp
                                            c.keyTap(keysym)
                                        }
                                        typed = ""
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text("往客机里打字", fontSize = 12.sp) },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                textStyle = TextStyle(fontSize = 12.sp),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send)
                            )
                        }
                    }
                }
            }
        }
    }
    }
}

private enum class Phase { NONE, CHECKING, NEED_INSTALL, INSTALLED, INSTALLING, STARTING, LIVE, FAILED }

@Composable
private fun AudioChip(audio: GuestAudio?) {
    if (audio == null) {
        StatusPill("无音频", Tone.NEUTRAL)
        return
    }
    val state by audio.state.collectAsState()
    StatusPill(
        when (state) {
            is GuestAudio.State.Live -> "声音已连"
            else -> "声音待连"
        },
        if (state is GuestAudio.State.Live) Tone.OK else Tone.NEUTRAL
    )
}

/** 修饰键与常用键：一次按下+抬起，不需要按住。 */
@Composable
private fun SpecialKeysBar(onKey: (Int) -> Unit) {
    val keys = listOf(
        "Esc" to 0xFF1B,
        "Tab" to 0xFF09,
        "Ctrl" to 0xFFE3,
        "Alt" to 0xFFE9,
        "Super" to 0xFFEB,
        "←" to 0xFF51,
        "↑" to 0xFF52,
        "→" to 0xFF53,
        "↓" to 0xFF54,
        "Enter" to 0xFF0D,
        "Back" to 0xFF08,
        "Del" to 0xFFFF,
        "F5" to 0xFFC2,
        "Alt+Tab" to -1
    )
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        keys.forEach { (label, keysym) ->
            Surface(
                onClick = {
                    if (keysym == -1) {
                        // Alt+Tab：按下 Alt，敲 Tab，再抬起 Alt。
                        onKey(0xFFE9)
                        onKey(0xFF09)
                        onKey(0xFFE9)
                    } else {
                        onKey(keysym)
                    }
                },
                shape = RoundedCornerShape(9.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Text(
                    label,
                    Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    style = TextStyle(fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                )
            }
        }
    }
}

/** 画面本体：位图 + 手势（这段逻辑是从上一版原样搬过来的，实测好用就别动）。 */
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
                                client.pointer(x, y, 2)
                                client.pointer(x, y, 0)
                            } else if (!twoFinger && !rightMode) {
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
    }
}
