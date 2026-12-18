// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.qemu.QemuVncActivity
import com.ortui.vm.DemoSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * MoYun OS 演示系统（容器路线）。
 *
 * 客机用户态直接跑在宿主内核上：解开内置 ext4 → 跑静态 mocomp → 出单帧 → 显示。
 * 不启动 QEMU，不模拟 CPU，也不需要 root。
 */
class DemoActivity : ComponentActivity() {
    companion object {
        const val EXTRA_IMAGE = "image_path"
        const val EXTRA_ID = "image_id"
        const val EXTRA_NAME = "image_name"

        /** 入口：容器优先。imagePath 为空时跑内置演示系统。 */
        fun open(ctx: android.content.Context, imagePath: String = "", imageId: String = "", name: String = "") {
            ctx.startActivity(
                android.content.Intent(ctx, DemoActivity::class.java)
                    .putExtra(EXTRA_IMAGE, imagePath)
                    .putExtra(EXTRA_ID, imageId)
                    .putExtra(EXTRA_NAME, name)
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val imagePath = intent.getStringExtra(EXTRA_IMAGE).orEmpty()
        val imageId = intent.getStringExtra(EXTRA_ID).orEmpty()
        val imageName = intent.getStringExtra(EXTRA_NAME).orEmpty()
        setContent {
            OrtTheme {
                DemoPage(
                    imagePath = imagePath,
                    imageId = imageId,
                    imageName = imageName,
                    onQemuFallback = { if (imageId.isNotBlank()) QemuVncActivity.open(this, imageId); finish() },
                    onBack = { finish() }
                )
            }
        }
    }
}

@Composable
private fun DemoPage(
    imagePath: String = "",
    imageId: String = "",
    imageName: String = "",
    onQemuFallback: () -> Unit = {},
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var bmp by remember { mutableStateOf<Bitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf("home") }
    var status by remember { mutableStateOf("点「启动演示系统」：先解系统盘，再跑客机用户态出帧。") }
    var failed by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val logs = remember { mutableListOf<String>() }
    var logText by remember { mutableStateOf("") }
    val taps = remember { mutableListOf<String>() }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var tapHint by remember { mutableStateOf("") }
    var lastAppKey by remember { mutableStateOf("") }
    var lastAppName by remember { mutableStateOf("") }

    fun boot(targetPage: String, keepTaps: Boolean = true) {
        if (busy) return
        busy = true
        page = targetPage
        if (!keepTaps) taps.clear()
        logs.clear()
        logText = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val img = if (imagePath.isNotBlank()) java.io.File(imagePath) else null
                    runCatching { DemoSystem.installGfx(ctx, DemoSystem.rootDir(ctx)) { line -> logs += line } }
                    DemoSystem.render(
                        ctx,
                        page = targetPage,
                        size = "1080x2400",
                        taps = taps.toList(),
                        imageOverride = img?.takeIf { it.isFile }
                    ) { line -> logs += line }
                }
            }
            busy = false
            logText = logs.takeLast(8).joinToString("\n")
            result.onSuccess {
                bmp = it
                val src = if (DemoSystem.lastFrameSource == "host") "宿主合成器" else "客机 mocomp"
                status = "已出帧 · ${src} · ${it.width}×${it.height} · 页 $targetPage" +
                    if (taps.isEmpty()) "" else " · 已点 ${taps.size} 次"
            }.onFailure {
                status = "容器启动失败：${it.message}" +
                    if (imageId.isNotBlank()) "（可点下方「改用 QEMU」兜底）" else ""
                failed = true
            }
        }
    }

    fun stackTest() {
        if (busy) return
        busy = true
        logs.clear()
        status = "跑图形栈自检：gralloc · binder · gfxstream · hwcomposer · sf_bridge"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DemoSystem.gfxStackSelfTest(ctx) { line -> logs += line } }
            }
            busy = false
            logText = logs.takeLast(10).joinToString("\n")
            result.onSuccess { out ->
                if (out != null) bmp = out
                val pass = logs.any { it.contains("sf_bridge=PASS") }
                status = if (pass) "图形栈自检通过：gralloc · binder · gfxstream · hwc · sf 全 PASS"
                         else "图形栈自检未全过，看下方日志"
                failed = !pass
            }.onFailure {
                status = "图形栈自检失败：${it.message}"
                failed = true
            }
        }
    }

    fun extTest() {
        if (busy) return
        busy = true
        logs.clear()
        status = "扩展层自检：zipinst · magiskctl · lspdctl"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val root = DemoSystem.rootDir(ctx)
                    DemoSystem.presetGuestMagisk(ctx, root) { line -> logs += line }
                    val hookOk = DemoSystem.lspdHookSelfTest(ctx, root) { line -> logs += line }
                    logs += DemoSystem.magiskSummary(ctx, root)
                    logs += DemoSystem.lspdSummary(ctx, root)
                    hookOk
                }
            }
            busy = false
            logText = logs.takeLast(14).joinToString("\n")
            result.onSuccess { ok ->
                status = if (ok) "扩展层就绪：Magisk 骨架 + LSPosed 清单 + native hook PASS"
                         else "扩展层部分可用，看下方日志"
                failed = !ok
            }.onFailure {
                status = "扩展层自检失败：${it.message}"
                failed = true
            }
        }
    }

    fun importMagisk(uri: android.net.Uri) {
        busy = true
        logs.clear()
        status = "正在导入 Magisk APK…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val root = DemoSystem.rootDir(ctx)
                    val tmp = java.io.File(ctx.cacheDir, "magisk.apk")
                    ctx.contentResolver.openInputStream(uri)?.use { ins ->
                        tmp.outputStream().use { out -> ins.copyTo(out) }
                    }
                    DemoSystem.importMagiskApk(ctx, root, tmp) { line -> logs += line }
                }
            }
            busy = false
            logText = logs.takeLast(10).joinToString("\n")
            result.onSuccess { status = it }
                .onFailure { status = "导入失败：${it.message}"; failed = true }
        }
    }

    fun diagnose() {
        if (busy) return
        busy = true
        logs.clear()
        status = "分阶段诊断中：系统盘 → ext4 → 图形栈 → 出帧"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DemoSystem.bootDiag(ctx) { line -> logs += line } }
            }
            busy = false
            result.onSuccess { report ->
                logText = report
                bmp = null
                status = if (report.contains("✓ 客机 mocomp 出帧")) "诊断：四步全通，重新点「启动演示系统」"
                         else "诊断：中断在第一个 ✗ 那一步（见下方）"
            }.onFailure {
                logText = logs.takeLast(20).joinToString("\n") + "\n" + (it.message ?: "")
                status = "诊断失败：${it.message}"
            }
        }
    }

    fun initBoot() {
        if (busy) return
        busy = true
        logs.clear()
        status = "容器通道：拉起客机 /system/bin/init"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val root = DemoSystem.rootDir(ctx)
                    DemoSystem.tryGuestInit(ctx, root) { line -> logs += line }
                }
            }
            busy = false
            logText = logs.takeLast(16).joinToString("\n")
            result.onSuccess { msg ->
                status = msg
                failed = !msg.contains("已在容器里执行")
            }.onFailure {
                status = "拉起客机 init 失败：${it.message}"
                failed = true
            }
        }
    }

    fun installZip(uri: android.net.Uri) {
        busy = true
        logs.clear()
        status = "正在安装 ZIP…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val root = DemoSystem.rootDir(ctx)
                    val tmp = java.io.File(ctx.cacheDir, "install.zip")
                    ctx.contentResolver.openInputStream(uri)?.use { ins ->
                        tmp.outputStream().use { out -> ins.copyTo(out) }
                    }
                    DemoSystem.installZipPackage(ctx, root, tmp) { line -> logs += line }
                }
            }
            busy = false
            logText = logs.takeLast(12).joinToString("\n")
            result.onSuccess { (code, _) ->
                status = if (code == 0) "ZIP 已安装到客机" else "ZIP 安装失败（退出码 $code），看日志"
                failed = code != 0
            }.onFailure {
                status = "ZIP 安装失败：${it.message}"
                failed = true
            }
        }
    }

    fun gfxTest() {
        if (busy) return
        busy = true
        logs.clear()
        status = "跑软件 GL 自检：libEGL/libGLESv2 → 光栅 → framebuffer"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DemoSystem.gfxSelfTest(ctx, "1080x2400") { line -> logs += line } }
            }
            busy = false
            logText = logs.takeLast(8).joinToString("\n")
            result.onSuccess {
                bmp = it
                status = "软件 GL 自检通过 · ${it.width}×${it.height}"
                failed = false
            }.onFailure {
                status = "软件 GL 自检失败：${it.message}"
                failed = true
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Ink)
            .verticalScroll(rememberScrollState())
            .padding(18.dp)
    ) {
        BasicText(
            if (imageName.isNotBlank()) "容器运行 · $imageName" else "MoYun OS · 演示系统",
            style = TextStyle(color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        )
        Spacer(Modifier.height(4.dp))
        BasicText(
            "容器路线：宿主内核直接跑客机用户态，不需要 KVM、不需要 root。内置 60 MB ext4 系统盘，跑 mocomp 出帧。",
            style = TextStyle(color = TextMuted, fontSize = 12.sp, lineHeight = 17.sp)
        )
        Spacer(Modifier.height(14.dp))

        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(InkCard)
                .aspectRatio(1080f / 2400f)
                .onSizeChanged { boxSize = it }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onLongPress = { off ->
                            if (busy || boxSize.width <= 0) return@detectTapGestures
                            val sx = 1080f / boxSize.width
                            val sy = 2400f / boxSize.height
                            val gx = (off.x * sx).toInt().coerceIn(0, 1079)
                            val gy = (off.y * sy).toInt().coerceIn(0, 2399)
                            busy = true
                            scope.launch {
                                val root = DemoSystem.rootDir(ctx)
                                val (mk, mn) = withContext(Dispatchers.IO) {
                                    DemoSystem.longPressGuest(ctx, root, gx, gy)
                                }
                                if (mk.isEmpty()) {
                                    status = "这里长按没有图标"
                                    busy = false
                                    return@launch
                                }
                                status = "长按「$mn」· 客机进程弹出了菜单"
                                val b = withContext(Dispatchers.IO) {
                                    logs.clear()
                                    DemoSystem.renderHome(ctx, root) { logs += it }
                                }
                                if (b != null) {
                                    bmp = b
                                    failed = false
                                    logText = logs.takeLast(3).joinToString("\n")
                                } else status = "菜单出帧失败"
                                busy = false
                            }
                        }
                    ) { off ->
                        if (busy || boxSize.width <= 0) return@detectTapGestures
                        val sx = 1080f / boxSize.width
                        val sy = 2400f / boxSize.height
                        val gx = (off.x * sx).toInt().coerceIn(0, 1079)
                        val gy = (off.y * sy).toInt().coerceIn(0, 2399)
                        taps += "$gx,$gy"
                        tapHint = "点在 ($gx, $gy)"
                        /* 先让客机进程判这一下落在哪儿；命中了就真起一个客机
                         * 应用进程（gapp）画它的窗口，再由 mocomp 合成。 */
                        busy = true
                        scope.launch {
                            val root = DemoSystem.rootDir(ctx)
                            val (key, name) = withContext(Dispatchers.IO) {
                                DemoSystem.tapGuest(ctx, root, gx, gy)
                            }
                            if (key == "notify" || key == "toggle") {
                                status = if (key == "toggle") "快捷开关已切换" else "通知中心已拉下"
                                val b = withContext(Dispatchers.IO) {
                                    DemoSystem.renderPanel(ctx, root) { logs += it }
                                }
                                if (b != null) {
                                    bmp = b
                                    failed = false
                                    logText = logs.takeLast(3).joinToString("\n")
                                } else status = "通知中心出帧失败"
                                busy = false
                                return@launch
                            }
                            if (key == "info") {
                                status = "「$name」· 客机应用信息"
                                val b = withContext(Dispatchers.IO) {
                                    DemoSystem.renderApp(ctx, root, "settings", "应用信息") { logs += it }
                                }
                                if (b != null) { bmp = b; failed = false; lastAppKey = "settings"; lastAppName = "设置" }
                                busy = false
                                return@launch
                            }
                            if (key == "back" || key.isEmpty()) {
                                busy = false
                                boot(page)
                                return@launch
                            }
                            /* key == "win"：这一下落在已打开的应用窗口里，
                             * name 是窗口内坐标，交给应用进程自己解释。 */
                            val (appKey, appName, tapAt) =
                                if (key == "win") Triple(lastAppKey, lastAppName, name)
                                else Triple(key, name, null)
                            if (appKey.isEmpty()) { busy = false; boot(page); return@launch }
                            status = if (tapAt != null)
                                "「$appName」收到点击 ($tapAt)"
                            else "正在启动客机应用「$appName」…"
                            val b = withContext(Dispatchers.IO) {
                                logs.clear()
                                DemoSystem.renderApp(ctx, root, appKey, appName, tap = tapAt) { logs += it }
                            }
                            logText = logs.takeLast(6).joinToString("\n")
                            if (b != null) {
                                bmp = b
                                lastAppKey = appKey
                                lastAppName = appName
                                status = if (tapAt != null)
                                    "「$appName」· 客机进程 gapp 已在界面里响应"
                                else
                                    "已打开「$appName」· 客机进程 gapp 画的窗口"
                                failed = false
                            } else {
                                status = "「$appName」没起来，回到桌面"
                                lastAppKey = ""
                                lastAppName = ""
                                busy = false
                                boot(page)
                                return@launch
                            }
                            busy = false
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            val cur = bmp
            if (cur != null) {
                Image(
                    bitmap = cur.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit
                )
            } else {
                // 出不来画面时把原因直接放在画面区，而不是只留一句"还没有画面"——
                // 之前 exec 被 ROM 拒掉（error=13）时用户只看到空白，无从判断。
                Column(
                    Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    BasicText(
                        if (busy) "正在出帧…" else "还没有画面",
                        style = TextStyle(color = TextMuted, fontSize = 13.sp)
                    )
                    if (!busy && status.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        BasicText(
                            status.take(400),
                            style = TextStyle(
                                color = TextMuted,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        )
                    }
                }
            }
        }

    val apkPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) importMagisk(uri) }

    val zipPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) installZip(uri) }

        Spacer(Modifier.height(10.dp))
        BasicText(status, style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 15.sp))

        if (tapHint.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            BasicText("$tapHint · 画面已按客机坐标重绘", style = TextStyle(color = Jade, fontSize = 11.sp))
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Pill("启动演示系统", primary = true) { boot("home", keepTaps = false) }
            Pill("回桌面") { boot("home") }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Pill("全部应用") { boot("allapps") }
            Pill("通知") { boot("notify") }
            Pill("设置") { boot("settings") }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Pill("图形自检（软件 GL）") { gfxTest() }
            Pill("图形栈自检（gralloc/binder）") { stackTest() }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Pill("Magisk / LSPosed 自检") { extTest() }
            Pill("安装 ZIP") { zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Pill("容器拉起客机 init") { initBoot() }
            Pill("导入 Magisk APK") { apkPicker.launch(arrayOf("application/vnd.android.package-archive", "*/*")) }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Pill("分阶段诊断", primary = true) { diagnose() }
            Pill("复制诊断") {
                val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("ortui-diag", logText + "\n" + status))
                status = "诊断已复制到剪贴板"
            }
        }

        if (logText.isNotBlank()) {
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(InkCard)
                    .padding(12.dp)
            ) {
                BasicText(logText, style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 14.sp))
            }
        }

        if (failed && imageId.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(InkCard)
                    .clickable { onQemuFallback() }
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center
            ) {
                BasicText("改用 QEMU 启动", style = TextStyle(color = Jade, fontSize = 13.sp))
            }
        }

        Spacer(Modifier.height(14.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(InkCard)
                .clickable { onBack() }
                .padding(vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            BasicText("返回", style = TextStyle(color = TextMuted, fontSize = 13.sp))
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.Pill(
    label: String,
    primary: Boolean = false,
    onClick: () -> Unit
) {
    val bg = if (primary) Jade.copy(alpha = 0.18f) else InkCard
    val fg = if (primary) Jade else TextMain
    Box(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 9.dp)
    ) {
        BasicText(label, style = TextStyle(color = fg, fontSize = 12.sp, fontWeight = FontWeight.Medium))
    }
}