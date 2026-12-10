package com.ortui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.clickable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.ortui.data.ConfigRepository
import com.ortui.data.PlatformDoctor
import com.ortui.model.PlatformSupport
import com.ortui.model.SupportState

@Composable
fun SupportPage(config: ConfigRepository.State) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var expanded by remember { mutableStateOf<String?>(null) }
    val checks = remember {
        PlatformDoctor.platforms.map { (id, _) -> PlatformDoctor.check(context, id) }
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        SectionLabel("Apple", "iOS 26 START")
        GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
            Column {
                PlatformSupport.appleTargets.forEachIndexed { index, target ->
                    if (index > 0) SupportDivider()
                    SupportRow(target.platform.short, "${target.title} · ${target.minVersion}+", target.engine, target.state)
                }
            }
        }

        SectionLabel("逐项检查", "点开看缺什么")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                checks.forEachIndexed { index, check ->
                    if (index > 0) SupportDivider()
                    Column(Modifier.fillMaxWidth().clickable {
                        expanded = if (expanded == check.id) null else check.id
                    }) {
                        SupportRow(check.id.take(4).uppercase(), check.title, check.engine, check.state)
                        if (expanded == check.id) {
                            Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                                check.requirements.forEach { req ->
                                    MetaRow(req.label, req.detail, if (req.ok) Jade else Color(0xFFFFB86B))
                                }
                                if (check.refusal.isNotBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                    BasicText(
                                        check.refusal,
                                        style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        BasicText(
            "Windows ISO 按卷标与 sources/install.wim 等目录特征识别；VHD/VHDX 启动前转 qcow2，" +
                "只有 ISO 时自动创建安装盘。不内置微软镜像，请自备原版 ISO。",
            style = TextStyle(
                color = TextMuted.copy(alpha = 0.72f),
                fontSize = 10.sp,
                lineHeight = 15.sp,
                fontFamily = FontFamily.Monospace
            )
        )

        SectionLabel("引擎")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                val qemu = com.ortui.qemu.QemuLocator.hasAny(context)
                MetaRow("QEMU", if (qemu) "已打包" else "未打包（本包只做检查与准备）", if (qemu) Jade else Color(0xFFFFB86B))
                MetaRow("iDroid", "arm64 原生用户空间", Jade)
                val userland = com.ortui.data.Userland.probe(context)
                MetaRow("UML 用户空间", if (userland.ready) "自研 init/rootfs 就绪" else userland.summary,
                    if (userland.ready) Jade else TextMuted)
                val darling = com.ortui.data.MacRuntime.plans(context, java.io.File(context.filesDir, "firmware-mac"))
                    .first { it.route == com.ortui.data.MacRuntime.Route.DARLING }
                MetaRow("macOS", if (darling.ok) "Darling 兼容层就绪" else "缺 " + darling.missing.joinToString("、"),
                    if (darling.ok) Jade else TextMuted)
                MetaRow("机型配置", "${config.profiles.size} 条 · ${config.source.label}", TextMuted)
            }
        }

        Spacer(Modifier.height(10.dp))
        BasicText(
            "状态来自本机实测：引擎缺失、分区缺失、架构不符都会逐条列出，不会用「支持」掩盖。",
            style = TextStyle(
                color = TextMuted.copy(alpha = 0.72f),
                fontSize = 10.sp,
                lineHeight = 15.sp,
                fontFamily = FontFamily.Monospace
            )
        )
    }
}

@Composable
private fun SupportRow(badge: String, title: String, meta: String, state: SupportState) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Jade.copy(alpha = 0.08f))
                .padding(horizontal = 7.dp, vertical = 5.dp)
        ) {
            BasicText(
                badge,
                style = TextStyle(color = Jade, fontSize = 8.sp, fontFamily = FontFamily.Monospace)
            )
        }
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            BasicText(
                title,
                style = TextStyle(color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            )
            BasicText(
                meta,
                style = TextStyle(color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            )
        }
        StatusChip(
            state.label,
            active = state == SupportState.READY,
            warn = state == SupportState.EXPERIMENTAL
        )
    }
}

@Composable
private fun SupportDivider() {
    Spacer(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(Color.White.copy(alpha = 0.05f))
    )
}
