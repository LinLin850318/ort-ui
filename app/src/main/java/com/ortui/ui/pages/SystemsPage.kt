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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.native.GuestDiagnostics
import com.ortui.native.RootfsStore
import com.ortui.ui.LocalSnack
import com.ortui.ui.Tab
import com.ortui.ui.UiNav
import com.ortui.ui.kit.EmptyState
import com.ortui.ui.kit.FilterRow
import com.ortui.ui.kit.GhostButton
import com.ortui.ui.kit.HeroCard
import com.ortui.ui.kit.KeyValue
import com.ortui.ui.kit.Panel
import com.ortui.ui.kit.PrimaryButton
import com.ortui.ui.kit.ResultRow
import com.ortui.ui.kit.Screen
import androidx.compose.material.icons.rounded.DesktopWindows
import com.ortui.ui.kit.SectionTitle
import com.ortui.ui.kit.UpdateBanner
import com.ortui.ui.kit.VersionStrip
import com.ortui.ui.kit.SettingRow
import com.ortui.ui.kit.StatusPill
import com.ortui.ui.kit.Tone
import com.ortui.ui.kit.TonalButton
import kotlinx.coroutines.launch

/**
 * 系统页：装一台 PC 系统、管已装的、进桌面或终端。
 *
 * 这一页的关键不是好看，而是"点了确实开始下载"：每个安装按钮都直接调
 * RootfsStore.installDistro，进度来自 store 自己的 busy 状态与 onStep 回调，
 * 装完列表立刻刷新，不需要手动重进。
 */
@Composable
fun SystemsPage(app: OrtApp) {
    val context = LocalContext.current
    val snack = LocalSnack.current
    val scope = rememberCoroutineScope()
    val entries by app.rootfs.entries.collectAsState()
    val busy by app.rootfs.busy.collectAsState()
    var step by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(0) }
    var report by remember { mutableStateOf<GuestDiagnostics.Report?>(null) }
    var checking by remember { mutableStateOf(false) }

    val groups = listOf("全部", "国外", "国产", "需转换")
    val distros = remember(filter) {
        when (filter) {
            1 -> RootfsStore.DISTROS.filter { it.region != "cn" && it.arch == "aarch64" }
            2 -> RootfsStore.DISTROS.filter { it.region == "cn" }
            3 -> RootfsStore.DISTROS.filter { it.arch != "aarch64" }
            else -> RootfsStore.DISTROS
        }
    }

    val importArchive = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "rootfs.tar.gz"
        scope.launch {
            runCatching {
                app.rootfs.importArchive(uri, name) { step = it }
            }.onSuccess { snack("导入完成：$name") }
                .onFailure { snack("导入失败：${it.message ?: "看日志"}") }
            step = ""
        }
    }

    Screen {
        item { UpdateBanner() }
        item { VersionStrip() }
        item {
            HeroCard {
                Text(
                    if (entries.isEmpty()) "还没有用户空间" else "已装 ${entries.size} 套系统",
                    style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    if (entries.isEmpty())
                        "PRoot 直接跑本机 arm64，不用虚拟机。最轻的 Alpine 只有 4 MB，先把这条路走通再装别的。"
                    else
                        "点「桌面」连画面，点「终端」进 shell。同一套系统可以同时开桌面和终端。",
                    style = TextStyle(fontSize = 12.sp, lineHeight = 18.sp)
                )
                if (busy != null) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    Text(
                        listOfNotNull(busy, step.takeIf { it.isNotBlank() }).joinToString(" · "),
                        style = TextStyle(fontSize = 11.sp)
                    )
                }
            }
        }

        item { SectionTitle("装一套 PC 系统", "点一下就开始下载") }
        item {
            FilterRow(groups, filter) { filter = it }
        }
        items(distros.size) { index ->
            val distro = distros[index]
            val installed = entries.any { it.distro.startsWith(distro.id) || it.id == distro.id }
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            distro.name,
                            style = TextStyle(
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            distro.subtitle,
                            style = TextStyle(
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.5.sp,
                                lineHeight = 17.sp
                            )
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    StatusPill(
                        if (distro.arch == "aarch64") "原生" else "需转换",
                        if (distro.arch == "aarch64") Tone.NEUTRAL else Tone.WARN
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton(
                        when {
                            installed -> "再装一份"
                            busy != null -> "正在装…"
                            else -> "安装"
                        },
                        Modifier.weight(1f),
                        enabled = busy == null
                    ) {
                        scope.launch {
                            step = ""
                            snack("开始安装 ${distro.name}")
                            runCatching {
                                app.rootfs.installDistro(distro) { step = it }
                            }.onSuccess {
                                snack("${distro.name} 装好了")
                            }.onFailure {
                                snack("装不上：${it.message ?: "看终端日志"}")
                            }
                            step = ""
                        }
                    }
                    GhostButton("约 ${distro.approxMb} MB", Modifier.width(104.dp), enabled = false) {}
                }
            }
        }

        item { SectionTitle("已装系统", "${entries.size} 套") }
        if (entries.isEmpty()) {
            item {
                Panel {
                    EmptyState(
                        Icons.Rounded.Storage,
                        "列表是空的",
                        "上面随便挑一套装，装完这里会出现「桌面 / 终端 / 体检」三个入口。"
                    )
                }
            }
        }
        items(entries.size) { index ->
            val entry = entries[index]
            val health = remember(entry.id, entry.bytes) { app.rootfs.healthOf(entry) }
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            entry.name,
                            style = TextStyle(
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                        )
                        Text(
                            "${entry.distro} · ${if (entry.arch == "aarch64") "arm64 原生" else entry.arch + " 走指令转换"}",
                            style = TextStyle(
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.5.sp
                            )
                        )
                    }
                    StatusPill(
                        if (health.ok) "可用" else "待修",
                        if (health.ok) Tone.OK else Tone.BAD
                    )
                }
                Spacer(Modifier.height(8.dp))
                KeyValue(
                    "占用",
                    "${(if (health.bytes > 0) health.bytes else entry.bytes) / 1024 / 1024} MB" +
                        if (health.bytes <= 0) "（安装时量的）" else "（按实际文件量）"
                )
                KeyValue("安装于", app.rootfs.installedAtText(entry.installedAt))
                if (!health.ok) {
                    Spacer(Modifier.height(4.dp))
                    health.issues.take(3).forEach { issue ->
                        ResultRow(false, issue)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton("打开桌面", Modifier.weight(1f)) {
                        app.guestSessionFor(java.io.File(entry.dir), focus = true)
                        // 每套系统自己的端口，别都往 5900 挤。
                        app.desktop.activePort = app.deskPortOf(entry.id)
                        snack("正在进桌面…")
                        // 桌面页自己会 revive + 连接；这里只负责把会话和页签准备好。
                        com.ortui.ui.UiNav.go(com.ortui.ui.Tab.DESKTOP)
                    }
                    TonalButton("终端", Modifier.weight(1f)) {
                        app.startGuest(java.io.File(entry.dir))
                        com.ortui.ui.UiNav.go(com.ortui.ui.Tab.TERMINAL)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GhostButton("体检", Modifier.weight(1f), enabled = !checking) {
                        checking = true
                        scope.launch {
                            report = runCatching {
                                GuestDiagnostics.run(context, entry, app.bridge)
                            }.getOrNull()
                            checking = false
                            snack(report?.headline ?: "自检没跑起来")
                        }
                    }
                    GhostButton("删除", Modifier.weight(1f)) {
                        app.rootfs.remove(entry.id)
                        snack("${entry.name} 已删除")
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // 修一遍能修的：权限（执行位）、/bin/sh 链接、DNS、软件源、yg 工具。
                    GhostButton("修复", Modifier.weight(1f)) {
                        val done = app.rootfs.repair(entry)
                        snack(
                            if (done.any { it.contains("坏的") }) done.joinToString("；")
                            else "已修：${done.joinToString("、")}"
                        )
                        app.guestSessionFor(java.io.File(entry.dir))
                    }
                    // 装过软件之后占用会变；这里的数字以前一直停在安装那一刻。
                    GhostButton("重算占用", Modifier.weight(1f)) {
                        scope.launch {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                app.rootfs.recountSizes()
                            }
                            snack("已按实际文件重算占用")
                        }
                    }
                }
            }
        }

        report?.let { r ->
            item { SectionTitle("自检结果", r.headline) }
            item {
                Panel {
                    r.checks.forEach { check ->
                        ResultRow(
                            ok = check.level == GuestDiagnostics.Level.PASS,
                            text = "${check.label} · ${check.level.name}",
                            detail = check.detail + (check.fix?.let { " → $it" } ?: "")
                        )
                    }
                }
            }
        }

        item { SectionTitle("其它入口", "导入 / 宿主") }
        item {
            Panel {
                SettingRow(
                    Icons.Rounded.FolderOpen,
                    "导入本地 rootfs",
                    "tar.gz / tgz，比如 Debian minirootfs、厂商导出的系统包",
                    onClick = { importArchive.launch(arrayOf("*/*")) }
                )
                SettingRow(
                    Icons.Rounded.DesktopWindows,
                    "本地 Windows 系统",
                    "Windows 内核跑不了（无虚拟化）；本地 exe / zip / Wine 前缀在「应用」页导入",
                    onClick = { UiNav.go(Tab.APPS) }
                )
                SettingRow(
                    Icons.Rounded.Science,
                    "跑一次全链路自检",
                    "PRoot、指令转换、显示、音频、宿主桥逐项验证，只读不改",
                    enabled = entries.isNotEmpty() && !checking,
                    onClick = {
                        val entry = entries.firstOrNull() ?: return@SettingRow
                        checking = true
                        scope.launch {
                            report = runCatching {
                                GuestDiagnostics.run(context, entry, app.bridge)
                            }.getOrNull()
                            checking = false
                            snack(report?.headline ?: "自检没跑起来")
                        }
                    },
                    trailing = { Icon(Icons.Rounded.Refresh, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                )
                SettingRow(
                    Icons.Rounded.Download,
                    "安装内置 Alpine",
                    "不联网也能装，4 MB，用来确认整条链路能跑",
                    enabled = busy == null,
                    onClick = {
                        scope.launch {
                            runCatching { app.rootfs.installBuiltin { step = it } }
                                .onSuccess { snack("Alpine 装好了") }
                                .onFailure { snack("装不上：${it.message}") }
                            step = ""
                        }
                    }
                )
            }
        }
    }
}
