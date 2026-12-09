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
import com.ortui.data.ConfigRepository
import com.ortui.model.PlatformSupport
import com.ortui.model.SupportState

@Composable
fun SupportPage(config: ConfigRepository.State) {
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
                    SupportRow(
                        badge = target.platform.short,
                        title = "${target.title} · ${target.minVersion}+",
                        meta = target.engine,
                        state = target.state
                    )
                }
            }
        }

        SectionLabel("Android", "API 37")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                SupportRow("AOSP", "Android 12–17 / LineageOS", "QEMU virtio · 分区直启", SupportState.READY)
                SupportDivider()
                SupportRow("GSI", "ARM64 + GMS · Android 17", "GKI 内核 · vendor / HWC 必需", SupportState.EXPERIMENTAL)
                SupportDivider()
                SupportRow("UML", "Andarium / 原生用户空间", "UML 内核 · 无 CPU 全系统模拟", SupportState.CATALOG)
                SupportDivider()
                SupportRow("ROM", "HyperOS / ColorOS / One UI", "boot + system / vendor 解包", SupportState.EXPERIMENTAL)
            }
        }

        SectionLabel("Desktop")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                SupportRow("Linux", "vmlinuz + initrd + rootfs", "QEMU · virtio", SupportState.READY)
                SupportDivider()
                SupportRow("PC", "Windows / Linux ISO", "x86_64 · qcow2 / vhd", SupportState.EXPERIMENTAL)
                SupportDivider()
                SupportRow("Harmony", "OpenHarmony 标准镜像", "开发板 .img / .bin", SupportState.CATALOG)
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
                MetaRow("QEMU", "ARM64 / x86_64", Jade)
                MetaRow("iDroid", "arm64 原生用户空间", Jade)
                MetaRow("UML", "需 Kernarium 运行时", TextMuted)
                MetaRow("机型配置", "${config.profiles.size} 条 · ${config.source.label}", TextMuted)
            }
        }

        Spacer(Modifier.height(10.dp))
        BasicText(
            "UML 与 macOS 仅在清单层开放；没有对应运行时或设备树时，启动会被明确拒绝。",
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
