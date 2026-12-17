// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.dialog.CouiDialogAction
import com.itos.coui.dialog.Dialog
import com.ortui.data.PublicDownloads
import com.ortui.data.VmManager
import com.ortui.model.SystemImage
import com.ortui.model.human
import com.ortui.vm.KernelProbe
import com.ortui.vm.PrivilegeLevel
import com.ortui.vm.SplitModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 虚拟机管理：把 [VmManager] 的操作摆到界面上。
 * 每张镜像卡片对应 library/<id> 目录，第一次打开时登记一份 manifest.txt。
 */
@Composable
fun VmManagePage(
    images: List<SystemImage>,
    libraryDir: File,
    onClose: () -> Unit,
    onChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember(libraryDir) { VmManager(libraryDir) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<SystemImage?>(null) }
    var pendingReset by remember { mutableStateOf<SystemImage?>(null) }
    var pendingClone by remember { mutableStateOf<SystemImage?>(null) }
    var slimTarget by remember { mutableStateOf<SystemImage?>(null) }
    var slimText by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(0) }

    fun run(label: String, block: suspend () -> String) {
        if (busy) return
        busy = true
        status = label
        scope.launch {
            val message = runCatching { withContext(Dispatchers.IO) { block() } }
                .getOrElse { "失败：${it.message ?: it.javaClass.simpleName}" }
            status = message
            busy = false
            tick++
            onChanged()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .padding(bottom = 20.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ActionButton(text = "返回", primary = false, onClick = onClose)
            Spacer(Modifier.height(0.dp))
            BasicText(
                "  虚拟机管理",
                style = TextStyle(color = TextMain, fontSize = 18.sp, lineHeight = 24.8.sp)
            )
        }
        Spacer(Modifier.height(10.dp))
        KernelCard()
        Spacer(Modifier.height(10.dp))
        if (status.isNotBlank()) {
            BasicText(
                status,
                style = TextStyle(color = Jade, fontSize = 11.sp, lineHeight = 15.2.sp, fontFamily = FontFamily.Monospace)
            )
            Spacer(Modifier.height(8.dp))
        }
        SectionLabel("实例", "${images.size} VMS")

        if (images.isEmpty()) {
            BasicText(
                "还没有导入的系统。先在「系统」里导入一个 ROM，再回来管理。",
                style = TextStyle(color = TextMuted, fontSize = 12.sp, lineHeight = 16.6.sp)
            )
            return@Column
        }

        images.forEach { image ->
            val vm = remember(image.id, tick) {
                runCatching {
                    manager.adopt(
                        File(image.dir), image.id, image.name,
                        rom = image.matchedDevice.ifBlank { image.name },
                        arch = image.arch
                    )
                }.getOrNull()
            }
            val overview = remember(image.id, tick) { runCatching { manager.overview(image.id) }.getOrNull() }
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.035f))
                    .padding(12.dp)
            ) {
                BasicText(image.name, style = TextStyle(color = TextMain, fontSize = 14.sp, lineHeight = 19.3.sp))
                Spacer(Modifier.height(4.dp))
                BasicText(
                    buildString {
                        append("镜像 ${human(overview?.imageBytes ?: 0L)}")
                        append(" · 数据 ${human(overview?.dataBytes ?: 0L)}")
                        append(" · 分区 ${overview?.images?.size ?: 0}")
                        append(" · 精简 ${overview?.slimmed?.size ?: 0}")
                        append(" · 快照 ${overview?.snapshots ?: 0}")
                    },
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                )
                if ((overview?.slimmed?.size ?: 0) > 0) {
                    Spacer(Modifier.height(2.dp))
                    BasicText(
                        overview!!.slimmed.joinToString(", "),
                        style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = "导出备份",
                        modifier = Modifier.weight(1f),
                        enabled = !busy && vm != null,
                        onClick = {
                            val target = File(context.cacheDir, "backup-${image.id}.zip")
                            run("正在导出 ${image.name}") {
                                manager.export(image.id, target, includeUserData = true)
                                val saved = PublicDownloads.export(context, target)
                                target.delete()
                                saved?.let { "已导出到 $it" } ?: "已导出到缓存：${target.name}"
                            }
                        }
                    )
                    ActionButton(
                        text = "复制",
                        modifier = Modifier.weight(0.7f),
                        primary = false,
                        enabled = !busy && vm != null,
                        onClick = { pendingClone = image }
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = "精简组件",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        enabled = !busy && vm != null,
                        onClick = {
                            slimTarget = image
                            slimText = runCatching { manager.slimmed(image.id).joinToString(", ") }.getOrDefault("")
                        }
                    )
                    ActionButton(
                        text = "重置数据",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        enabled = !busy && vm != null,
                        onClick = { pendingReset = image }
                    )
                    ActionButton(
                        text = "删除",
                        modifier = Modifier.weight(0.6f),
                        primary = false,
                        enabled = !busy,
                        onClick = { pendingDelete = image }
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        BasicText(
            "备份包是普通 ZIP（manifest + images + 可选 userdata），可用「导入」恢复；" +
                "复制不会带用户数据；重置数据只清 userdata 与快照。",
            style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp)
        )
    }

    pendingDelete?.let { image ->
        Dialog(
            onDismissRequest = { pendingDelete = null },
            confirmAction = CouiDialogAction(text = "删除", onClick = {
                pendingDelete = null
                run("正在删除 ${image.name}") {
                    val ok = runCatching { manager.delete(image.id) }.getOrElse { false }
                    if (ok) "已删除；请在「系统」里刷新列表" else "删除失败：目录不可写"
                }
            }),
            dismissAction = CouiDialogAction(text = "取消", onClick = { pendingDelete = null }),
            title = "删除 ${image.name}？",
            message = "会删掉镜像、用户数据与快照，无法恢复。"
        )
    }

    pendingReset?.let { image ->
        Dialog(
            onDismissRequest = { pendingReset = null },
            confirmAction = CouiDialogAction(text = "重置", onClick = {
                pendingReset = null
                run("正在重置 ${image.name}") {
                    manager.resetData(image.id)
                    "已清空用户数据与快照，系统镜像保留"
                }
            }),
            dismissAction = CouiDialogAction(text = "取消", onClick = { pendingReset = null }),
            title = "重置 ${image.name} 的数据？",
            message = "只清 userdata.img 与快照，系统分区不动。"
        )
    }

    pendingClone?.let { image ->
        Dialog(
            onDismissRequest = { pendingClone = null },
            confirmAction = CouiDialogAction(text = "复制", onClick = {
                pendingClone = null
                run("正在复制 ${image.name}") {
                    val clone = manager.clone(image.id)
                    "已复制为 ${clone.manifest.name}（不含用户数据）"
                }
            }),
            dismissAction = CouiDialogAction(text = "取消", onClick = { pendingClone = null }),
            title = "复制 ${image.name}？",
            message = "会复制系统镜像与精简清单，不复制用户数据；占用空间与镜像相当。"
        )
    }

    slimTarget?.let { image ->
        androidx.compose.foundation.layout.Box(
            Modifier
                .fillMaxSize()
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.55f)),
            contentAlignment = Alignment.Center
        ) {
            Column(
                Modifier
                    .fillMaxWidth(0.92f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(androidx.compose.ui.graphics.Color(0xFF101A22))
                    .padding(16.dp)
            ) {
                BasicText("精简 ${image.name} 的组件", style = TextStyle(color = TextMain, fontSize = 15.sp, lineHeight = 20.7.sp))
                Spacer(Modifier.height(6.dp))
                BasicText(
                    "填包名，逗号或换行分隔；清空并保存即恢复全部。清单由客机侧执行。",
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp)
                )
                Spacer(Modifier.height(10.dp))
                com.itos.coui.textfield.TextField(
                    value = slimText,
                    onValueChange = { slimText = it },
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = "取消",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        onClick = { slimTarget = null }
                    )
                    ActionButton(
                        text = "保存",
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val lines = slimText.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                            slimTarget = null
                            run("正在保存精简清单") {
                                manager.slim(image.id, lines)
                                "已记录 ${lines.size} 个组件"
                            }
                        }
                    )
                }
            }
        }
    }
}


/** 宿主内核 / GKI / 分裂内核模块的现场状态，外加一个安装入口。 */
@androidx.compose.runtime.Composable
private fun KernelCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(KernelProbe.read(context, PrivilegeLevel.NONE)) }
    var log by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column {
            BasicText(
                "宿主内核",
                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace, letterSpacing = 1.4.sp)
            )
            Spacer(Modifier.height(6.dp))
            BasicText(
                state.version,
                style = TextStyle(color = TextMain, fontSize = 11.sp, lineHeight = 15.2.sp, fontFamily = FontFamily.Monospace)
            )
            Spacer(Modifier.height(4.dp))
            BasicText(
                state.gki + " · 页 ${state.pageKb}K",
                style = TextStyle(color = if (state.gki.startsWith("GKI 匹配")) Jade else Color(0xFFFFB74D), fontSize = 10.sp, lineHeight = 13.8.sp)
            )
            Spacer(Modifier.height(4.dp))
            BasicText(
                state.note,
                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp)
            )
            if (log.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                BasicText(
                    log,
                    style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                )
            }
            Spacer(Modifier.height(8.dp))
            ActionButton(
                text = when {
                    state.moduleLoaded -> "模块已加载"
                    busy -> "安装中"
                    else -> "安装模块（需 root）"
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && !state.moduleLoaded,
                primary = !state.moduleLoaded
            ) {
                busy = true
                scope.launch {
                    val module = File(context.filesDir, SplitModule.MODULE_NAME)
                    log = withContext(Dispatchers.IO) { KernelProbe.install(context, module) }
                    state = KernelProbe.read(context, state.level)
                    busy = false
                }
            }
        }
    }
}
