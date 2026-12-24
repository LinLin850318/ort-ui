// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.content.Context
import android.net.Uri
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.data.StorageGuard
import com.ortui.native.ProotRuntime
import com.ortui.native.RootfsStore
import kotlinx.coroutines.launch
import java.io.File

/** 系统页：装了哪几套 Linux，占多少地方，删还是换。 */
@Composable
fun RootfsPage(app: OrtApp) {
    val context = LocalContext.current
    val entries by app.rootfs.entries.collectAsState()
    val busy by app.rootfs.busy.collectAsState()
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<String?>(null) }
    var confirmId by remember { mutableStateOf<String?>(null) }
    val prootOk = remember { ProotRuntime.isAvailable(context) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = displayName(context, uri) ?: "rootfs.tar.gz"
        scope.launch {
            runCatching {
                app.rootfs.importArchive(uri, name) { step -> note = step }
            }.onFailure { note = "导入失败：${it.message}" }
                .onSuccess { note = "已导入 $name" }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        SectionLabel("运行时", if (prootOk) "NATIVE" else "MISSING")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        "PRoot · 同构直接执行",
                        style = TextStyle(color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    )
                    Spacer(Modifier.weight(1f))
                    StatusChip(if (prootOk) "就绪" else "缺失", prootOk, !prootOk)
                }
                Spacer(Modifier.height(6.dp))
                MetaRow("版本", ProotRuntime.version(context))
                MetaRow("执行方式", "ptrace 重映射路径 + 自装 ELF，不经过内核 exec")
                MetaRow("指令翻译", "无（arm64 → arm64，本机 CPU 原生跑）")
                MetaRow("宿主开销", "只有 syscall 拦截，通常 3–8%")
            }
        }

        SectionLabel("已安装", "${entries.size} ROOTFS")
        if (entries.isEmpty()) {
            GlassPanel(Modifier.fillMaxWidth()) {
                BasicText(
                    "还一套都没有。内置 Alpine 解包最快（秒级）；要 glibc 和 apt 就装 Ubuntu 24.04；要滚动版就 Arch。",
                    style = TextStyle(color = TextMuted, fontSize = 12.sp, lineHeight = 18.sp)
                )
            }
            Spacer(Modifier.height(10.dp))
        }

        entries.forEach { entry ->
            GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(
                            entry.name,
                            style = TextStyle(color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        )
                        Spacer(Modifier.weight(1f))
                        val health = app.rootfs.healthOf(entry)
                        StatusChip(
                            if (health.ok) StorageGuard.gb(entry.bytes) else "需修复",
                            health.ok,
                            !health.ok
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    BasicText(
                        entry.distro,
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    )
                    Spacer(Modifier.height(3.dp))
                    BasicText(
                        "装于 ${app.rootfs.installedAtText(entry.installedAt)} · ${entry.dir}",
                        style = TextStyle(color = TextMuted.copy(alpha = 0.7f), fontSize = 9.sp, lineHeight = 13.sp)
                    )
                    val health = app.rootfs.healthOf(entry)
                    if (!health.ok) {
                        Spacer(Modifier.height(4.dp))
                        BasicText(
                            health.issues.joinToString(" · "),
                            style = TextStyle(color = Color(0xFFE0B060), fontSize = 10.sp, lineHeight = 14.sp)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionButton("进入终端", Modifier.weight(1.2f), primary = true) {
                            val s = app.startGuest(File(entry.dir))
                            note = if (s == null) "起不来：安装包里缺 libproot.so" else "会话已启动，切到「终端」页"
                        }
                        ActionButton(
                            if (confirmId == entry.id) "确认删除" else "删除",
                            Modifier.weight(0.9f),
                            primary = confirmId == entry.id
                        ) {
                            if (confirmId == entry.id) {
                                if (app.session.value?.let { true } == true) app.stopGuest()
                                app.rootfs.remove(entry.id)
                                confirmId = null
                                note = "已删除 ${entry.name}"
                            } else {
                                confirmId = entry.id
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    ActionButton("修复这套系统", Modifier.fillMaxWidth(), primary = false) {
                        val done = app.rootfs.repair(entry)
                        note = if (done.isEmpty()) "没找到能修的地方" else "已修复：${done.joinToString("、")}"
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        SectionLabel("装一套新系统", "ADD")
        RootfsStore.DISTROS.forEach { distro ->
            GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(
                            distro.name,
                            style = TextStyle(color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        )
                        Spacer(Modifier.weight(1f))
                        StatusChip(
                            if (distro.url == null) "内置" else "~${distro.approxMb} MB",
                            distro.url == null,
                            false
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    BasicText(
                        distro.subtitle,
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                    )
                    Spacer(Modifier.height(8.dp))
                    ActionButton(
                        text = if (busy == null) "安装 ${distro.name}" else busy!!,
                        modifier = Modifier.fillMaxWidth(),
                        primary = distro.url == null,
                        enabled = busy == null,
                        onClick = {
                            scope.launch {
                                runCatching { app.rootfs.installDistro(distro) { step -> note = step } }
                                    .onFailure { note = "安装失败：${it.message}" }
                                    .onSuccess { note = "${distro.name} 装好了" }
                            }
                        }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        ActionButton(
            text = "导入本地 rootfs（tar.gz / tgz）",
            modifier = Modifier.fillMaxWidth(),
            primary = false,
            enabled = busy == null,
            onClick = { picker.launch(arrayOf("*/*")) }
        )
        Spacer(Modifier.height(8.dp))
        BasicText(
            "下载都走国内镜像（阿里云 ubuntu-cdimage、中科大 archlinuxarm），失败不会动你已经装好的系统。" +
                "Arch 包体大、装桌面也重，手机空间紧就先 Alpine。",
            style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
        )
        note?.let {
            Spacer(Modifier.height(8.dp))
            BasicText(it, style = TextStyle(color = Jade, fontSize = 11.sp, lineHeight = 16.sp))
        }

        if (entries.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            GlassPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    BasicText(
                        "删掉一套 rootfs 就是删掉它里面所有文件，先想清楚有没有要留的数据。",
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                    )
                }
            }
        }
    }
}

private fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, null, null, null, null)?.use { c ->
        val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
    }
}.getOrNull() ?: uri.lastPathSegment
