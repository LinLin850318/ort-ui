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
import com.ortui.native.PerfProfile
import com.ortui.native.PerfProbe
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
    // PerfProfile 里是普通字段而不是 State，改完用这个计数器触发重组。
    var perfTick by remember { mutableStateOf(0) }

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
                MetaRow("宿主开销", "只有 syscall 拦截 · 见下方性能面板")
                MetaRow("指令转换", app.engines.summary())
            }
        }

        SectionLabel("指令转换", "X86_64 → ARM64")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                MetaRow("高速引擎", if (app.engines.box64() != null) "Box64（内置 · 动态重编译）" else "未内置")
                BasicText(
                    "客机是 x86_64 时，本机 CPU 不认识那些指令，需要用户态翻译器。内置的 Box64 把 x86_64 "
                        + "指令按块重编译成 arm64 机器码并缓存，同一段代码跑第二遍几乎只有搬运成本；"
                        + "qemu-user 是逐条解释，作为不兼容时的兜底。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
                Spacer(Modifier.height(4.dp))
                BasicText(
                    "它不是虚拟机：没有磁盘镜像、没有虚拟设备，系统调用照样直通宿主内核，" +
                        "画面仍然是本应用自己的 RFB 链路。代价是慢——命令类操作约 4–8 倍，" +
                        "编译和渲染 10–20 倍。",
                    style = TextStyle(color = TextMuted.copy(alpha = 0.8f), fontSize = 10.sp, lineHeight = 15.sp)
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = if (app.engines.binary("x86_64") != null) "x86_64 已就绪" else "下载 x86_64 引擎",
                        modifier = Modifier.weight(1f),
                        primary = app.engines.binary("x86_64") == null,
                        enabled = busy == null && app.engines.binary("x86_64") == null,
                        onClick = {
                            scope.launch {
                                runCatching { app.engines.ensure("x86_64") { step -> note = step } }
                                    .onFailure { note = "引擎下载失败：${it.message}" }
                                    .onSuccess { note = "x86_64 指令转换引擎就绪" }
                            }
                        }
                    )
                    ActionButton(
                        text = if (app.engines.binary("i386") != null) "i386 已就绪" else "下载 i386 引擎",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        enabled = busy == null && app.engines.binary("i386") == null,
                        onClick = {
                            scope.launch {
                                runCatching { app.engines.ensure("i386") { step -> note = step } }
                                    .onFailure { note = "引擎下载失败：${it.message}" }
                                    .onSuccess { note = "i386 指令转换引擎就绪" }
                            }
                        }
                    )
                }
                Spacer(Modifier.height(6.dp))
                ActionButton(
                    text = "实测 Box64 / qemu 速度",
                    modifier = Modifier.fillMaxWidth(),
                    primary = false,
                    enabled = busy == null && entries.any { it.arch == "x86_64" },
                    onClick = {
                        val entry = entries.firstOrNull { it.arch == "x86_64" }
                        if (entry != null) {
                            scope.launch {
                                note = "正在跑同一段 x86_64 循环，两个引擎各三轮…"
                                val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    PerfProbe.compareEngines(context, File(entry.dir), app.engines)
                                }
                                note = "指令速率：" + report.text
                                perfTick++
                            }
                        }
                    }
                )
            }
        }

        SectionLabel("性能", "PERF")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                perfTick.let {
                    MetaRow("当前档位", PerfProfile.summary())
                    MetaRow("自测结论", PerfProfile.note)
                }
                Spacer(Modifier.height(6.dp))
                BasicText(
                    "arm64 客机是指令级原生：编译、解码、计算这类纯 CPU 的活和真机一样快，开销只在" +
                        "系统调用这一层。seccomp 快路径让 PRoot 只拦需要改写的调用，其余直接放行，" +
                        "apt、解包、桌面启动这些 syscall 密集的动作差别最大；纯计算的活它一分钱都不收。" +
                        "x86_64 客机另算——" +
                        "那是逐条翻译指令，快不了，界面上不会假装它快。",
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.sp)
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = "校准性能",
                        modifier = Modifier.weight(1f),
                        primary = !PerfProfile.calibrated,
                        enabled = busy == null && entries.isNotEmpty(),
                        onClick = {
                            val entry = entries.firstOrNull()
                            if (entry != null) {
                                scope.launch {
                                    note = "正在测：客机跑 12 次命令 vs 宿主跑 12 次…"
                                    val report = PerfProbe.calibrate(context, File(entry.dir), null)
                                    note = report.text
                                    perfTick++
                                }
                            }
                        }
                    )
                    ActionButton(
                        text = if (PerfProfile.seccomp) "seccomp 开" else "seccomp 关",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        enabled = busy == null,
                        onClick = {
                            PerfProfile.setSeccomp(context, !PerfProfile.seccomp)
                            note = if (PerfProfile.seccomp) "已打开 seccomp 快路径（下次启动生效）"
                            else "已关闭 seccomp 快路径（兼容优先）"
                            perfTick++
                        }
                    )
                }
                Spacer(Modifier.height(6.dp))
                ActionButton(
                    text = if (PerfProfile.lowLatency) "低延迟画面：开" else "低延迟画面：关",
                    modifier = Modifier.fillMaxWidth(),
                    primary = false,
                    enabled = busy == null,
                    onClick = {
                        PerfProfile.setLowLatency(context, !PerfProfile.lowLatency)
                        note = if (PerfProfile.lowLatency) "已开启连续推送（拖动更跟手），重连桌面生效"
                        else "已改回一问一答模式，重连桌面生效"
                        perfTick++
                    }
                )
            }
        }

        SectionLabel("已安装", "${entries.size} ROOTFS")
        if (entries.isEmpty()) {
            GlassPanel(Modifier.fillMaxWidth()) {
                BasicText(
                    "还一套都没有。内置 Alpine 解包最快（秒级）；要 glibc 和 apt 就装 Ubuntu 24.04；要国产桌面就 Deepin 25 / openKylin；要滚动版就 Arch。",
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BasicText(
                            entry.distro,
                            style = TextStyle(
                                color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace
                            )
                        )
                        if (entry.arch != "aarch64" && entry.arch != "unknown") {
                            Spacer(Modifier.width(6.dp))
                            StatusChip("转换中", false, true)
                        }
                    }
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
        RootfsStore.DISTROS.filter { it.region != "cn" }.forEach { distro ->
            DistroCard(distro, busy) {
                scope.launch {
                    runCatching { app.rootfs.installDistro(distro) { step -> note = step } }
                        .onFailure { note = "安装失败：${it.message}" }
                        .onSuccess { note = "${distro.name} 装好了" }
                }
            }
        }

        SectionLabel("国产发行版", "CN")
        RootfsStore.DISTROS.filter { it.region == "cn" }.forEach { distro ->
            DistroCard(distro, busy) {
                scope.launch {
                    runCatching { app.rootfs.installDistro(distro) { step -> note = step } }
                        .onFailure { note = "安装失败：${it.message}" }
                        .onSuccess { note = "${distro.name} 装好了" }
                }
            }
        }
        SectionLabel("需指令转换", "AMD64")
        RootfsStore.DISTROS.filter { it.region == "emu" }.forEach { distro ->
            DistroCard(distro, busy) {
                scope.launch {
                    runCatching { app.rootfs.installDistro(distro) { step -> note = step } }
                        .onFailure { note = "安装失败：${it.message}" }
                        .onSuccess { note = "${distro.name} 装好了（已配指令转换）" }
                }
            }
        }
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "银河麒麟 / 统信 UOS 没有公开的 arm64 镜像与源，只能导入自己的 rootfs：",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
                Spacer(Modifier.height(4.dp))
                RootfsStore.IMPORT_ONLY.forEach { (name, hint) ->
                    BasicText(
                        "· $name — $hint",
                        style = TextStyle(color = TextMuted.copy(alpha = 0.75f), fontSize = 10.sp, lineHeight = 15.sp)
                    )
                    Spacer(Modifier.height(2.dp))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        ActionButton(
            text = "导入本地 rootfs（tar.gz / tgz）",
            modifier = Modifier.fillMaxWidth(),
            primary = false,
            enabled = busy == null,
            onClick = { picker.launch(arrayOf("*/*")) }
        )
        Spacer(Modifier.height(8.dp))
        BasicText(
            "下载走国内镜像（阿里云 ubuntu-cdimage / deepin / openkylin、中科大 archlinuxarm）；" +
                "deepin 与 openKylin 没有单独的 rootfs 包，是从官方 Docker arm64 镜像里逐层解出来的。" +
                "导入的 rootfs 若是 x86_64（麒麟 / UOS 多为这种），会自动识别并配好指令转换。" +
                "失败不会动你已经装好的系统。",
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

@Composable
private fun DistroCard(distro: RootfsStore.Distro, busy: String?, onInstall: () -> Unit) {
    val builtin = distro.url == null && distro.oci == null
    GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    distro.name,
                    style = TextStyle(color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                )
                Spacer(Modifier.weight(1f))
                StatusChip(
                    when {
                        builtin -> "内置"
                        distro.oci != null -> "镜像 ~${distro.approxMb} MB"
                        else -> "~${distro.approxMb} MB"
                    },
                    builtin,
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
                primary = builtin,
                enabled = busy == null,
                onClick = onInstall
            )
        }
    }
    Spacer(Modifier.height(8.dp))
}

private fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, null, null, null, null)?.use { c ->
        val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
    }
}.getOrNull() ?: uri.lastPathSegment
