package com.ortui.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.ortui.model.ApplePlatform
import com.ortui.model.PlatformSupport
import dev.idroid.panel.IosBridge
import dev.idroid.panel.MainActivity

/**
 * iDroid is inside the same APK. This page only owns platform gating and the
 * entry point; firmware preparation still belongs to iDroid's own setup.
 */
@Composable
fun IosPage() {
    val context = LocalContext.current
    val firmware = IosBridge.firmwareInstalled(context)
    val missing = IosBridge.missingCpuFeatures()
    var platformIndex by rememberSaveable { mutableIntStateOf(0) }
    var notice by rememberSaveable { mutableStateOf("") }
    val platform = ApplePlatform.entries[platformIndex.coerceIn(0, ApplePlatform.entries.lastIndex)]
    val target = PlatformSupport.apple(platform)

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(androidx.compose.ui.graphics.Color(0xFF12161A))
                .padding(4.dp)
        ) {
            ApplePlatform.entries.forEachIndexed { index, item ->
                val active = index == platformIndex
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(15.dp))
                        .background(if (active) Jade.copy(alpha = 0.15f) else androidx.compose.ui.graphics.Color.Transparent)
                        .border(
                            1.dp,
                            if (active) Jade.copy(alpha = 0.32f) else androidx.compose.ui.graphics.Color.Transparent,
                            RoundedCornerShape(15.dp)
                        )
                        .clickable {
                            platformIndex = index
                            notice = ""
                        }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    BasicText(
                        item.short,
                        style = TextStyle(
                            color = if (active) Jade else TextMuted,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                        )
                    )
                }
            }
        }

        SectionLabel("平台", target.firmware)
        GlassPanel(Modifier.fillMaxWidth(), accent = if (platform == ApplePlatform.IOS) Jade else TextMuted) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        BasicText(
                            target.platform.label,
                            style = TextStyle(color = TextMain, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                        )
                        BasicText(
                            target.engine,
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                    StatusChip(
                        target.state.label,
                        active = target.state == com.ortui.model.SupportState.READY,
                        warn = target.state == com.ortui.model.SupportState.EXPERIMENTAL
                    )
                }
                Spacer(Modifier.height(14.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.035f))
                        .padding(14.dp)
                ) {
                    Column {
                        MetaRow("最低版本", "${target.minVersion}.0")
                        MetaRow(
                            "固件",
                            if (firmware && platform == ApplePlatform.IOS) "INSTALLED" else "MISSING",
                            if (firmware && platform == ApplePlatform.IOS) Jade else TextMuted
                        )
                        MetaRow(
                            "内存页",
                            "${IosBridge.pageSizeKb()} KB",
                            if (IosBridge.pageSizeKb() == 4) Jade else androidx.compose.ui.graphics.Color(0xFFFFB86B)
                        )
                    }
                }
                if (missing != null && missing.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    BasicText(
                        "CPU 缺少指令：$missing",
                        style = TextStyle(color = androidx.compose.ui.graphics.Color(0xFFFFB86B), fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    )
                }
            }
        }

        if (notice.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            GlassPanel(Modifier.fillMaxWidth(), accent = androidx.compose.ui.graphics.Color(0xFFFFB86B)) {
                BasicText(
                    notice,
                    style = TextStyle(color = TextMain.copy(alpha = 0.9f), fontSize = 12.sp, lineHeight = 18.sp)
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        ActionButton(
            text = when {
                platform == ApplePlatform.IOS && !firmware -> "打开 iDroid 向导"
                platform == ApplePlatform.IOS -> "进入 iOS"
                else -> "检查 ${target.platform.short} 支持"
            },
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                if (platform == ApplePlatform.IOS) {
                    context.startActivity(Intent(context, MainActivity::class.java))
                } else {
                    notice = PlatformSupport.refusal(target)
                }
            }
        )

        SectionLabel("能力")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                MetaRow("运行方式", "iDroid · 原生 arm64")
                MetaRow("图形", "CPU / Vulkan GPU")
                MetaRow("音频", "AudioLink")
                MetaRow("输入", "触摸 / 按键")
            }
        }

        if (target.state != com.ortui.model.SupportState.READY) {
            Spacer(Modifier.height(10.dp))
            BasicText(
                PlatformSupport.refusal(target),
                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.sp, fontFamily = FontFamily.Monospace)
            )
        }
    }
}
