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
import com.ortui.qemu.QemuSelfCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 兼容页：运行时到底行不行，出问题先看这里。
 *
 * 手机 ROM 五花八门——ELF 对齐、16KB 页、SELinux——出问题多半不是客机，是包没被
 * 系统正常映射。这一页把能自检的全列出来，报错能直接拿去查。
 */
@Composable
fun SupportPage(app: OrtApp) {
    val context = LocalContext.current
    val report by QemuSelfCheck.report.collectAsState()
    val scope = rememberCoroutineScope()
    var storage by remember { mutableStateOf<StorageGuard.Report?>(null) }
    var release by remember { mutableStateOf<UpdateService.Release?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var sweeping by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        storage = withContext(Dispatchers.IO) { runCatching { StorageGuard.report(context) }.getOrNull() }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        SectionLabel("运行时", "QEMU")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        if (report?.ok == true) "可以跑" else "检查中…",
                        style = TextStyle(color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    )
                    Spacer(Modifier.weight(1f))
                    StatusChip(
                        text = report?.abi ?: "——",
                        active = report?.ok == true,
                        warn = report != null && report?.ok == false
                    )
                }
                Spacer(Modifier.height(8.dp))
                report?.let { r ->
                    MetaRow("概况", r.summary.ifBlank { "—" })
                    MetaRow("固件", "${r.firmware.files} 个文件 · ${StorageGuard.gb(r.firmware.bytes)}")
                    MetaRow("依赖库", "${r.libraryFiles} 个")
                    MetaRow("页大小", r.pageSizeSummary.ifBlank { "${r.pageSizeBytes / 1024} KB" })
                    r.binaries.forEach { b ->
                        val text = b.version ?: b.error ?: "已打包"
                        MetaRow(b.name, if (text.length > 44) text.take(44) + "…" else text)
                    }
                    if (r.detail.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        r.detail.lineSequence().filter { it.isNotBlank() }.take(8).forEach {
                            TerminalLine(it, TextMuted)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                BasicText(
                    "自检在应用启动时就跑完，这里读结果。编译进来的 QEMU 是 TCG 用户态，不需要 root、不需要 KVM。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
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
                    val max = s.entries.maxOfOrNull { it.bytes }?.coerceAtLeast(1L) ?: 1L
                    s.entries.forEach { e ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            BasicText(
                                if (e.path.length > 22) "…" + e.path.takeLast(21) else e.path,
                                Modifier.width(150.dp),
                                style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                            )
                            BasicText(
                                StorageGuard.gb(e.bytes),
                                style = TextStyle(color = TextMain, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                            )
                        }
                        OrtProgressBar(((e.bytes * 100) / max).toInt(), Modifier.fillMaxWidth())
                        Spacer(Modifier.height(6.dp))
                    }
                    Spacer(Modifier.height(4.dp))
                    ActionButton(
                        if (sweeping) "清理中…" else "清理缓存与残留",
                        Modifier.fillMaxWidth(),
                        primary = false,
                        enabled = !sweeping
                    ) {
                        scope.launch {
                            sweeping = true
                            val removed = withContext(Dispatchers.IO) {
                                runCatching { StorageGuard.sweep(context) }.getOrDefault(emptyList())
                            }
                            storage = withContext(Dispatchers.IO) {
                                runCatching { StorageGuard.report(context) }.getOrNull()
                            }
                            sweeping = false
                            note = if (removed.isEmpty()) "没有可清理的残留" else "已清理 ${removed.size} 项"
                        }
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
                    if (rel.notes.isNotBlank()) {
                        BasicText(
                            rel.notes.take(240),
                            style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                        )
                    }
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

        SectionLabel("许可", "LICENSE")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "YouGuest 以 AGPL-3.0-or-later 发布；打包的 QEMU 与固件按 GPL-3.0 / LGPL-3.0 分发，" +
                        "源码在 gitee.com/Xie-2010/ort-ui 与 github.com/LinLin850318/ort-ui 同步公开。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 17.sp)
                )
                Spacer(Modifier.height(6.dp))
                TerminalLine("YouGuest ${BuildConfig.VERSION_NAME} · 纯 TCG 用户态 · 无 root")
            }
        }
    }
}
