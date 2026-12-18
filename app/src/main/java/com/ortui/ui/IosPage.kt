// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import com.ortui.data.AppleFirmware
import com.ortui.data.DeviceTreeStore
import com.ortui.data.DeviceNetwork
import com.ortui.data.GuestNetwork
import com.ortui.data.GuestProxy
import com.ortui.data.IosNetwork
import com.ortui.data.IpadFirmware
import com.ortui.data.IntegrityCheck
import com.ortui.data.StorageGuard
import dev.idroid.panel.IosBridge
import dev.idroid.panel.MainActivity
import java.io.File

/**
 * iDroid is inside the same APK. This page only owns platform gating and the
 * entry point; firmware preparation still belongs to iDroid's own setup.
 */
@Composable
fun IosPage(onOpenConsole: () -> Unit = {}) {
    val context = LocalContext.current
    val firmware = IosBridge.firmwareInstalled(context)
    val missing = IosBridge.missingCpuFeatures()
    var platformIndex by rememberSaveable { mutableIntStateOf(0) }
    var notice by rememberSaveable { mutableStateOf("") }
    var storage by remember { mutableStateOf<StorageGuard.Report?>(null) }
    var reclaim by remember { mutableStateOf<StorageGuard.Reclaim?>(null) }
    var integrity by remember { mutableStateOf<IntegrityCheck.Report?>(null) }
    LaunchedEffect(Unit) {
        Thread {
            val report = StorageGuard.report(context)
            val plan = StorageGuard.reclaimable(context, IosBridge.firmwareInstalled(context))
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                storage = report
                reclaim = plan
            }
        }.start()
    }
    var gpu by remember { mutableStateOf(IosBridge.gpuEnabled(context)) }
    // What the kernel is being asked for now; the page writes it back on the next boot.
    val gpuHz = remember { IosBridge.refreshHz(context) }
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
                .background(InkRaised)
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
                            style = TextStyle(color = TextMain, fontSize = 19.sp, lineHeight = 26.2.sp, fontWeight = FontWeight.SemiBold)
                        )
                        BasicText(
                            target.engine,
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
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
                        style = TextStyle(color = androidx.compose.ui.graphics.Color(0xFFFFB86B), fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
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

        var firmwareRefresh by remember { mutableStateOf(0) }
        val installedAppleFirmware = remember(firmwareRefresh) {
            AppleFirmware.detect(java.io.File(context.filesDir, "firmware-apple"))
        }
        val ipadInstalled = remember(firmwareRefresh) { IpadFirmware.installed(context) }
        val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            notice = "正在复制固件成员…（几 GB，请保持前台）"
            Thread {
                val message = AppleFirmware.installFromDirectory(context, uri)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    notice = message
                    firmwareRefresh++
                }
            }.start()
        }

        Spacer(Modifier.height(12.dp))
        ActionButton(
            text = when {
                platform == ApplePlatform.IOS && !firmware -> "打开 iDroid 向导"
                platform == ApplePlatform.IOS -> "进入 iOS"
                else -> "选择已解包的 iPadOS 固件目录"
            },
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                when (platform) {
                    ApplePlatform.IOS -> context.startActivity(Intent(context, MainActivity::class.java))
                    ApplePlatform.IPADOS -> pickFolder.launch(null)
                }
            }
        )
        if (platform == ApplePlatform.IOS) {
            // The tree, not the live index: iPhone 14 is the only board the kernel carries,
            // so the list shows that one machine. Folded by default — the page is about the
            // platform, the catalogue is one tap away.
            var phones by remember { mutableStateOf<List<IpadFirmware.Model>>(emptyList()) }
            var phoneLine by remember { mutableStateOf("") }
            var phoneBusy by remember { mutableStateOf(false) }
            var phonesOpen by rememberSaveable { mutableStateOf(false) }
            val phoneHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
            LaunchedEffect(Unit) {
                if (phones.isEmpty()) {
                    Thread {
                        val (list, error) = IpadFirmware.treeModels(context, "iPhone")
                        phoneHandler.post {
                            phones = list
                            phoneLine = error ?: ""
                        }
                    }.start()
                }
            }
            Spacer(Modifier.height(10.dp))
            CollapsibleLabel(
                text = "iPhone 机型",
                count = phones.size,
                trailing = "设备树",
                expanded = phonesOpen,
                onToggle = { phonesOpen = !phonesOpen }
            )
            if (phonesOpen) {
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column {
                        phones.forEach { model ->
                            val supported = model.identifier == "iPhone14,7"
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !phoneBusy) {
                                        phoneBusy = true
                                        phoneLine = "查询 ${model.identifier} 的最新版本…"
                                        Thread {
                                            val (list, error) = IpadFirmware.releases(model, limit = 1)
                                            phoneHandler.post {
                                                phoneBusy = false
                                                phoneLine = error ?: list.firstOrNull()?.let {
                                                    "${model.identifier} · iOS ${it.version} (${it.build})"
                                                } ?: "没有可用的固件"
                                            }
                                        }.start()
                                    }
                                    .padding(vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                BasicText(
                                    model.display,
                                    style = TextStyle(
                                        color = if (supported) Jade else TextMain,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace
                                    ),
                                    modifier = Modifier.weight(1f)
                                )
                                BasicText(
                                    if (supported) "已适配" else "需设备树",
                                    style = TextStyle(
                                        color = if (supported) Jade else TextMuted,
                                        fontSize = 9.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                )
                            }
                        }
                        if (phoneLine.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            BasicText(
                                phoneLine,
                                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.sp)
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        BasicText(
                            "机型表只列设备树里的板子，目前就是这一台。点一行查 Apple 最新的 iOS 版本。",
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 14.sp)
                        )
                    }
                }
            }
        }
        if (platform == ApplePlatform.IPADOS) {
            Spacer(Modifier.height(8.dp))
            BasicText(
                if (installedAppleFirmware.installable)
                    "已就绪：${installedAppleFirmware.system} · 板号 ${installedAppleFirmware.board.ifBlank { "未知" }}"
                else if (ipadInstalled)
                    "固件已下载到 ${IpadFirmware.dir(context).path} · 已交给 fwprep"
                else
                    "尚未导入 iPadOS 固件：可从 Apple 直接拉取，或选择一个已解包的目录",
                style = TextStyle(color = if (installedAppleFirmware.installable) Jade else TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
            )
            var models by remember { mutableStateOf<List<IpadFirmware.Model>>(emptyList()) }
            var chosen by remember { mutableStateOf<IpadFirmware.Model?>(null) }
            var releases by remember { mutableStateOf<List<IpadFirmware.Release>>(emptyList()) }
            var busy by remember { mutableStateOf(false) }
            var line by remember { mutableStateOf("") }
            var modelsOpen by rememberSaveable { mutableStateOf(false) }
            val handler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
            LaunchedEffect(Unit) {
                if (models.isEmpty()) {
                    Thread {
                        val (list, error) = IpadFirmware.treeModels(context, "iPad")
                        handler.post {
                            models = list
                            chosen = chosen ?: list.firstOrNull()
                            if (error != null) line = error
                        }
                    }.start()
                }
            }
            Spacer(Modifier.height(10.dp))
            CollapsibleLabel(
                text = "iPadOS 机型",
                count = models.size,
                trailing = chosen?.identifier ?: "设备树",
                expanded = modelsOpen,
                onToggle = { modelsOpen = !modelsOpen }
            )
            if (modelsOpen) {
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                        models.forEach { model ->
                            val active = model == chosen
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (active) Jade.copy(alpha = 0.12f) else androidx.compose.ui.graphics.Color.Transparent)
                                    .clickable { chosen = model }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                BasicText(
                                    model.display,
                                    style = TextStyle(
                                        color = if (active) Jade else TextMain,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            ActionButton(
                text = when {
                    busy -> line.ifBlank { "准备中…" }
                    chosen == null -> "读取机型列表…"
                    else -> "从 Apple 拉取最新 iPadOS"
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && chosen != null,
                onClick = {
                    val model = chosen ?: return@ActionButton
                    if (busy) return@ActionButton
                    busy = true
                    line = "查询 ${model.identifier} 的最新版本…"
                    Thread {
                        val (list, error) = IpadFirmware.releases(model)
                        if (error != null) {
                            handler.post {
                                busy = false
                                line = error
                            }
                            return@Thread
                        }
                        handler.post { releases = list }
                        val release = list.firstOrNull()
                        if (release == null) {
                            handler.post { busy = false; line = "没有可用的固件" }
                            return@Thread
                        }
                        val failure = IpadFirmware.download(
                            release = release,
                            into = IpadFirmware.dir(context),
                            onProgress = { label, percent -> handler.post { line = "$label $percent%" } }
                        )
                        if (failure.isNotEmpty()) {
                            handler.post { busy = false; line = failure }
                        } else {
                            handler.post { line = "下载完成，正在安装…" }
                            val installed = AppleFirmware.installDownloaded(context, IpadFirmware.dir(context))
                            // The status line above the list reads remembered state: without this
                            // the page kept saying "尚未导入固件" after a successful install.
                            handler.post { busy = false; line = installed; firmwareRefresh++ }
                        }
                    }.start()
                }
            )
            releases.take(1).forEach { release ->
                Spacer(Modifier.height(6.dp))
                BasicText(
                    release.display + " · " + printfGb(release.size),
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                )
            }
            if (line.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                BasicText(
                    line,
                    style = TextStyle(color = if (line.startsWith("固件已安装") || line.contains("已就绪")) Jade else TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
            }

            // The device tree is the one member that decides whether the kernel can be handed
            // this board. It is a few hundred KB inside an 8 GB zip, so it is fetched alone.
            val board = chosen?.board.orEmpty()
            var treeBusy by remember { mutableStateOf(false) }
            var treeLine by remember { mutableStateOf("") }
            val treeState = remember(firmwareRefresh, board) {
                if (board.isBlank()) "未选择机型" else DeviceTreeStore.summary(context, board)
            }
            Spacer(Modifier.height(10.dp))
            MetaRow(
                "设备树",
                if (treeLine.isNotBlank()) treeLine else treeState,
                if (board.isNotBlank() && DeviceTreeStore.installed(context, board)) Jade else TextMuted
            )
            Spacer(Modifier.height(6.dp))
            ActionButton(
                text = if (treeBusy) "下载设备树…" else "只下载 ${if (board.isBlank()) "设备树" else "DeviceTree.${board.lowercase()}.im4p"}",
                modifier = Modifier.fillMaxWidth(),
                primary = false,
                enabled = !treeBusy && board.isNotBlank(),
                onClick = {
                    val model = chosen ?: return@ActionButton
                    if (treeBusy) return@ActionButton
                    treeBusy = true
                    treeLine = "查询 ${model.identifier} 的最新版本…"
                    Thread {
                        val (list, error) = IpadFirmware.releases(model, limit = 1)
                        val release = list.firstOrNull()
                        if (error != null || release == null) {
                            handler.post { treeBusy = false; treeLine = error ?: "没有可用的固件" }
                            return@Thread
                        }
                        val dir = IpadFirmware.dir(context)
                        val tree = IpadFirmware.downloadDeviceTree(release, dir) { label, percent ->
                            handler.post { treeLine = "$label $percent%" }
                        }
                        if (!tree.ok) {
                            handler.post { treeBusy = false; treeLine = tree.error }
                            return@Thread
                        }
                        // Apple 对 M 系列 iPad 用 SoC 命名（DeviceTree.apple.m5.im4p），
                        // 对 A 系列用板号；这里按真实下载到的文件改名，不再自己拼文件名。
                        val real = tree.file ?: DeviceTreeStore.findAny(context)
                        val adopt = if (real != null) DeviceTreeStore.adopt(context, model.board, real)
                        else "下载目录里没有 DeviceTree.*.im4p"
                        val canonical = DeviceTreeStore.fileName(model.board)
                        val exported = if (adopt.isEmpty()) {
                            real?.let { com.ortui.data.PublicDownloads.export(context, it) }
                        } else null
                        handler.post {
                            treeBusy = false
                            treeLine = if (adopt.isEmpty()) {
                                buildString {
                                    append("已安装 $canonical（来自 ${real?.name ?: tree.memberName}）")
                                    if (exported != null) append("，另存 $exported")
                                }
                            } else {
                                adopt
                            }
                            firmwareRefresh++
                        }
                    }.start()
                }
            )
            Spacer(Modifier.height(6.dp))
            BasicText(
                "设备树是 Apple 在自己固件里签名的二进制，本应用不能内置：点上面的按钮只从固件里取 DeviceTree.*.im4p 这一块（几百 KB），" +
                    "校验 IM4P 头后放到固件目录旁边。板号不对时内核会拒绝引导，所以文件名必须与机型一致。",
                style = TextStyle(color = TextMuted.copy(alpha = 0.74f), fontSize = 9.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace)
            )
        }

        SectionLabel("能力")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                MetaRow("运行方式", "iDroid · 原生 arm64")
                MetaRow("图形", "CPU / Vulkan GPU")
                MetaRow("音频", "AudioLink")
                MetaRow("输入", "触摸 / 按键")
                MetaRow("网络", "绑定宿主 Wi‑Fi / 移动数据，DNS 写入 guest", Jade)
                MetaRow("ADB", "hostfwd 127.0.0.1:5555 → guest 5555", Jade)
                // Darwin 侧蓝牙走 HCI、NFC 走 NCI，两者都不是 socket；QEMU 也没有对应的虚拟控制器，
                // 所以这里不是"没做"，是这个引擎里没有对象可接。写清楚，别让人白等。
                // 这两项不是"没做"：Darwin 的蓝牙走 HCI、NFC 走 NCI，都不是 socket；
                // 引擎里没有可挂接的虚拟控制器，宿主 Android 也不给裸句柄。宿主的对应开关在「设备」页。
                MetaRow("蓝牙 / NFC", "宿主侧操作；guest 内无虚拟控制器", TextMuted)
                MetaRow("无线热点", "共享宿主网络：guest 走宿主的 Wi‑Fi / 移动数据", Jade)
            }
        }

        SectionLabel("显示修复")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                var imagesFull by remember { mutableStateOf(IosBridge.imagesFullEnabled(context)) }
                MetaRow("渲染", if (gpu) "GPU / Vulkan" else "CPU / 兼容", if (gpu) Jade else TextMuted)
                MetaRow("图像解码", if (imagesFull) "完整（Assets.car 图标）" else "兼容（图标可能占位）", if (imagesFull) Jade else TextMuted)
                Spacer(Modifier.height(10.dp))
                ActionButton(
                    text = if (imagesFull) "切到图像兼容模式" else "开启完整图像解码",
                    modifier = Modifier.fillMaxWidth(),
                    primary = false,
                    onClick = {
                        imagesFull = !imagesFull
                        IosBridge.setImagesFull(context, imagesFull)
                        Toast.makeText(
                            context,
                            if (imagesFull) "已开启完整解码，重启 iOS 生效" else "已切兼容模式，重启 iOS 生效",
                            Toast.LENGTH_SHORT
                        ).show()
                        IosBridge.restart(context)
                    }
                )
                Spacer(Modifier.height(10.dp))
                ActionButton(
                    text = if (gpu) "切到 CPU 兼容渲染" else "切回 GPU 渲染",
                    modifier = Modifier.fillMaxWidth(),
                    primary = false,
                    onClick = {
                        gpu = !gpu
                        IosBridge.setGpuEnabled(context, gpu)
                        Toast.makeText(context, if (gpu) "已切回 GPU，正在重启 iOS" else "已切到 CPU，正在重启 iOS", Toast.LENGTH_SHORT).show()
                        IosBridge.restart(context)
                    }
                )
                Spacer(Modifier.height(8.dp))
                ActionButton(
                    text = "重建图标缓存并重启",
                    modifier = Modifier.fillMaxWidth(),
                    primary = false,
                    onClick = {
                        notice = IosBridge.iconRepairReport(context)
                        Toast.makeText(context, "已清理快照缓存，正在重启重建图标", Toast.LENGTH_SHORT).show()
                        IosBridge.restart(context)
                    }
                )
                Spacer(Modifier.height(8.dp))
                BasicText(
                    "灰色圆角方块是 SpringBoard 的占位图：iOS 26 的图标是 Assets.car 里的压缩图像，解码被关掉时一个也画不出来，文字却正常。默认已开启完整解码；个别机型若因此闪退，再切兼容模式。重建缓存会清掉 IconsCache、IconServices、SplashBoard 与 Widget 快照，重启后由 SpringBoard 重新生成。",
                    style = TextStyle(color = TextMuted.copy(alpha = 0.74f), fontSize = 9.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace)
                )
            }
        }

        // iOS cannot bring up its own interface here: iDroid's kernel has no --net, the guest
        // shares the app's network namespace, so what was missing is the resolver, not a NIC.
        val hostNet = remember { GuestNetwork.host(context) }
        SectionLabel("网络", if (hostNet.connected) hostNet.kind else "离线")
        GlassPanel(
            Modifier.fillMaxWidth(),
            accent = if (hostNet.connected) Jade else Color(0xFFFFB86B)
        ) {
            Column {
                MetaRow("宿主网络", hostNet.summary, if (hostNet.connected) TextMain else Color(0xFFFFB86B))
                if (!hostNet.gateway.isNullOrBlank()) MetaRow("网关", hostNet.gateway, TextMuted)
                // 真实网卡：宿主每一个可用接口都能让 guest 走，选中即绑定本进程。
                val links = remember(firmwareRefresh) {
                    runCatching { DeviceNetwork.links(context) }.getOrDefault(emptyList())
                }
                val boundLink = remember(firmwareRefresh) {
                    runCatching { DeviceNetwork.bound(context) }.getOrNull()
                }
                links.take(3).forEach { link ->
                    val active = boundLink?.iface == link.iface && link.iface.isNotEmpty()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (active) Jade.copy(alpha = 0.10f) else Color.Transparent)
                            .clickable {
                                notice = DeviceNetwork.bind(context, link)
                                firmwareRefresh++
                            }
                            .padding(vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicText(
                            link.summary,
                            style = TextStyle(
                                color = if (active) Jade else TextMain,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        BasicText(
                            if (active) "正在用" else "切到这条",
                            style = TextStyle(color = if (active) Jade else TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                }
                if (boundLink != null) {
                    Spacer(Modifier.height(4.dp))
                    ActionButton(
                        text = "回到系统默认网络",
                        modifier = Modifier.fillMaxWidth(),
                        primary = false,
                        onClick = {
                            notice = DeviceNetwork.unbind(context)
                            firmwareRefresh++
                        }
                    )
                }
                val resolver = remember(firmwareRefresh) { GuestNetwork.current(IosBridge.home(context)) }
                MetaRow(
                    "iOS 解析",
                    resolver?.let { "nameserver $it" } ?: "未写入",
                    if (!resolver.isNullOrBlank()) Jade else TextMuted
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = "写入宿主 DNS",
                        modifier = Modifier.weight(1f),
                        enabled = hostNet.connected,
                        onClick = {
                            Thread {
                                val message = GuestNetwork.apply(context, IosBridge.home(context))
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    notice = message
                                    firmwareRefresh++
                                }
                            }.start()
                        }
                    )
                    ActionButton(
                        text = "写入公共 DNS",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        onClick = {
                            Thread {
                                val message = GuestNetwork.applyPublic(IosBridge.home(context))
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    notice = message
                                    firmwareRefresh++
                                }
                            }.start()
                        }
                    )
                }
                Spacer(Modifier.height(10.dp))
                val nic = remember(firmwareRefresh) { IosNetwork.status(context, IosBridge.home(context)) }
                MetaRow(
                    "设备网卡",
                    if (GuestProxy.running()) "$nic · 代理 :${GuestProxy.port}" else nic,
                    if (GuestProxy.running()) Jade else Color(0xFFFFB86B)
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = "接入共享网卡",
                        modifier = Modifier.weight(1f),
                        onClick = {
                            Thread {
                                val port = GuestProxy.start()
                                val message = IosNetwork.applyProxy(context, IosBridge.home(context), port)
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    notice = if (port <= 0) "代理端口没能打开" else message
                                    firmwareRefresh++
                                }
                            }.start()
                        }
                    )
                    ActionButton(
                        text = "撤销网卡",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        onClick = {
                            val message = IosNetwork.revert(IosBridge.home(context))
                            GuestProxy.stop()
                            notice = message
                            firmwareRefresh++
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
                BasicText(
                    "iDroid 内核没有 --net 参数：iOS 与宿主共用同一个网络命名空间，能连通、只是解析不到域名。" +
                        "这里把宿主的 DNS 写进 iOS 的 resolv.conf 与 hosts，启动时也会再写一次；" +
                        "运营商私有 DNS 在 guest 里不可达时改用公共 DNS。" +
                        "「接入共享网卡」会在 SystemConfiguration 里注册一个以太网服务，代理指向本机回环，" +
                        "iOS 因此有可用的网络服务；Wi-Fi 开关仍是 configd 的视图——没有真实接口就不可能点亮它。",
                    style = TextStyle(color = TextMuted.copy(alpha = 0.74f), fontSize = 9.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace)
                )
            }
        }

        SectionLabel("刷新率", "$gpuHz Hz")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                var hz by remember { mutableStateOf(gpuHz) }
                MetaRow(
                    "iOS 绘制",
                    "$hz Hz · " + if (gpu) "GPU 路径" else "CPU 路径",
                    if (hz >= 60) Jade else Color(0xFFFFB86B)
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(30, 60, 90, 120).forEach { option ->
                        val active = option == hz
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) Jade.copy(alpha = 0.16f) else Color.Transparent)
                                .border(
                                    1.dp,
                                    if (active) Jade.copy(alpha = 0.5f) else TextMuted.copy(alpha = 0.22f),
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable {
                                    hz = option
                                    IosBridge.setRefreshHz(context, option)
                                    Toast.makeText(context, "已记录 $option Hz，下次进入 iOS 生效", Toast.LENGTH_SHORT).show()
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            BasicText(
                                "$option",
                                style = TextStyle(
                                    color = if (active) Jade else TextMuted,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                BasicText(
                    "卡顿不是只由帧率决定的，但 30 Hz 一定是：CPU 路径默认 30（每帧要拷 12 MB，60 Hz 约 700 MB/s），" +
                        "GPU 路径默认 60。显示模式本身不会低于 60，避免整块屏幕跟着变成 30 Hz 发涩。",
                    style = TextStyle(color = TextMuted.copy(alpha = 0.74f), fontSize = 9.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace)
                )
            }
        }

        val report = storage
        SectionLabel("存储", report?.let { StorageGuard.gb(it.used) } ?: "")
        GlassPanel(Modifier.fillMaxWidth(), accent = if (report != null && report.used > report.budget) Color(0xFFFFB86B) else Jade) {
            Column {
                if (report == null) {
                    BasicText(
                        "正在统计各目录占用…",
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 15.2.sp, fontFamily = FontFamily.Monospace)
                    )
                } else {
                    MetaRow("总计", report.human, if (report.used > report.budget) Color(0xFFFFB86B) else TextMain)
                    report.entries.take(6).forEach { e ->
                        MetaRow(e.path, StorageGuard.gb(e.bytes), if (e.bytes > 8L * 1024 * 1024 * 1024) Color(0xFFFFB86B) else TextMuted)
                    }
                    reclaim?.let { plan ->
                        if (plan.anything) {
                            Spacer(Modifier.height(8.dp))
                            MetaRow("可回收", StorageGuard.gb(plan.total), Color(0xFF7DD3FC))
                            BasicText(
                                plan.summary(),
                                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    ActionButton(
                        text = "清理临时与旧根目录",
                        modifier = Modifier.fillMaxWidth(),
                        primary = false,
                        onClick = {
                            Thread {
                                val freed = StorageGuard.sweep(context, installedRoot = IosBridge.firmwareInstalled(context))
                                val fresh = StorageGuard.report(context)
                                val plan = StorageGuard.reclaimable(context, IosBridge.firmwareInstalled(context))
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    storage = fresh
                                    reclaim = plan
                                    notice = if (freed.isEmpty()) "没有可清理的临时文件" else "已清理：" + freed.joinToString("、")
                                }
                            }.start()
                        }
                    )
                    Spacer(Modifier.height(8.dp))
                    ActionButton(
                        text = reclaim?.let { "回收 " + StorageGuard.gb(it.total) + "（固件包与暂存）" } ?: "回收固件包与暂存",
                        modifier = Modifier.fillMaxWidth(),
                        primary = false,
                        enabled = reclaim?.anything == true,
                        onClick = {
                            Thread {
                                val removed = StorageGuard.reclaim(context, IosBridge.firmwareInstalled(context))
                                val fresh = StorageGuard.report(context)
                                val plan = StorageGuard.reclaimable(context, IosBridge.firmwareInstalled(context))
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    storage = fresh
                                    reclaim = plan
                                    notice = if (removed.isEmpty()) "没有可回收的空间" else "已回收：" + removed.joinToString("、")
                                }
                            }.start()
                        }
                    )
                }
            }
        }

        SectionLabel("完整性", integrity?.let { if (it.ok) "通过" else "异常" } ?: "")
        GlassPanel(Modifier.fillMaxWidth(), accent = if (integrity?.ok == false) Color(0xFFFFB86B) else Jade) {
            Column {
                integrity?.items?.forEach { item ->
                    MetaRow(item.label, if (item.ok) "通过" else "未通过", if (item.ok) TextMuted else Color(0xFFFFB86B))
                    BasicText(
                        item.detail,
                        style = TextStyle(color = TextMuted.copy(alpha = 0.8f), fontSize = 9.sp, lineHeight = 13.sp, fontFamily = FontFamily.Monospace)
                    )
                }
                Spacer(Modifier.height(10.dp))
                ActionButton(
                    text = "运行完整性自检",
                    modifier = Modifier.fillMaxWidth(),
                    primary = false,
                    onClick = {
                        Thread {
                            val result = IntegrityCheck.run(context)
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                integrity = result
                                notice = "完整性自检：" + result.line()
                            }
                        }.start()
                    }
                )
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

private fun printfGb(bytes: Long): String =
    if (bytes <= 0) "" else String.format(java.util.Locale.US, "%.1f GB", bytes / 1073741824.0)
