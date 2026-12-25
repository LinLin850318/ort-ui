// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.native.BoxStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 应用页：PC 应用的"商店 + 容器管理"。
 *
 * 语义只有一句：**点安装 = 建一个容器，把程序装进这个容器里；点打开 = 连这个容器自己的画面。**
 * 所以可以同时开 WPS 和 GIMP，互不干扰；删掉一个容器也不会动到别的。
 */
@Composable
fun BoxPage(app: OrtApp, onOpenDesktop: (Int) -> Unit) {
    val boxes by app.boxes.boxes.collectAsState()
    val running by app.boxRuntime.running.collectAsState()
    val log by app.boxRuntime.log.collectAsState()
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<String?>(null) }
    // 默认用哪套系统做底座：优先上次用的那套，没有就用第一套装好的 arm64 系统。
    val systems by app.rootfs.entries.collectAsState()
    val pickable = systems.filter { it.arch == "aarch64" || it.arch.isEmpty() }
    var baseId by remember(systems.size) {
        mutableStateOf(pickable.firstOrNull()?.id ?: systems.firstOrNull()?.id ?: "")
    }

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp)
    ) {
        SectionLabel("已建容器", "BOXES")
        if (boxes.isEmpty()) {
            GlassPanel(Modifier.fillMaxWidth()) {
                BasicText(
                    "还没有容器。下面挑一个 PC 应用，点「建容器并安装」——" +
                        "每个应用会得到自己的 /opt、/root、/tmp 和一个独立显示号，可以同时开好几个。",
                    style = TextStyle(color = TextMuted, fontSize = 12.sp, lineHeight = 18.sp)
                )
            }
        }
        boxes.forEach { box ->
            val isRunning = running.contains(box.id)
            GlassPanel(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Column(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BasicText(
                            box.name,
                            style = TextStyle(color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        )
                        Spacer(Modifier.width(6.dp))
                        StatusChip(
                            text = if (isRunning) "运行中" else "已停止",
                            active = isRunning,
                            warn = false
                        )
                        Spacer(Modifier.weight(1f))
                        BasicText(
                            ":$box.display · ${box.rfbPort}",
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    BasicText(
                        "底座 ${box.baseId}" + when (box.stage) {
                            "ready" -> " · 已装好"
                            "installing" -> " · 安装中"
                            "failed" -> " · 上次没装成功"
                            else -> " · 未安装"
                        } + if (box.kind == BoxStore.Kind.WINDOWS) " · Windows（Beta）" else "",
                        style = TextStyle(color = TextMuted, fontSize = 11.sp)
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (box.stage != "ready") {
                            ActionButton("装进容器", Modifier.weight(1f)) {
                                note = "安装 ${box.name}…进度在下方日志"
                                app.boxes.update(box.copy(stage = "installing"))
                                val s = app.boxRuntime.start(box, install = true)
                                if (s == null) {
                                    app.boxes.update(box.copy(stage = "failed"))
                                    note = "起不来：看日志"
                                } else {
                                    scope.launch {
                                        // 安装脚本跑完会把 __YG_BOX_INSTALL_DONE__ 打出来，看到就认为装完。
                                        var waited = 0
                                        while (waited < 900) {
                                            delay(1000)
                                            waited++
                                            val done = s.lines.value.any {
                                                it.text.contains("__YG_BOX_INSTALL_DONE__")
                                            }
                                            if (done) break
                                        }
                                        val ok = s.lines.value.any {
                                            it.text.contains("__YG_BOX_INSTALL_DONE__")
                                        } && (s.exitCode.value == null || s.exitCode.value == 0)
                                        app.boxes.update(box.copy(stage = if (ok) "ready" else "failed"))
                                        note = if (ok) "${box.name} 装好了，点「打开」" else "安装没成功，日志里看原因"
                                    }
                                }
                            }
                        } else {
                            ActionButton(if (isRunning) "打开画面" else "启动并打开", Modifier.weight(1f)) {
                                if (!isRunning) {
                                    app.boxRuntime.start(box, install = false)
                                }
                                app.desktop.activePort = box.rfbPort
                                onOpenDesktop(box.rfbPort)
                            }
                        }
                        ActionButton("停止", Modifier.weight(1f), primary = false) {
                            app.boxRuntime.stop(box)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // 克隆：同一套软件要开两份时不用重装一遍（拷 opt/home/wine 三份目录）。
                        BoxTag("克隆一份") {
                            if (isRunning) {
                                note = "先停掉 ${box.name} 再克隆"
                            } else {
                                scope.launch {
                                    note = "正在克隆 ${box.name}…"
                                    val c = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        app.boxRuntime.clone(box, box.name + " 副本")
                                    }
                                    note = if (c == null) "克隆没成功，看日志" else "克隆好了：${c.name}（:${c.display}）"
                                }
                            }
                        }
                        BoxTag("进终端") {
                            app.boxRuntime.start(box, install = false)
                            scope.launch {
                                delay(600)
                                app.boxRuntime.sessionOf(box.id)?.let { s2 ->
                                    note = "终端已接到 ${box.name}，到「终端」页看输出"
                                    app.attachSession(s2)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    BasicText(
                        "删除容器",
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x14FF6B6B))
                            .clickable {
                                app.boxRuntime.stop(box)
                                runCatching { app.boxes.remove(box.id) }
                                note = "${box.name} 已删除（它的 /opt 与配置一并清掉）"
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        style = TextStyle(color = Color(0xFFFF8A8A), fontSize = 11.sp)
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        SectionLabel("PC 应用", "STORE")
        BasicText(
            "底座：" + (pickable.firstOrNull { it.id == baseId }?.name ?: "还没装系统，先去「系统」页装一套"),
            style = TextStyle(color = TextMuted, fontSize = 11.sp)
        )
        Spacer(Modifier.height(6.dp))
        if (pickable.size > 1) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                pickable.take(4).forEach { sys ->
                    ToolPill(sys.name.substringBefore('（'), sys.id == baseId) { baseId = sys.id }
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        BoxStore.TEMPLATES.filter { it.kind == BoxStore.Kind.LINUX }.forEach { tpl ->
            TemplateCard(tpl, enabled = baseId.isNotEmpty()) {
                val base = pickable.firstOrNull { it.id == baseId }
                if (base == null) {
                    note = "先到「系统」页装一套系统"
                    return@TemplateCard
                }
                val box = app.boxes.create(tpl.name, BoxStore.Kind.LINUX, baseId, tpl)
                note = "建好容器：${box.name}（:${box.display}）"
            }
        }

        Spacer(Modifier.height(10.dp))
        SectionLabel("Windows 应用", "WINE")
        // 底座状态：box64 在不在、amd64 wine 装没装。装一次所有 Windows 容器共用。
        val wineStatus by app.wine.status.collectAsState()
        val wineBusy by app.wine.busy.collectAsState()
        val wineLog by app.wine.log.collectAsState()
        val baseState = wineStatus[baseId] ?: "未安装"
        // 进页面先按磁盘实际情况探一次：装过的底座不该显示成"未安装"。
        androidx.compose.runtime.LaunchedEffect(baseId) {
            if (baseId.isNotEmpty()) app.wine.probe(baseId)
        }
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        "Wine 底座",
                        style = TextStyle(color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    )
                    Spacer(Modifier.width(6.dp))
                    StatusChip(
                        text = when {
                            wineBusy == baseId -> "安装中"
                            baseState == "可用" -> "可用"
                            baseState == "未安装" -> "未安装"
                            else -> baseState
                        },
                        active = baseState == "可用",
                        warn = baseState != "可用" && wineBusy != baseId
                    )
                    Spacer(Modifier.weight(1f))
                    BasicText(
                        pickable.firstOrNull { it.id == baseId }?.name?.substringBefore('（') ?: "",
                        style = TextStyle(color = TextMuted, fontSize = 10.sp)
                    )
                }
                Spacer(Modifier.height(4.dp))
                BasicText(
                    "链路：exe → Wine（amd64 用户空间）→ Box64 重编译成 arm64 → 本机 CPU。" +
                        "装一次约 200–400 MB。2D 办公类（WPS、老版 AutoCAD）能干活；" +
                        "三维建模那类会掉帧，这是用户态翻译的成本，不是配置问题。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 17.sp)
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        if (wineBusy == baseId) "正在装…" else if (baseState == "可用") "重新检查" else "装 Wine 底座",
                        Modifier.weight(1f),
                        primary = baseState != "可用"
                    ) {
                        if (baseId.isEmpty()) {
                            note = "先到「系统」页装一套 Debian / Ubuntu"
                        } else {
                            note = "开始装底座，进度见下方日志"
                            app.wine.setup(baseId)
                        }
                    }
                    ActionButton("看状态", Modifier.weight(1f), primary = false) {
                        app.wine.attach(baseId)?.send("/usr/local/bin/yg-wine status")
                    }
                }
                if (wineLog.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    wineLog.takeLast(4).forEach { line ->
                        BasicText(
                            line,
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        // exe 路径：从手机里挑一个 .exe，拷进容器自己的 /opt，命令就按它拼。
        var exePath by remember { mutableStateOf("") }
        var pickedName by remember { mutableStateOf<String?>(null) }
        val pickExe = androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
        ) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            runCatching {
                val name = (uri.lastPathSegment ?: "app.exe").substringAfterLast('/')
                val safe = if (name.endsWith(".exe", true)) name else "$name.exe"
                // 先落到应用私有目录，建好容器再拷进它的 /opt。
                val inbox = java.io.File(app.filesDir, "wine-inbox").apply { mkdirs() }
                val out = java.io.File(inbox, safe)
                app.contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("读不到文件")
                exePath = safe
                pickedName = safe
                note = "已选 $safe（建容器时拷进它的 /opt）"
            }.onFailure { note = "选文件失败：${it.message}" }
        }
        BasicText(
            "一个 exe 一个容器：容器里是独立的 Wine 前缀（相当于它自己的 C 盘），" +
                "装两个 Windows 软件不会互相顶注册表。x86_64 的 exe 由内置 Box64 做用户态翻译。",
            style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 17.sp)
        )
        Spacer(Modifier.height(6.dp))
        BoxStore.TEMPLATES.filter { it.kind == BoxStore.Kind.WINDOWS }.forEach { tpl ->
            TemplateCard(
                tpl.copy(
                    subtitle = if (pickedName == null) tpl.subtitle else "已选：$pickedName",
                    command = tpl.command
                ),
                enabled = baseId.isNotEmpty() && baseState == "可用" && pickedName != null
            ) {
                val box = app.boxes.create(
                    pickedName?.substringBeforeLast('.') ?: "Windows 应用",
                    BoxStore.Kind.WINDOWS,
                    baseId,
                    tpl.copy(
                        command = "yg-wine run /opt/wine-prefix /opt/$pickedName"
                    )
                )
                // 把挑好的 exe 拷进这个容器的 /opt
                runCatching {
                    val inbox = java.io.File(app.filesDir, "wine-inbox/$pickedName")
                    val dest = java.io.File(app.boxes.dirOf(box.id), "opt/$pickedName")
                    dest.parentFile?.mkdirs()
                    inbox.copyTo(dest, overwrite = true)
                }.onFailure { note = "拷 exe 失败：${it.message}" }
                note = "建好容器：${box.name}（:${box.display}）· 点「装进容器」初始化它的 C 盘"
            }
            Spacer(Modifier.height(4.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(
                if (pickedName == null) "选一个 .exe" else "换一个 .exe",
                Modifier.weight(1f),
                primary = pickedName == null
            ) {
                pickExe.launch(arrayOf("*/*"))
            }
            if (pickedName != null) {
                ActionButton("清除", Modifier.weight(1f), primary = false) {
                    pickedName = null
                    exePath = ""
                }
            }
        }

        // 没有本地 exe 时，给个链接也行：容器里用 curl 取，取不到会把真实报错写进日志。
        Spacer(Modifier.height(8.dp))
        var dlUrl by remember { mutableStateOf("") }
        var dlName by remember { mutableStateOf("") }
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "从链接下 exe",
                    style = TextStyle(color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                )
                Spacer(Modifier.height(4.dp))
                BasicText(
                    "填安装包的直链（.exe / .msi），建容器时由客机里的 curl 下到 /opt，再交给 Wine。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 17.sp)
                )
                Spacer(Modifier.height(6.dp))
                UrlField(dlUrl, "https://…/setup.exe") { dlUrl = it }
                Spacer(Modifier.height(6.dp))
                UrlField(dlName, "文件名，如 setup.exe") { dlName = it }
                Spacer(Modifier.height(6.dp))
                ActionButton(
                    "下载并建容器",
                    Modifier.fillMaxWidth(),
                    primary = false
                ) {
                    val url = dlUrl.trim()
                    if (!url.startsWith("http")) {
                        note = "链接要以 http/https 开头"
                        return@ActionButton
                    }
                    if (baseId.isEmpty()) {
                        note = "先去「系统」页装一套底座"
                        return@ActionButton
                    }
                    if (baseState != "可用") {
                        note = "先装 Wine 底座，否则 exe 没有运行时"
                        return@ActionButton
                    }
                    val name = dlName.trim().ifBlank { url.substringAfterLast('/').ifBlank { "setup.exe" } }
                    val safe = if (name.endsWith(".exe", true) || name.endsWith(".msi", true)) name else "$name.exe"
                    val box = app.boxes.create(
                        safe.substringBeforeLast('.'),
                        BoxStore.Kind.WINDOWS,
                        baseId,
                        BoxStore.TEMPLATES.first { it.kind == BoxStore.Kind.WINDOWS }
                            .copy(command = "yg-wine run /opt/wine-prefix /opt/$safe"),
                        extra = "/usr/local/bin/yg-box fetch '$url' '/opt/$safe'"
                    )
                    note = "建好 ${box.name}（:${box.display}），点「装进容器」开始下载并初始化"
                }
            }
        }

        if (log.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            SectionLabel("容器日志", "LOG")
            GlassPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    log.takeLast(12).forEach { line ->
                        BasicText(
                            line,
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                }
            }
        }

        note?.let {
            Spacer(Modifier.height(10.dp))
            BasicText(it, style = TextStyle(color = Jade, fontSize = 12.sp, lineHeight = 18.sp))
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun TemplateCard(tpl: BoxStore.Template, enabled: Boolean, onClick: () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    tpl.name,
                    style = TextStyle(color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                )
                Spacer(Modifier.weight(1f))
                BasicText(
                    if (tpl.approxMb > 0) "约 ${tpl.approxMb} MB" else "",
                    style = TextStyle(color = TextMuted, fontSize = 10.sp)
                )
            }
            Spacer(Modifier.height(2.dp))
            BasicText(tpl.subtitle, style = TextStyle(color = TextMuted, fontSize = 11.sp))
            if (tpl.caveat.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                BasicText("注意：" + tpl.caveat, style = TextStyle(color = Color(0xFFFFC46B), fontSize = 10.sp))
            }
            Spacer(Modifier.height(6.dp))
            ActionButton(if (enabled) "建容器并安装" else "先装系统", Modifier.fillMaxWidth(), primary = enabled) {
                onClick()
            }
        }
    }
}

@Composable
private fun UrlField(value: String, hint: String, onChange: (String) -> Unit) {
    BasicTextFieldCompat(value, hint, onChange)
}

@Composable
private fun BasicTextFieldCompat(value: String, hint: String, onChange: (String) -> Unit) {
    androidx.compose.foundation.text.BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TextStyle(color = TextMain, fontSize = 12.sp),
        cursorBrush = androidx.compose.ui.graphics.SolidColor(Jade),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(Color(0x0FFFFFFF))
            .padding(horizontal = 10.dp, vertical = 9.dp),
        decorationBox = { inner ->
            if (value.isEmpty()) {
                BasicText(hint, style = TextStyle(color = TextMuted, fontSize = 12.sp))
            }
            inner()
        }
    )
}

@Composable
private fun BoxTag(label: String, onClick: () -> Unit) {
    BasicText(
        label,
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x14FFFFFF))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        style = TextStyle(color = TextMuted, fontSize = 11.sp)
    )
}

@Composable
private fun ToolPill(label: String, active: Boolean, onClick: () -> Unit) {
    BasicText(
        label,
        Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(if (active) Jade.copy(alpha = 0.2f) else Color(0x14FFFFFF))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        style = TextStyle(color = if (active) Jade else TextMain, fontSize = 11.sp)
    )
}
