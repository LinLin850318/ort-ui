// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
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
import androidx.compose.runtime.LaunchedEffect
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
import com.ortui.BuildConfig
import com.ortui.OrtApp
import com.ortui.data.CrashGuard
import com.ortui.data.StorageGuard
import com.ortui.data.UpdateService
import com.ortui.native.GuestDiagnostics
import com.ortui.native.PerfProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 兼容页：这套东西到底通不通，出问题先看这里。
 *
 * 不给"应该没问题"，给的是进客机里真跑一遍的结果：指令集、/tmp 可写性、apk、DNS、
 * 宿主桥的 HTTP 往返、桌面三件套。每一项都带"下一步做什么"，日志能一键导到下载目录。
 */
@Composable
fun SupportPage(app: OrtApp) {
    val context = LocalContext.current
    val entries by app.rootfs.entries.collectAsState()
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<GuestDiagnostics.Report?>(null) }
    var storage by remember { mutableStateOf<StorageGuard.Report?>(null) }
    var release by remember { mutableStateOf<UpdateService.Release?>(null) }
    var logFiles by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var note by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var swept by remember { mutableStateOf<String?>(null) }

    suspend fun runChecks() {
        checking = true
        val entry = entries.firstOrNull()
        report = withContext(Dispatchers.IO) {
            runCatching { GuestDiagnostics.run(context, entry, app.bridge) }.getOrNull()
        }
        storage = withContext(Dispatchers.IO) { runCatching { StorageGuard.report(context) }.getOrNull() }
        logFiles = withContext(Dispatchers.IO) { runCatching { CrashGuard.recent(context, 4) }.getOrDefault(emptyList()) }
        checking = false
    }

    LaunchedEffect(entries.size) { runChecks() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        SectionLabel("全链路体检", "CHECK")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        "执行层",
                        style = TextStyle(color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    )
                    Spacer(Modifier.weight(1f))
                    val r = report
                    StatusChip(
                        when {
                            checking -> "检查中"
                            r == null -> "待查"
                            else -> r.headline
                        },
                        active = r?.ok == true,
                        warn = r != null && !r.ok
                    )
                }
                Spacer(Modifier.height(8.dp))
                val r = report
                if (r == null) {
                    BasicText("检查中…", style = TextStyle(color = TextMuted, fontSize = 12.sp))
                } else {
                    r.checks.forEach { c ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                            BasicText(
                                when (c.level) {
                                    GuestDiagnostics.Level.PASS -> "✓"
                                    GuestDiagnostics.Level.WARN -> "!"
                                    GuestDiagnostics.Level.FAIL -> "✗"
                                    GuestDiagnostics.Level.SKIP -> "·"
                                },
                                Modifier.width(14.dp),
                                style = TextStyle(
                                    color = when (c.level) {
                                        GuestDiagnostics.Level.PASS -> Jade
                                        GuestDiagnostics.Level.WARN -> Color(0xFFE0B060)
                                        GuestDiagnostics.Level.FAIL -> Color(0xFFE06A6A)
                                        GuestDiagnostics.Level.SKIP -> TextMuted
                                    },
                                    fontSize = 11.sp, fontFamily = FontFamily.Monospace
                                )
                            )
                            BasicText(
                                c.label,
                                Modifier.width(84.dp),
                                style = TextStyle(color = TextMain, fontSize = 11.sp)
                            )
                            Column(Modifier.weight(1f)) {
                                BasicText(
                                    c.detail.ifBlank { "—" },
                                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 14.sp)
                                )
                                c.fix?.let {
                                    BasicText(
                                        "→ $it",
                                        style = TextStyle(color = Jade.copy(alpha = 0.85f), fontSize = 10.sp, lineHeight = 14.sp)
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                ActionButton(
                    if (checking) "检查中…" else "重新体检",
                    Modifier.fillMaxWidth(),
                    primary = false,
                    enabled = !checking
                ) { scope.launch { runChecks() } }
                val broken = report?.checks?.firstOrNull { it.level == GuestDiagnostics.Level.FAIL }
                if (broken != null && entries.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    ActionButton("按体检结果修一遍", Modifier.fillMaxWidth(), primary = true) {
                        val entry = entries.first()
                        val done = app.rootfs.repair(entry)
                        note = if (done.isEmpty()) "没有可自动修复的项：${broken.fix ?: broken.detail}"
                        else "已修：${done.joinToString("、")}；再体检一次看看"
                        scope.launch { runChecks() }
                    }
                }
            }
        }

        SectionLabel("运行日志", "LOG")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                if (logFiles.isEmpty()) {
                    BasicText(
                        "没有崩溃记录。桌面起不来时，客机里的日志在 /var/log/yg-*.log。",
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                    )
                } else {
                    logFiles.forEach { (name, text) ->
                        BasicText(
                            name,
                            style = TextStyle(color = TextMain, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        )
                        BasicText(
                            text.lines().takeLast(3).joinToString("\n"),
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 13.sp)
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                }
                Spacer(Modifier.height(4.dp))
                ActionButton("导出全部日志到「下载」", Modifier.fillMaxWidth(), primary = false) {
                    CrashGuard.export(context)
                        .onSuccess {
                            note = "已导出到 下载/YouGuest/"
                            Toast.makeText(context, "日志已导出到下载目录", Toast.LENGTH_SHORT).show()
                        }
                        .onFailure { note = "导出失败：${it.message}" }
                }
                Spacer(Modifier.height(8.dp))
                ActionButton("清空日志", Modifier.fillMaxWidth(), primary = false) {
                    CrashGuard.clear(context)
                    logFiles = emptyList()
                    note = "日志已清空"
                }
                note?.let {
                    Spacer(Modifier.height(6.dp))
                    BasicText(it, style = TextStyle(color = Jade, fontSize = 11.sp, lineHeight = 16.sp))
                }
            }
        }

        SectionLabel("后台与通知", "ALIVE")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "客机在后台跑编译、跑服务时，靠一条前台服务 + 一把 PARTIAL_WAKE_LOCK 撑着。" +
                        "系统省电策略仍然可能把它掐掉，下面两项能显著降低概率。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
                Spacer(Modifier.height(8.dp))
                ActionButton("允许发通知", Modifier.fillMaxWidth(), primary = false) {
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        val intent = Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                        runCatching { context.startActivity(intent) }
                            .onFailure { note = "打不开通知设置：${it.message}" }
                    } else {
                        note = "这个系统版本不需要单独授权通知"
                    }
                }
                Spacer(Modifier.height(8.dp))
                ActionButton("把本应用移出省电限制", Modifier.fillMaxWidth(), primary = false) {
                    val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:${context.packageName}"))
                    runCatching { context.startActivity(intent) }
                        .onFailure { note = "这个系统不支持直接跳转，手动到 设置-电池 里找本应用" }
                }
                Spacer(Modifier.height(8.dp))
                ActionButton("打开应用详情（看权限）", Modifier.fillMaxWidth(), primary = false) {
                    val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:${context.packageName}"))
                    runCatching { context.startActivity(intent) }
                }
                note?.let {
                    Spacer(Modifier.height(6.dp))
                    BasicText(it, style = TextStyle(color = Jade, fontSize = 11.sp, lineHeight = 16.sp))
                }
            }
        }

        SectionLabel("存储", "DISK")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                val s = storage
                if (s == null) {
                    BasicText("统计中…", style = TextStyle(color = TextMuted, fontSize = 12.sp))
                } else {
                    BasicText(
                        s.human,
                        style = TextStyle(color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    )
                    Spacer(Modifier.height(6.dp))
                    s.entries.forEach { e ->
                        MetaRow(e.path, StorageGuard.gb(e.bytes))
                    }
                    Spacer(Modifier.height(8.dp))
                    ActionButton("清理残留", Modifier.fillMaxWidth(), primary = false) {
                        scope.launch {
                            val removed = withContext(Dispatchers.IO) {
                                runCatching { StorageGuard.sweep(context) }.getOrDefault(emptyList())
                            }
                            swept = if (removed.isEmpty()) "没有可清理的残留" else "已清理 ${removed.size} 项"
                            storage = withContext(Dispatchers.IO) {
                                runCatching { StorageGuard.report(context) }.getOrNull()
                            }
                        }
                    }
                    swept?.let {
                        Spacer(Modifier.height(6.dp))
                        BasicText(it, style = TextStyle(color = Jade, fontSize = 11.sp))
                    }
                }
            }
        }

        SectionLabel("性能", "PERF")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                MetaRow("档位", PerfProfile.summary())
                MetaRow("自测", PerfProfile.note)
                Spacer(Modifier.height(4.dp))
                BasicText(
                    "能说的只有测出来的数：arm64 客机的指令是本机 CPU 直接执行的，纯计算与真机同级，" +
                        "差别全在 PRoot 的 syscall 拦截上（换来的代价是能装系统、能 apt、能当 root）。" +
                        "x86_64 客机是逐条翻译，慢几倍是物理事实，本应用不会把它说成接近原生。",
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.sp)
                )
            }
        }

        SectionLabel("更新", "OTA")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                MetaRow("当前版本", "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
                Spacer(Modifier.height(8.dp))
                ActionButton(
                    if (checking) "检查中…" else "检查更新",
                    Modifier.fillMaxWidth(),
                    primary = false,
                    enabled = !checking
                ) {
                    scope.launch {
                        checking = true
                        val r = withContext(Dispatchers.IO) { UpdateService.fetch() }
                        checking = false
                        r.onSuccess { rel ->
                            if (rel.newerThan(BuildConfig.VERSION_CODE)) {
                                release = rel
                                note = "发现 ${rel.versionName}（${rel.versionCode}）"
                            } else {
                                release = null
                                note = "已是最新"
                            }
                        }.onFailure { note = "检查失败：${it.message}" }
                    }
                }
                release?.let { rel ->
                    Spacer(Modifier.height(8.dp))
                    MetaRow("新版本", "${rel.versionName} · ${StorageGuard.gb(rel.size)}")
                    Spacer(Modifier.height(8.dp))
                    ActionButton("打开下载页", Modifier.fillMaxWidth(), primary = false) {
                        val url = rel.releasePage.ifBlank { rel.downloadUrl }
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }
                }
            }
        }

        SectionLabel("这套东西怎么工作", "WHY")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "执行：arm64 rootfs + PRoot，指令由本机 CPU 直接执行，PRoot 只接管路径与权限，" +
                        "没有虚拟显卡。\n\n" +
                        "x86_64 客机（麒麟 / UOS 的公开镜像多是这种）：多一层**用户态**指令翻译。" +
                        "它不是虚拟机——没有磁盘镜像、没有虚拟设备、不接管系统，只是像 ld.so 一样" +
                        "把一个进程的指令逐条翻掉；系统调用仍直通宿主内核，路径仍由 PRoot 解释。" +
                        "代价是慢：命令类操作约 4–8 倍，编译渲染 10–20 倍。\n\n" +
                        "画面：客机里 X 服务器出画面，VNC 服务编成 RFB 流（有 x11vnc 就用 Xvfb+x11vnc，" +
                        "没有就用 TigerVNC 的 Xvnc 一体进程）；手机上的客户端是自研实现" +
                        "（握手、像素格式、ZRLE/Hextile/Raw/CopyRect 解码、指针与键盘上报全自己写），" +
                        "不套浏览器、不引第三方整包。\n\n" +
                        "设备：宿主桥把电量、网络、传感器、定位、剪贴板、音量、震动、通知开成一条" +
                        "本地 HTTP，客机里的 yg 一条命令就能用。\n\n" +
                        "为什么不做整机虚拟化：手机没有 KVM，整套 QEMU 只能走 TCG，开机几分钟、" +
                        "还要自己造虚拟显卡与磁盘，任何一环出问题就是黑屏或卡死。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 18.sp)
                )
            }
        }

        SectionLabel("许可", "LICENSE")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "YouGuest 主体：AGPL-3.0-or-later。\n" +
                        "PRoot：GPL-2.0-or-later（静态构建来自 proot-me / ysdragon/proot-static，源码同源可查）。\n" +
                        "Alpine Linux：各软件包各自的许可（多为 MIT / GPL / BSD），详见镜像内 /usr/share/licenses。\n" +
                        "客机内的 Xvfb / x11vnc 由 apk 在用户设备上安装，不随 APK 分发。\n" +
                        "源码：gitee.com/Xie-2010/ort-ui 与 github.com/LinLin850318/ort-ui。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 17.sp)
                )
                Spacer(Modifier.height(6.dp))
                TerminalLine("YouGuest ${BuildConfig.VERSION_NAME} · PRoot · 自研画面链")
            }
        }
    }
}
