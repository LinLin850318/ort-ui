// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import com.ortui.qemu.QemuConfig
import com.ortui.qemu.QemuVncActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 系统库：装进来的每一个系统都在这，能调资源、能删、能直接开。 */
@Composable
fun PcLibraryPage(app: OrtApp) {
    val context = LocalContext.current
    val images by app.repo.images.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var stage by remember { mutableStateOf("") }
    var tip by remember { mutableStateOf<String?>(null) }
    var confirmId by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "PC.iso"
        scope.launch {
            busy = true
            progress = 0
            stage = "准备"
            tip = null
            val r = runCatching {
                withContext(Dispatchers.IO) {
                    PcImporter(context, app.repo).import(
                        uri = uri,
                        displayName = name,
                        arch = if (app.caps.primaryAbi.startsWith("arm")) "arm64-v8a" else "x86_64",
                        memoryMb = 2048,
                        cpus = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
                    ) { p, t -> progress = p; stage = t }
                }
            }
            busy = false
            r.onSuccess { tip = "已加入 ${it.name}" }.onFailure { tip = "失败：${it.message}" }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        SectionLabel("系统库", "${images.size} IMAGES")
        if (images.isEmpty()) {
            GlassPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    BasicText(
                        "还没有系统",
                        style = TextStyle(color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    )
                    Spacer(Modifier.height(6.dp))
                    BasicText(
                        "ISO 和 qcow2/vmdk/raw 都能直接进库。ISO 是安装盘，启动时会在库里另建一块空的目标盘，客机装完系统第二次从硬盘启动。",
                        style = TextStyle(color = TextMuted, fontSize = 12.sp, lineHeight = 18.sp)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        ActionButton(
            text = if (busy) "$progress% · $stage" else "添加系统镜像",
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy,
            onClick = { picker.launch(arrayOf("*/*")) }
        )
        if (busy) {
            Spacer(Modifier.height(8.dp))
            OrtProgressBar(progress, Modifier.fillMaxWidth())
        }
        tip?.let {
            Spacer(Modifier.height(8.dp))
            BasicText(it, style = TextStyle(color = Jade, fontSize = 12.sp))
        }

        Spacer(Modifier.height(14.dp))
        images.forEach { image ->
            ImageCard(
                app = app,
                image = image,
                confirming = confirmId == image.id,
                onStart = { QemuVncActivity.open(context, image.id) },
                onDelete = {
                    if (confirmId == image.id) {
                        app.repo.remove(image)
                        confirmId = null
                    } else {
                        confirmId = image.id
                    }
                },
                onRetune = { mb, cpus -> tip = "已调整为 ${mb}MB / ${cpus} 核" }
            )
            Spacer(Modifier.height(10.dp))
        }

        if (images.isNotEmpty()) {
            GlassPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    BasicText(
                        "磁盘都在 library/<系统名>/ 下，删掉系统等于删掉那块盘，先把要留的数据从客机里拷出来。",
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageCard(
    app: OrtApp,
    image: SystemImage,
    confirming: Boolean,
    onStart: () -> Unit,
    onDelete: () -> Unit,
    onRetune: (Int, Int) -> Unit
) {
    val context = LocalContext.current
    var ram by remember(image.id, image.memoryMb) { mutableStateOf(image.memoryMb) }
    var cpus by remember(image.id, image.cpus) { mutableStateOf(image.cpus) }

    GlassPanel(Modifier.fillMaxWidth(), accent = if (image.bootable) Jade else androidx.compose.ui.graphics.Color.Transparent) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(InkRaised),
                    contentAlignment = Alignment.Center
                ) {
                    BasicText(
                        image.kind.badge,
                        style = TextStyle(color = Jade, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    BasicText(
                        image.name,
                        style = TextStyle(color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    )
                    Spacer(Modifier.height(2.dp))
                    BasicText(
                        "${image.media.label} · ${image.format} · ${human(image.sizeBytes)} · ${image.arch}",
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    )
                }
                StatusChip(
                    text = if (image.bootCount > 0) "已启动 ${image.bootCount}" else "未启动",
                    active = image.bootCount > 0
                )
            }

            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1024, 2048, 4096).forEach { v ->
                    SmallChip("${v / 1024}G", ram == v, Modifier.weight(1f)) { ram = v }
                }
                Spacer(Modifier.width(4.dp))
                listOf(2, 4, 8).forEach { v ->
                    SmallChip("$v 核", cpus == v, Modifier.weight(1f)) { cpus = v }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("" to "跟随窗口", "1280x720" to "720P", "1920x1080" to "1080P").forEach { (value, label) ->
                    SmallChip(label, image.resolution == value, Modifier.weight(1f)) {
                        PcImporter(context, app.repo).tuneDisplay(image, value, image.forwards)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("2222:22" to "SSH", "8080:80" to "Web", "3389:3389" to "RDP").forEach { (value, label) ->
                    val on = image.forwards.split(',').any { it.trim() == value }
                    SmallChip(
                        if (on) "$label ✓" else label,
                        on,
                        Modifier.weight(1f)
                    ) {
                        val set = image.forwards.split(',').map { it.trim() }.filter { it.isNotBlank() }.toMutableSet()
                        if (on) set.remove(value) else set.add(value)
                        PcImporter(context, app.repo).tuneDisplay(image, image.resolution, set.joinToString(","))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            BasicText(
                image.note.ifBlank { if (image.media == com.ortui.model.MediaType.ISO) QemuConfig.WINDOWS_NOTE else "直接以磁盘方式挂载" },
                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.sp)
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton("启动", Modifier.weight(1.3f), primary = !confirming, onClick = onStart)
                ActionButton("存资源", Modifier.weight(1f), primary = false) {
                    PcImporter(app, app.repo).retune(image, ram, cpus); onRetune(ram, cpus)
                }
                ActionButton(
                    if (confirming) "确认删除" else "删除",
                    Modifier.weight(1f),
                    primary = confirming,
                    enabled = true,
                    onClick = onDelete
                )
            }
            Spacer(Modifier.height(6.dp))
            BasicText(
                image.dir,
                style = TextStyle(color = TextMuted.copy(alpha = 0.7f), fontSize = 9.sp, fontFamily = FontFamily.Monospace, lineHeight = 13.sp)
            )
        }
    }
}

/** 兼容页顶部的那条细提示，只在有内容时露出。 */
@Composable
fun TinyHint(text: String, color: androidx.compose.ui.graphics.Color = TextMuted) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(4.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        BasicText(text, style = TextStyle(color = color, fontSize = 11.sp, lineHeight = 15.sp))
    }
}
