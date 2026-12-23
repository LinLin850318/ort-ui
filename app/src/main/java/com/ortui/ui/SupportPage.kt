// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.content.Intent
import android.net.Uri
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
import androidx.compose.runtime.mutableStateListOf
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
import com.ortui.BuildConfig
import com.ortui.OrtApp
import com.ortui.data.StorageGuard
import com.ortui.data.UpdateService
import com.ortui.native.ProotRuntime
import com.ortui.native.ShellSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 兼容页：这套执行层到底通不通，出问题先看这里。
 *
 * 不用 QEMU 之后，能坏的地方只剩三处：PRoot 二进制、rootfs 目录、内核是否允许 ptrace。
 * 这三样都能现场验证，所以这一页给的是实测结果，不是"应该没问题"。
 */
@Composable
fun SupportPage(app: OrtApp) {
    val context = LocalContext.current
    val entries by app.rootfs.entries.collectAsState()
    val scope = rememberCoroutineScope()
    val checks = remember { mutableStateListOf<Pair<String, String>>() }
    var storage by remember { mutableStateOf<StorageGuard.Report?>(null) }
    var release by remember { mutableStateOf<UpdateService.Release?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var swept by remember { mutableStateOf<String?>(null) }

    suspend fun runChecks() {
        checks.clear()
        val exe = ProotRuntime.binary(context)
        checks += "PRoot 二进制" to (exe?.absolutePath ?: "缺失")
        checks += "可执行" to if (ProotRuntime.isAvailable(context)) "是" else "否（安装包可能不完整）"
        checks += "版本" to ProotRuntime.version(context)
        checks += "rootfs 数量" to "${entries.size}"
        val root = entries.firstOrNull()?.let { File(it.dir) }
        if (root != null) {
            val (ok, detail) = ShellSession.selfCheck(root, exe ?: File("/nonexistent"))
            checks += "跑一条命令" to if (ok) "通过：$detail" else "失败：$detail"
            checks += "uname" to runCatching {
                ProotRuntime.runOnce(context, root, "uname -a", 10_000).getOrDefault("")
            }.getOrDefault("")
            checks += "网络" to runCatching {
                ProotRuntime.runOnce(context, root, "cat /etc/resolv.conf | head -2", 8_000).getOrDefault("")
            }.getOrDefault("")
        } else {
            checks += "跑一条命令" to "跳过（还没装 rootfs）"
        }
        storage = withContext(Dispatchers.IO) { runCatching { StorageGuard.report(context) }.getOrNull() }
    }

    LaunchedEffect(entries.size) { runChecks() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        SectionLabel("自检", "CHECK")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        "执行层",
                        style = TextStyle(color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    )
                    Spacer(Modifier.weight(1f))
                    val ok = checks.any { it.first == "可执行" && it.second == "是" }
                    StatusChip(if (ok) "可用" else "待查", ok, !ok)
                }
                Spacer(Modifier.height(8.dp))
                checks.forEach { (label, value) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        BasicText(
                            label,
                            Modifier.width(78.dp),
                            style = TextStyle(color = TextMuted, fontSize = 11.sp)
                        )
                        BasicText(
                            value.ifBlank { "—" },
                            style = TextStyle(color = TextMain, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 15.sp)
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                ActionButton("重新自检", Modifier.fillMaxWidth(), primary = false) {
                    scope.launch { runChecks() }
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
                note?.let {
                    Spacer(Modifier.height(6.dp))
                    BasicText(it, style = TextStyle(color = Jade, fontSize = 11.sp))
                }
            }
        }

        SectionLabel("为什么不用 QEMU", "WHY")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "手机没有 KVM，QEMU 只能走 TCG：每条客机指令都要先翻译成宿主指令，Windows 开机几分钟、" +
                        "画面还要经 VNC 编码再解回来，中间任何一环出问题就是黑屏或卡死。\n\n" +
                        "这里的做法是换掉整条执行层：rootfs 与手机同为 arm64，PRoot 只重定向路径，" +
                        "指令由本机 CPU 直接执行，没有翻译、没有虚拟显卡、没有开机自检。代价是不能再跑 x86 的 " +
                        "Windows 整机——那需要另一条路（box64 + Wine 跑单应用），不属于这一版。",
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
                        "源码：gitee.com/Xie-2010/ort-ui 与 github.com/LinLin850318/ort-ui。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 17.sp)
                )
                Spacer(Modifier.height(6.dp))
                TerminalLine("YouGuest ${BuildConfig.VERSION_NAME} · PRoot · 无指令翻译")
            }
        }
    }
}
