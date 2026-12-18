// SPDX-License-Identifier: AGPL-3.0-or-later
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
import com.ortui.hal.AccessMode
import com.ortui.hal.DevicePolicy
import com.ortui.hal.GuestDevice
import com.ortui.vm.FullSystemEngine
import com.ortui.vm.RootState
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
    onThemeMode: (Int) -> Unit = {},
    root: RootState = RootState(rooted = false),
    policy: DevicePolicy = DevicePolicy(),
    onPolicy: (GuestDevice, AccessMode) -> Unit = { _, _ -> },
    onLaunchVenusDemo: () -> Unit = {},
    onLaunchContainerDemo: () -> Unit = {}
) {
    val qemuReport by QemuSelfCheck.report.collectAsState()
    val localContext = androidx.compose.ui.platform.LocalContext.current
    val avfState = remember { com.ortui.vm.AvfProbe.inspect(localContext) }
    val andBoxState = remember {
        runCatching { com.ortui.vm.AndBox.selfTest(localContext) }.getOrDefault("未就绪")
    }
    // 真起一遍 guest init（6 秒观察窗）。放在后台线程，别卡住首帧。
    val boxInitState = remember { androidx.compose.runtime.mutableStateOf("检测中…") }
    val halState = remember { androidx.compose.runtime.mutableStateOf("检测中…") }
    val procState = remember { androidx.compose.runtime.mutableStateOf("未测") }
    var procBusy by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        boxInitState.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.ortui.vm.AndBox.initBox(localContext, 6) }.getOrDefault("init 未就绪")
        }
        halState.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.ortui.vm.AndBox.halStubs(localContext) }.getOrDefault("HAL 桩未就绪")
        }
    }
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
                MetaRow("虚拟化", if (caps.kvmAvailable) "KVM / 硬件" else "TCG / 软件（无 /dev/kvm）")
                HLine()
                MetaRow(
                    "AVF / pKVM",
                    avfState.status,
                    if (avfState.available) Jade else TextMuted
                )
                HLine()
                // 容器是默认路线，QEMU 只是兜底：这里不再用 READY 抢视线。
                MetaRow(
                    "QEMU（兜底）",
                    if (qemuReport?.ok == true || (qemuReport == null && caps.engineReady)) "可用" else "不可用",
                    if (qemuReport?.ok == true || (qemuReport == null && caps.engineReady)) TextMuted else TextMuted
                )
                HLine()
                // 容器路线的现场：盒子里的 /system/bin/hello 能跑，说明路径改写链路成立。
                MetaRow(
                    "路径沙盒",
                    andBoxState,
                    if (andBoxState.contains("OK")) Jade else TextMuted
                )
                HLine()
                // 真起 guest init 的结果：拉到几个系统服务，比"能跑 hello"更接近能用。
                MetaRow(
                    "容器 init",
                    boxInitState.value,
                    if (boxInitState.value.contains("已拉起")) Jade else TextMuted
                )
                HLine()
                // HAL 桩：把 gralloc/audio/camera… 注册成"存在且不报错"的服务。
                MetaRow(
                    "HAL 桩",
                    halState.value,
                    if (halState.value.contains("项")) Jade else TextMuted
                )
                HLine()
                // 一次能挂多少个子进程：容器里 zygote 要拉几十上百个
                MetaRow(
                    "并发进程",
                    procState.value,
                    if (procState.value.contains("128") || procState.value.contains("完成")) Jade else TextMuted
                )
            }
            qemuReport?.let { report ->
                HLine()
                MetaRow("页大小", report.pageSizeSummary)
            }
        }

        SectionLabel("并发与限制", "容器需要同时挂几十到几百个进程")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                BasicText(
                    "容器路线下，客机的 zygote 一次要 fork 出几十上百个 app 进程。"
                            + "部分 ROM 在开发者选项里提供了「后台进程限制 / 子进程限制」，"
                            + "超限的进程会被系统直接 SIGKILL——表现就是服务刚起来就消失。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
                Spacer(Modifier.height(10.dp))
                BasicText(
                    "开启方式：设置 → 系统 → 开发者选项 → 后台进程限制 → 选「无限制」。"
                            + "OPPO/ColorOS 另有「应用管理 → 特殊权限 → 自启动/关联启动」，"
                            + "把本应用设为允许。",
                    style = TextStyle(color = TextMain, fontSize = 12.sp, lineHeight = 17.sp)
                )
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth()) {
                    ActionButton(
                        text = if (procBusy) "测并发…" else "测并发（128）",
                        modifier = Modifier.weight(1f),
                        enabled = !procBusy,
                        onClick = {
                            procBusy = true
                            procState.value = "测并发…"
                            Thread {
                                val r = runCatching {
                                    com.ortui.vm.DemoSystem.forkSelfTest(localContext, 128)
                                }.getOrElse { "并发自检失败 · ${it.message}" }
                                val m = Regex("forked=(\\d+) alive=(\\d+) fail=(\\d+)").find(r)
                                procState.value = if (m != null) {
                                    "完成 ${m.groupValues[1]} 个 / 存活 ${m.groupValues[2]}"
                                } else r.take(60)
                                procBusy = false
                            }.start()
                        }
                    )
                    Spacer(Modifier.width(10.dp))
                    ActionButton(
                        text = "开发者选项",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        onClick = { runCatching { com.ortui.vm.DemoSystem.openDeveloperOptions(localContext) } }
                    )
                }
            }
        }

        SectionLabel("自研引擎", "无需 root")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                BasicText(
                    "MoYun OS · 演示系统",
                    style = TextStyle(color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                )
                Spacer(Modifier.height(4.dp))
                BasicText(
                    "来自 MoYun-OS 仓库的演示系统包：裸机启动、自建 virtio-gpu 队列，每帧提交 CLEAR / SET_MVP / DRAW，引擎实时合成到画面。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp)
                )
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Jade.copy(alpha = 0.16f))
                        .clickable { onLaunchVenusDemo() }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    BasicText(
                        "运行 MoYun OS 演示系统",
                        style = TextStyle(color = Jade, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    )
                }
            }
        }

        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                BasicText(
                    "MoYun OS · 演示系统（容器）",
                    style = TextStyle(color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                )
                Spacer(Modifier.height(4.dp))
                BasicText(
                    "内置 60 MB ext4 系统盘，解包后由宿主内核直接跑客机的静态 aarch64 用户态（moinit/mocomp），出单帧后显示。不需要 root、不需要 KVM、不模拟 CPU。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp)
                )
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Jade.copy(alpha = 0.16f))
                        .clickable { onLaunchContainerDemo() }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    BasicText(
                        "启动容器演示系统",
                        style = TextStyle(color = Jade, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    )
                }
            }
        }

        val plan = FullSystemEngine.plan(root, policy, caps.kvmAvailable)
        SectionLabel("整机引擎", if (plan.ready) "可用" else "需要 root")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                MetaRow("引擎", "${FullSystemEngine.NAME} · 整机设备虚拟化")
                HLine()
                MetaRow("显示", plan.display)
                HLine()
                MetaRow("权限策略", policy.summary())
                HLine()
                MetaRow(
                    "状态",
                    if (plan.ready) "READY" else plan.blockers.first(),
                    if (plan.ready) Jade else TextMuted
                )
                if (!plan.ready) {
                    HLine()
                    BasicText(
                        "整机模式要跑客机自己的内核、init 与 SurfaceFlinger，必须 root 才能开 KVM、绑磁盘。未 root 的机器请用无特权 rootfs 引擎。",
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 15.2.sp)
                    )
                }
            }
        }

        var policyOpen by rememberSaveable { mutableStateOf(false) }
        CollapsibleLabel(
            text = "设备权限",
            count = GuestDevice.entries.size,
            trailing = "真实 / 模拟 / 拒绝",
            expanded = policyOpen,
            onToggle = { policyOpen = !policyOpen }
        )
        if (policyOpen) {
            GlassPanel(Modifier.fillMaxWidth()) {
                Column {
                    GuestDevice.entries.forEachIndexed { index, device ->
                        if (index > 0) HLine()
                        Column(Modifier.padding(vertical = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                BasicText(
                                    device.label,
                                    style = TextStyle(color = TextMain, fontSize = 13.sp, lineHeight = 18.sp),
                                    modifier = Modifier.weight(1f)
                                )
                                BasicText(
                                    when (policy.mode(device)) {
                                        AccessMode.REAL -> "真实"
                                        AccessMode.MOCK -> "模拟"
                                        AccessMode.DENY -> "拒绝"
                                    },
                                    style = TextStyle(
                                        color = if (policy.mode(device) == AccessMode.DENY) TextMuted else Jade,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp
                                    )
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(InkRaised)
                                    .padding(3.dp)
                            ) {
                                AccessMode.entries.forEach { mode ->
                                    val active = policy.mode(device) == mode
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(if (active) Jade.copy(alpha = 0.18f) else androidx.compose.ui.graphics.Color.Transparent)
                                            .clickable { onPolicy(device, mode) }
                                            .padding(vertical = 6.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        BasicText(
                                            when (mode) {
                                                AccessMode.REAL -> "真实"
                                                AccessMode.MOCK -> "模拟"
                                                AccessMode.DENY -> "拒绝"
                                            },
                                            style = TextStyle(
                                                color = if (active) Jade else TextMuted,
                                                fontSize = 11.sp,
                                                lineHeight = 15.sp,
                                                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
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
