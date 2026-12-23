// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.data.PcImporter
import com.ortui.model.SystemImage
import com.ortui.model.human
import com.ortui.qemu.QemuLocator
import com.ortui.qemu.QemuSelfCheck
import com.ortui.qemu.QemuVncActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * PC 页：这台手机能跑成什么样，以及"现在就跑一个系统"。
 *
 * 只做三件事：报宿主底子（RAM/核数/QEMU）、给这台虚拟机分配资源、把 ISO 装进来启动。
 * 装系统这件事交给客机自己：这里只负责建一块空的 qcow2 目标盘。
 */
@Composable
fun PcPage(app: OrtApp) {
    val context = LocalContext.current
    val images by app.repo.images.collectAsState()
    val report by QemuSelfCheck.report.collectAsState()
    val scope = rememberCoroutineScope()

    var ramMb by remember { mutableStateOf(defaultMemoryMb(app)) }
    var cpus by remember { mutableStateOf(defaultCpus()) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var stage by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = queryName(context, uri) ?: "PC.iso"
        scope.launch {
            busy = true
            message = null
            progress = 0
            stage = "准备"
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    PcImporter(context, app.repo).import(
                        uri = uri,
                        displayName = name,
                        arch = if (app.caps.primaryAbi.startsWith("arm")) "arm64-v8a" else "x86_64",
                        memoryMb = ramMb,
                        cpus = cpus
                    ) { pct, text -> progress = pct; stage = text }
                }
            }
            busy = false
            result.onSuccess { image ->
                message = "已加入：${image.name} · ${image.kind.label}"
                QemuVncActivity.open(context, image.id)
            }.onFailure { message = "导入失败：${it.message}" }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        SectionLabel("宿主", "HOST")
        GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        "${app.caps.manufacturer} ${app.caps.model}".trim().ifBlank { "本机" },
                        style = TextStyle(color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    )
                    Spacer(Modifier.weight(1f))
                    StatusChip(
                        text = if (report?.ok == true) "QEMU 就绪" else "运行时就绪中",
                        active = report?.ok == true,
                        warn = report != null && report?.ok == false
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth()) {
                    StatTile("${app.caps.totalRamBytes / 1024 / 1024 / 1024} GB", "内存", Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    StatTile("${Runtime.getRuntime().availableProcessors()}", "核心", Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    StatTile("$sdkInt", "API", Modifier.weight(1f))
                }
                Spacer(Modifier.height(10.dp))
                MetaRow("QEMU", qemuVersionLine(context))
                MetaRow("TCG", "多线程翻译 · tb-size 1024 · aio=threads")
                MetaRow("共享目录", "9p：files/share → 客机 mount -t 9p youguest")
            }
        }

        SectionLabel("这台虚拟机", "ALLOC")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                MetaRow("内存", "$ramMb MB")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1024, 2048, 3072, 4096).forEach { value ->
                        SmallChip(
                            text = if (value >= 1024) "${value / 1024} GB" else "$value MB",
                            selected = ramMb == value,
                            modifier = Modifier.weight(1f)
                        ) { ramMb = value }
                    }
                }
                Spacer(Modifier.height(10.dp))
                MetaRow("CPU", "$cpus 核")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1, 2, 4, 6, 8).forEach { value ->
                        SmallChip(
                            text = "$value",
                            selected = cpus == value,
                            modifier = Modifier.weight(1f)
                        ) { cpus = value.coerceAtMost(Runtime.getRuntime().availableProcessors().coerceAtLeast(1) * 2) }
                    }
                }
                Spacer(Modifier.height(10.dp))
                BasicText(
                    "多给一核就多一条翻译线程；内存超过宿主一半会拖慢整机，2–3 GB 跑 Windows 精简版、1–2 GB 跑 Linux 桌面最稳。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
            }
        }

        SectionLabel("装一个系统", "BOOT")
        ActionButton(
            text = if (busy) "$progress% · $stage" else "选择 ISO / 磁盘镜像并启动",
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy,
            onClick = { picker.launch(arrayOf("*/*")) }
        )
        if (busy) {
            Spacer(Modifier.height(8.dp))
            OrtProgressBar(progress, Modifier.fillMaxWidth())
        }
        message?.let {
            Spacer(Modifier.height(8.dp))
            BasicText(it, style = TextStyle(color = Jade, fontSize = 12.sp, lineHeight = 17.sp))
        }
        Spacer(Modifier.height(8.dp))
        BasicText(
            "Windows 需要原版 ISO；Linux 建议 XFCE/LXQt 桌面。第一次启动会自动建一块 32 GB（Windows）/16 GB（Linux）的稀疏 qcow2，只按实际写入占空间。",
            style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
        )

        if (images.isNotEmpty()) {
            SectionLabel("最近", "${images.size} ITEMS")
            images.take(3).forEach { image ->
                RecentRow(app, image) { QemuVncActivity.open(context, image.id) }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun RecentRow(app: OrtApp, image: SystemImage, onStart: () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    image.name,
                    style = TextStyle(color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                )
                Spacer(Modifier.weight(1f))
                StatusChip(text = image.kind.badge + " " + image.media.label, active = true)
            }
            Spacer(Modifier.height(4.dp))
            BasicText(
                "${human(image.sizeBytes)} · ${image.arch} · ${if (image.bootCount > 0) "启动过 ${image.bootCount} 次" else "未启动"}",
                style = TextStyle(color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            )
            Spacer(Modifier.height(10.dp))
            ActionButton("启动", Modifier.fillMaxWidth(), primary = false, onClick = onStart)
        }
    }
}

@Composable
fun SmallChip(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    ActionButton(
        text = text,
        modifier = modifier.height(38.dp),
        primary = selected,
        onClick = onClick
    )
}

private fun defaultCpus(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

private fun defaultMemoryMb(app: OrtApp): Int {
    val total = app.caps.totalRamBytes / 1024 / 1024
    return when {
        total >= 12 * 1024 -> 4096
        total >= 8 * 1024 -> 3072
        else -> 2048
    }
}

private val sdkInt: Int get() = android.os.Build.VERSION.SDK_INT

private fun queryName(context: android.content.Context, uri: android.net.Uri): String? =
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull() ?: uri.lastPathSegment

/** 只为了拿到一行 QEMU 版本号的便利函数（界面里用）。 */
fun qemuVersionLine(context: android.content.Context): String =
    runCatching {
        QemuLocator.binaries(context).joinToString(" · ") { "${it.name} ${it.version ?: "?"}" }
    }.getOrDefault("未打包 QEMU")
