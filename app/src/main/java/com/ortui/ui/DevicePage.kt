package com.ortui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.data.ConfigRepository
import com.ortui.data.DeviceCapabilities
import com.ortui.model.DeviceProfile
import com.ortui.model.human
import com.ortui.qemu.QemuSelfCheck

@Composable
fun DevicePage(
    caps: DeviceCapabilities,
    config: ConfigRepository.State,
    selected: DeviceProfile?,
    onSelect: (DeviceProfile) -> Unit,
    onStart: (DeviceProfile) -> Unit,
    themeMode: Int = 0,
    onThemeMode: (Int) -> Unit = {}
) {
    val qemuReport by QemuSelfCheck.report.collectAsState()
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            StatTile(
                value = "${caps.sdkInt}",
                label = "ANDROID API",
                modifier = Modifier.weight(1f)
            )
            StatTile(
                value = caps.primaryAbi.replace("arm64-v8a", "arm64").replace("x86_64", "x64"),
                label = "ABI",
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            StatTile(
                value = human(caps.totalRamBytes),
                label = "MEMORY",
                modifier = Modifier.weight(1f)
            )
            StatTile(
                value = human(caps.availableStorageBytes),
                label = "FREE DISK",
                modifier = Modifier.weight(1f)
            )
        }

        SectionLabel("外观", if (themeMode == 0) "跟随系统" else if (themeMode == 1) "浅色" else "深色")
        GlassPanel(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(TextMain.copy(alpha = 0.05f))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                listOf("跟随系统", "浅色", "深色").forEachIndexed { index, label ->
                    val active = themeMode == index
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(13.dp))
                            .background(if (active) Jade.copy(alpha = 0.18f) else androidx.compose.ui.graphics.Color.Transparent)
                            .clickable { onThemeMode(index) }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        BasicText(
                            label,
                            style = TextStyle(
                                color = if (active) Jade else TextMuted,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                            )
                        )
                    }
                }
            }
        }

        SectionLabel("本机", "${caps.manufacturer} ${caps.model}".trim())
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                MetaRow("系统", "Android ${caps.release}")
                HLine()
                MetaRow("虚拟化", if (caps.kvmAvailable) "KVM / 硬件" else "TCG / 软件")
                HLine()
                MetaRow(
                    "QEMU",
                    if (qemuReport?.ok == true || (qemuReport == null && caps.engineReady)) "READY" else "MISSING",
                    if (qemuReport?.ok == true || (qemuReport == null && caps.engineReady)) Jade else TextMuted
                )
            }
            qemuReport?.let { report ->
                HLine()
                MetaRow("页大小 / 16 KB 兼容", report.pageSizeSummary)
            }
        }

        var profilesOpen by rememberSaveable { mutableStateOf(false) }
        CollapsibleLabel(
            text = "启动机型",
            count = config.profiles.size,
            trailing = config.source.label,
            expanded = profilesOpen,
            onToggle = { profilesOpen = !profilesOpen }
        )
        if (profilesOpen) {
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                if (config.profiles.isEmpty()) {
                    BasicText(
                        "没有机型配置",
                        style = TextStyle(color = TextMuted, fontSize = 12.sp, lineHeight = 16.6.sp)
                    )
                }
                config.profiles.forEachIndexed { index, profile ->
                    if (index > 0) HLine()
                    val active = profile.id == selected?.id
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onSelect(profile) }
                            .background(if (active) Jade.copy(alpha = 0.06f) else androidx.compose.ui.graphics.Color.Transparent)
                            .padding(vertical = 9.dp, horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .width(3.dp)
                                .height(18.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (active) Jade else TextMuted.copy(alpha = 0.25f))
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            BasicText(
                                profile.title,
                                style = TextStyle(
                                    color = if (active) TextMain else TextMain.copy(alpha = 0.86f),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            )
                            BasicText(
                                profile.summary,
                                style = TextStyle(
                                    color = TextMuted,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        if (active) StatusChip("SELECT", active = true)
                    }
                }
            }
        }

        }
        if (selected != null) {
            Spacer(Modifier.height(12.dp))
            GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            BasicText(
                                selected.title,
                                style = TextStyle(
                                    color = TextMain,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            )
                            BasicText(
                                selected.summary,
                                style = TextStyle(
                                    color = TextMuted,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            )
                        }
                        StatusChip("DEMO", active = true, warn = true)
                    }
                    Spacer(Modifier.height(14.dp))
                    ActionButton(
                        text = "启动演示",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onStart(selected) }
                    )
                }
            }
        }
    }
}

@Composable
private fun HLine() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.055f))
    )
}
