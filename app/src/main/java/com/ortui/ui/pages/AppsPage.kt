// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui.pages

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.native.BoxStore
import com.ortui.ui.LocalSnack
import com.ortui.ui.UiNav
import com.ortui.ui.Tab
import com.ortui.ui.kit.FilterRow
import com.ortui.ui.kit.GhostButton
import com.ortui.ui.kit.HeroCard
import com.ortui.ui.kit.LogPane
import com.ortui.ui.kit.Panel
import com.ortui.ui.kit.PrimaryButton
import com.ortui.ui.kit.Screen
import com.ortui.ui.kit.SectionTitle
import com.ortui.ui.kit.SettingRow
import com.ortui.ui.kit.StatusPill
import com.ortui.ui.kit.Tone
import com.ortui.ui.kit.TonalButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 应用页：一个应用一个容器。
 *
 * 交互只有三步，全部是真按钮：**装（下载+装进容器）→ 打开（连它自己的画面）→ 停/删**。
 * Windows 应用多一步：先装 Wine 底座，再选 exe 或贴直链。
 */
@Composable
fun AppsPage(app: OrtApp) {
    val context = LocalContext.current
    val snack = LocalSnack.current
    val scope = rememberCoroutineScope()
    val boxes by app.boxes.boxes.collectAsState()
    val running by app.boxRuntime.running.collectAsState()
    val logs by app.boxRuntime.log.collectAsState()
    val entries by app.rootfs.entries.collectAsState()
    val wineStatus by app.wine.status.collectAsState()
    val wineBusy by app.wine.busy.collectAsState()
    val wineLog by app.wine.log.collectAsState()

    val bases = entries.filter { it.arch == "aarch64" || it.arch.isEmpty() }
    var baseId by remember(entries.size) {
        mutableStateOf(bases.firstOrNull()?.id ?: entries.firstOrNull()?.id ?: "")
    }
    var storeFilter by remember { mutableStateOf(0) }
    var exeName by remember { mutableStateOf<String?>(null) }
    var localBusy by remember { mutableStateOf<String?>(null) }
    var localNote by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var fileName by remember { mutableStateOf("") }

    val baseState = wineStatus[baseId] ?: "未安装"
    androidx.compose.runtime.LaunchedEffect(baseId) {
        if (baseId.isNotEmpty()) app.wine.probe(baseId)
    }

    // 选本地 exe：先落进应用私有目录，建容器时再拷进容器的 /opt。
    val pickExe = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching {
            val raw = uri.lastPathSegment?.substringAfterLast('/') ?: "app.exe"
            val safe = if (raw.endsWith(".exe", true) || raw.endsWith(".msi", true)) raw else "$raw.exe"
            val inbox = java.io.File(app.filesDir, "wine-inbox").apply { mkdirs() }
            val out = java.io.File(inbox, safe)
            context.contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            } ?: throw IllegalStateException("读不到文件")
            exeName = safe
        }.onSuccess { snack("已选 ${exeName}") }
            .onFailure { snack("选文件失败：${it.message}") }
    }


    /** 导入完统一建容器：程序进 opt，前缀进 wine，命令由 WinLocal 算好。 */
    fun buildFromImported(imported: com.ortui.native.WinLocal.Imported) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val box = app.boxes.create(
                        imported.name,
                        BoxStore.Kind.WINDOWS,
                        baseId,
                        null
                    )
                    val cmd = com.ortui.native.WinLocal.placeInto(app.boxes.dirOf(box.id), imported)
                    app.boxes.update(box.copy(command = cmd))
                    box
                }
            }.onSuccess { box ->
                localBusy = null
                localNote = "${imported.note} · 已建容器 ${box.name}"
                snack("已建容器 ${box.name}，点「启动」看画面")
            }.onFailure {
                localBusy = null
                localNote = "导入失败：${it.message}"
                snack("导入失败：${it.message}")
            }
        }
    }

    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        localBusy = "解压中…"
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    com.ortui.native.WinLocal.importZip(context, uri, null)
                }
            }.onSuccess { buildFromImported(it) }
                .onFailure { localBusy = null; localNote = "读压缩包失败：${it.message}"; snack(localNote) }
        }
    }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        localBusy = "拷文件夹…"
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    com.ortui.native.WinLocal.importTree(context, uri, null)
                }
            }.onSuccess { buildFromImported(it) }
                .onFailure { localBusy = null; localNote = "拷文件夹失败：${it.message}"; snack(localNote) }
        }
    }

    val templates = remember(storeFilter) {
        BoxStore.TEMPLATES.filter {
            when (storeFilter) {
                1 -> it.kind == BoxStore.Kind.LINUX
                2 -> it.kind == BoxStore.Kind.WINDOWS
                else -> true
            }
        }
    }

    Screen {
        if (entries.isEmpty()) {
            item {
                Panel {
                    Text(
                        "还没有底座系统",
                        style = TextStyle(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "容器跑在某套系统上（共享它的 /usr 与 /lib），所以先到「系统」页装一套，回来这里就能装应用了。",
                        style = TextStyle(
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                    Spacer(Modifier.height(10.dp))
                    PrimaryButton("去装系统") { UiNav.go(Tab.SYSTEMS) }
                }
            }
            return@Screen
        }

        item {
            HeroCard {
                Text(
                    "容器 ${boxes.size} 个 · 运行中 ${running.size} 个",
                    style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "每个应用有自己的 /opt、/root、/tmp 和显示号，可以同时开多个。删掉一个不影响别的。",
                    style = TextStyle(fontSize = 12.sp, lineHeight = 18.sp)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "底座：${entries.firstOrNull { it.id == baseId }?.name ?: baseId}",
                    style = TextStyle(fontSize = 11.5.sp)
                )
            }
        }

        // ---- Wine 底座 ----
        item { SectionTitle("Windows 底座", "Wine + Box64") }
        item {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Rounded.Science,
                        null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Wine 底座",
                            style = TextStyle(
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        )
                        Text(
                            "exe → Wine(amd64) → Box64 重编译 → arm64 CPU",
                            style = TextStyle(
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                    }
                    StatusPill(
                        when {
                            wineBusy == baseId -> "安装中"
                            else -> baseState
                        },
                        when (baseState) {
                            "可用" -> Tone.OK
                            "未安装" -> Tone.NEUTRAL
                            else -> Tone.WARN
                        }
                    )
                }
                if (wineBusy == baseId) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "2D 办公类能干活；三维重负载会掉帧。这条链路还没在真机上验证过，装完先看下面日志。",
                    style = TextStyle(
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
                if (wineLog.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    LogPane(wineLog.map { it }, maxLines = 5)
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton(
                        if (wineBusy == baseId) "正在装…" else if (baseState == "可用") "重新检查" else "装底座",
                        Modifier.weight(1f),
                        enabled = wineBusy == null
                    ) {
                        app.wine.setup(baseId)
                        snack("开始装底座，进度看日志")
                    }
                    GhostButton("看状态", Modifier.weight(1f)) {
                        app.wine.attach(baseId)?.send("/usr/local/bin/yg-wine status")
                        snack("已请求状态，输出在下面的日志里")
                    }
                }
            }
        }

        // ---- 本地 Windows ----
        item { SectionTitle("本地 Windows", "手机上已有的程序 / 前缀") }
        item {
            Panel {
                Text(
                    "Android 上跑不了 Windows 内核（没有虚拟化），所以「本地 Windows」落地成两件事：",
                    style = TextStyle(
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "① 本地程序：挑 .exe、.zip 便携包或整个程序文件夹 → 进 Wine 容器跑；" +
                        "② 本地 Wine 前缀：别的机器装好的一整套 C:（含 drive_c）→ 直接当容器的 C 盘，软件不用重装。",
                    style = TextStyle(
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TonalButton("挑 exe", Modifier.weight(1f), enabled = localBusy == null && baseId.isNotBlank()) {
                        pickExe.launch(arrayOf("*/*"))
                    }
                    TonalButton("挑 zip", Modifier.weight(1f), enabled = localBusy == null && baseId.isNotBlank()) {
                        pickZip.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    }
                    TonalButton("挑文件夹", Modifier.weight(1f), enabled = localBusy == null && baseId.isNotBlank()) {
                        pickFolder.launch(null)
                    }
                }
                if (exeName != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "已选本地文件：$exeName",
                        style = TextStyle(fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    )
                    Spacer(Modifier.height(6.dp))
                    PrimaryButton("用这个 exe 建容器", Modifier.fillMaxWidth(), enabled = localBusy == null) {
                        val name = exeName ?: return@PrimaryButton
                        val box = app.boxes.create(
                            name.substringBeforeLast('.'),
                            BoxStore.Kind.WINDOWS,
                            baseId,
                            BoxStore.TEMPLATES.first { it.kind == BoxStore.Kind.WINDOWS }
                                .copy(command = "yg-wine run /opt/wine-prefix /opt/$name")
                        )
                        runCatching {
                            val inbox = java.io.File(app.filesDir, "wine-inbox/$name")
                            val dest = java.io.File(app.boxes.dirOf(box.id), "opt/$name")
                            dest.parentFile?.mkdirs()
                            inbox.copyTo(dest, overwrite = true)
                        }.onFailure { snack("拷 exe 失败：${it.message}") }
                        snack("建好 ${box.name}，点「装进容器」初始化它的 C 盘")
                    }
                }
                if (localBusy != null) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LinearProgressIndicator(Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        Text(localBusy ?: "", style = TextStyle(fontSize = 11.sp))
                    }
                }
                if (localNote.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        localNote,
                        style = TextStyle(fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    )
                }
                if (baseId.isBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "先到「系统」页装一套底座，容器才有地方跑。",
                        style = TextStyle(fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                    )
                }
            }
        }

        // ---- 从链接装 ----
        item { SectionTitle("从链接装", "贴个直链，客机自己下") }
        item {
            Panel {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("下载直链") },
                    placeholder = { Text("https://…/setup.exe") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    textStyle = TextStyle(fontSize = 13.sp)
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("文件名") },
                    placeholder = { Text("setup.exe") },
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 13.sp)
                )
                if (url.startsWith("http")) {
                    Spacer(Modifier.height(10.dp))
                    PrimaryButton("下载并建容器", Modifier.fillMaxWidth(), enabled = baseState == "可用") {
                        val name = fileName.ifBlank { url.substringAfterLast('/').ifBlank { "setup.exe" } }
                        val safe = if (name.endsWith(".exe", true) || name.endsWith(".msi", true)) name else "$name.exe"
                        val box = app.boxes.create(
                            safe.substringBeforeLast('.'),
                            BoxStore.Kind.WINDOWS,
                            baseId,
                            BoxStore.TEMPLATES.first { it.kind == BoxStore.Kind.WINDOWS }
                                .copy(command = "yg-wine run /opt/wine-prefix /opt/$safe"),
                            extra = "/usr/local/bin/yg-box fetch '$url' '/opt/$safe'"
                        )
                        snack("建好 ${box.name}，点「装进容器」开始下载")
                    }
                    if (baseState != "可用") {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "先装好 Wine 底座，否则下载完也没有运行时。",
                            style = TextStyle(fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                        )
                    }
                }
            }
        }

        // ---- 容器列表 ----
        item { SectionTitle("容器", "${boxes.size} 个") }
        if (boxes.isEmpty()) {
            item {
                Panel {
                    Text(
                        "还没有容器",
                        style = TextStyle(fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "下面挑一个 PC 应用点「装」，就会建出第一个容器。",
                        style = TextStyle(fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    )
                }
            }
        }
        items(boxes.size) { index ->
            val box = boxes[index]
            val isRunning = running.contains(box.id)
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            box.name,
                            style = TextStyle(
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        )
                        Text(
                            buildString {
                                append("底座 ").append(box.baseId)
                                append(" · ")
                                append(when (box.stage) {
                                    "ready" -> "已装好"
                                    "installing" -> "安装中"
                                    "failed" -> "上次没装成"
                                    else -> "未安装"
                                })
                                if (box.kind == BoxStore.Kind.WINDOWS) append(" · Windows")
                            },
                            style = TextStyle(
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                    }
                    StatusPill(
                        if (isRunning) "运行中" else "已停止",
                        if (isRunning) Tone.OK else Tone.NEUTRAL
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "显示 :${box.display} · RFB ${box.rfbPort}",
                    style = TextStyle(fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (box.stage != "ready") {
                        PrimaryButton("装进容器", Modifier.weight(1f)) {
                            app.boxes.update(box.copy(stage = "installing"))
                            val session = app.boxRuntime.start(box, install = true)
                            if (session == null) {
                                app.boxes.update(box.copy(stage = "failed"))
                                snack("起不来，看下面日志")
                            } else {
                                snack("开始安装 ${box.name}")
                                scope.launch {
                                    var waited = 0
                                    while (waited < 900) {
                                        delay(1000)
                                        waited++
                                        if (session.lines.value.any { it.text.contains("__YG_BOX_INSTALL_DONE__") }) break
                                    }
                                    val done = session.lines.value.any { it.text.contains("__YG_BOX_INSTALL_DONE__") }
                                    app.boxes.update(box.copy(stage = if (done) "ready" else "failed"))
                                    snack(if (done) "${box.name} 装好了" else "安装没成功，看日志")
                                }
                            }
                        }
                    } else {
                        PrimaryButton(if (isRunning) "看画面" else "启动并打开", Modifier.weight(1f)) {
                            if (!isRunning) app.boxRuntime.start(box, install = false)
                            app.desktop.activePort = box.rfbPort
                            UiNav.go(Tab.DESKTOP)
                        }
                    }
                    GhostButton("停止", Modifier.weight(0.6f), enabled = isRunning) {
                        app.boxRuntime.stop(box)
                        snack("${box.name} 已停止")
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GhostButton("克隆", Modifier.weight(1f), enabled = !isRunning) {
                        scope.launch {
                            snack("正在克隆 ${box.name}…")
                            val copy = withContext(Dispatchers.IO) {
                                app.boxRuntime.clone(box, box.name + " 副本")
                            }
                            snack(if (copy == null) "克隆没成功" else "克隆好了：${copy.name}")
                        }
                    }
                    GhostButton("终端", Modifier.weight(1f)) {
                        app.boxRuntime.start(box, install = false)
                        scope.launch {
                            delay(800)
                            app.boxRuntime.sessionOf(box.id)?.let { app.attachSession(it) }
                            UiNav.go(Tab.TERMINAL)
                        }
                    }
                    GhostButton("删除", Modifier.weight(1f)) {
                        app.boxRuntime.stop(box)
                        app.boxes.remove(box.id)
                        snack("${box.name} 已删除")
                    }
                }
            }
        }

        if (logs.isNotEmpty()) {
            item { SectionTitle("容器日志", "最近 200 行") }
            item { Panel { LogPane(logs, maxLines = 10) } }
        }

        // ---- 应用商店 ----
        item { SectionTitle("PC 应用商店", "官方源里的包") }
        item {
            FilterRow(listOf("全部", "Linux", "Windows"), storeFilter) { storeFilter = it }
        }
        items(templates.size) { index ->
            val tpl = templates[index]
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            tpl.name,
                            style = TextStyle(
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        )
                        Text(
                            tpl.subtitle,
                            style = TextStyle(
                                fontSize = 11.5.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    StatusPill(
                        if (tpl.kind == BoxStore.Kind.WINDOWS) "Wine" else "Linux",
                        if (tpl.kind == BoxStore.Kind.WINDOWS) Tone.WARN else Tone.NEUTRAL
                    )
                }
                if (tpl.caveat.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "注意：${tpl.caveat}",
                        style = TextStyle(fontSize = 11.sp, color = MaterialTheme.colorScheme.tertiary)
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton(
                        if (tpl.kind == BoxStore.Kind.WINDOWS) "先选 exe / 贴链接" else "装进新容器",
                        Modifier.weight(1f),
                        enabled = tpl.kind != BoxStore.Kind.WINDOWS && baseId.isNotEmpty()
                    ) {
                        val box = app.boxes.create(tpl.name, tpl.kind, baseId, tpl)
                        snack("建好容器 ${box.name}，点上面「装进容器」开始装")
                    }
                    GhostButton("约 ${tpl.approxMb} MB", Modifier.width(104.dp), enabled = false) {}
                }
            }
        }
    }
}
