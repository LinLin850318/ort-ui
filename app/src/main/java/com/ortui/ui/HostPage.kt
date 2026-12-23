// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.host.HostBridge
import kotlinx.coroutines.delay

/**
 * 宿主页：客机里的系统能看到这台手机的什么，怎么拿到。
 *
 * 手机上跑 PC，最大的价值不是"能启动"，而是那个 PC 能读电量、读位置、读传感器、
 * 剪贴板互通、直接把文件丢进来。这些都走本地 HTTP，客机里一条 curl 就能用。
 */
@Composable
fun HostPage(app: OrtApp) {
    val context = LocalContext.current
    val bridge = app.bridge
    var status by remember { mutableStateOf(bridge.status) }
    var files by remember { mutableStateOf<List<String>>(emptyList()) }
    var toast by remember { mutableStateOf<String?>(null) }
    var perms by remember { mutableStateOf(permissionSummary(context)) }
    var virtual by remember { mutableStateOf(bridge.virtualDevices) }

    LaunchedEffect(Unit) {
        while (true) {
            status = bridge.status
            files = runCatching {
                (bridge.root.listFiles()?.flatMap { d ->
                    d.listFiles()?.map { "${d.name}/${it.name}  ${it.length() / 1024}KB" } ?: emptyList()
                } ?: emptyList()).sorted().take(12)
            }.getOrDefault(emptyList())
            perms = permissionSummary(context)
            virtual = bridge.virtualDevices
            delay(1000)
        }
    }

    val requestPerms = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms = permissionSummary(context) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        SectionLabel("宿主桥", if (status.running) "ONLINE" else "OFFLINE")
        GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        if (status.running) "已开放" else "未启动",
                        style = TextStyle(color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    )
                    Spacer(Modifier.weight(1f))
                    StatusChip(
                        text = if (status.running) ":${status.port}" else "关闭",
                        active = status.running,
                        warn = !status.running
                    )
                }
                Spacer(Modifier.height(4.dp))
                BasicText(
                    "只监听 127.0.0.1。客机与 App 共用网络栈，直接 curl 本机即可；每条请求都要带 token。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
                Spacer(Modifier.height(10.dp))
                CopyRow("客机地址", status.guestUrl.ifBlank { "启动后生成" }, status.guestUrl.isNotBlank()) {
                    copy(context, status.guestUrl); toast = "地址已复制"
                }
                CopyRow("Token", status.token.ifBlank { "——" }, status.token.isNotBlank()) {
                    copy(context, status.token); toast = "Token 已复制"
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        if (status.running) "重启桥" else "启动桥",
                        Modifier.weight(1f),
                        primary = !status.running,
                        onClick = {
                            status = runCatching { bridge.start(HostBridge.PORT) }.getOrElse { bridge.status }
                            toast = "宿主桥已启动"
                        }
                    )
                    ActionButton("停止", Modifier.weight(1f), primary = false, enabled = status.running) {
                        bridge.stop()
                        status = bridge.status
                        toast = "已停止"
                    }
                }
                toast?.let {
                    Spacer(Modifier.height(6.dp))
                    BasicText(it, style = TextStyle(color = Jade, fontSize = 11.sp))
                }
            }
        }

        SectionLabel("设备权限", "GRANT")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "少了哪个权限，对应接口就只返回原因，不会崩。建议至少给定位和通知，客机能直接读位置、能往手机发通知。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
                Spacer(Modifier.height(8.dp))
                MetaRow("已授权", perms.first.joinToString(" ").ifBlank { "无" })
                MetaRow("缺失", perms.second.joinToString(" ").ifBlank { "无" })
                Spacer(Modifier.height(10.dp))
                ActionButton("一键申请", Modifier.fillMaxWidth(), primary = false) {
                    requestPerms.launch(wantedPermissions())
                }
            }
        }

        SectionLabel("设备映射", if (virtual) "VIRTUAL" else "REAL")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "客机读到的电量、定位、传感器、网络，是这台手机的真实状态，还是一套可重复的假数据。装机和测试时用虚拟，日常用真实。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallChip("宿主真实", !virtual, Modifier.weight(1f)) {
                        bridge.virtualDevices = false; virtual = false
                    }
                    SmallChip("虚拟数据", virtual, Modifier.weight(1f)) {
                        bridge.virtualDevices = true; virtual = true
                    }
                }
                Spacer(Modifier.height(8.dp))
                TerminalLine("POST /v1/mapping?mode=virtual")
            }
        }

        SectionLabel("运行时能力", "CAP")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                MetaRow("执行", "PRoot + 本机 arm64，无指令翻译")
                MetaRow("隔离", "文件系统视图隔离，进程与网络与 App 共用")
                MetaRow("可写层", "rootfs 目录直接可写，改完即生效")
                MetaRow("挂载", "/dev /proc /sys 与宿主共享，另加 /mnt/share 共享目录")
            }
        }

        SectionLabel("能调什么", "API")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                listOf(
                    "/v1/host" to "厂商、型号、Android、ABI、核数、屏幕、内存、存储",
                    "/v1/battery" to "电量、充电状态、温度、电压、健康",
                    "/v1/network" to "WiFi/蜂窝/以太/VPN、是否计费、IP",
                    "/v1/sensors" to "加速度、陀螺、磁力、光感、距离、计步、气压、重力",
                    "/v1/location" to "最近一次 GPS / 网络定位（需授权）",
                    "/v1/permissions" to "哪些权限给了、哪些没给",
                    "/v1/clipboard" to "GET 读剪贴板，POST 写入（双向互通）",
                    "/v1/notify" to "往手机通知栏推一条（POST）",
                    "/v1/mapping" to "切换设备映射：real 真实 / virtual 虚拟",
                    "/v1/files" to "列 bridge/inbox 与 outbox",
                    "/v1/file" to "GET 下载、PUT 上传，客机与手机直接传文件",
                    "/v1/apps" to "手机上装了哪些应用（名称 + 包名）",
                    "/v1/wifi" to "Wi‑Fi 名字、信号、链路速率（SSID 需定位授权）",
                    "/v1/volume" to "GET 读媒体音量，POST 设（0-100）",
                    "/v1/open" to "用手机浏览器打开一个网址",
                    "/v1/toast" to "在手机上弹一条提示",
                    "/v1/vibrate" to "让手机震一下（毫秒）"
                ).forEach { (path, desc) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        BasicText(
                            path,
                            Modifier.width(96.dp),
                            style = TextStyle(color = Jade, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        )
                        BasicText(
                            desc,
                            style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        SectionLabel("客机里这样用", "CURL")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                val base = status.guestUrl.ifBlank { "http://127.0.0.1:7801" }
                val token = status.token.ifBlank { "<token>" }
                TerminalLine("$ yg battery        # 客机里直接敲")
                TerminalLine("$ yg clip 你好      # 写进手机剪贴板")
                TerminalLine("$ curl '$base/v1/host?token=$token'")
                TerminalLine("$ curl '$base/v1/battery?token=$token'")
                TerminalLine("$ curl -X POST -d 'text=hi' \\")
                TerminalLine("    '$base/v1/clipboard?token=$token'")
                TerminalLine("$ curl -T ./a.txt \\")
                TerminalLine("    '$base/v1/file?path=inbox/a.txt&token=$token'")
                Spacer(Modifier.height(8.dp))
                BasicText(
                    "客机里没有 curl 就先 apk add curl（Alpine）或 apt install curl（Debian/Ubuntu）。",
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.sp)
                )
                Spacer(Modifier.height(8.dp))
                ActionButton("复制全部命令", Modifier.fillMaxWidth(), primary = false) {
                    copy(
                        context,
                        "curl '$base/v1/host?token=$token'\ncurl '$base/v1/battery?token=$token'"
                    )
                    toast = "已复制"
                }
            }
        }

        SectionLabel("共享目录", "BIND")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                BasicText(
                    "rootfs 启动时用 -b 把手机的共享目录绑进客机，不需要 9p、不需要驱动，路径直接可读写：",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                )
                Spacer(Modifier.height(6.dp))
                TerminalLine("ls /mnt/share")
                TerminalLine("cp /mnt/share/a.txt /root/")
                Spacer(Modifier.height(6.dp))
                BasicText(
                    "共享目录在 App 私有目录 files/share，从系统文件管理看不到，用 /v1/file 或这一页的收发箱进出。",
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.sp)
                )
            }
        }

        if (files.isNotEmpty()) {
            SectionLabel("收件箱", "${files.size} FILES")
            GlassPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    files.forEach { line ->
                        BasicText(
                            line,
                            style = TextStyle(color = TextMain, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        )
                        Spacer(Modifier.height(3.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun CopyRow(label: String, value: String, enabled: Boolean, onCopy: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText(label, Modifier.width(64.dp), style = TextStyle(color = TextMuted, fontSize = 11.sp))
        BasicText(
            value,
            Modifier.weight(1f),
            style = TextStyle(color = TextMain, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (enabled) {
            Spacer(Modifier.width(8.dp))
            ActionButton("复制", Modifier.height(30.dp), primary = false, onClick = onCopy)
        }
    }
}

private fun copy(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("youguest", text))
}

private fun wantedPermissions(): Array<String> = buildList {
    add(Manifest.permission.ACCESS_FINE_LOCATION)
    add(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
}.toTypedArray()

private fun permissionSummary(context: Context): Pair<List<String>, List<String>> {
    val names = mapOf(
        Manifest.permission.ACCESS_FINE_LOCATION to "定位",
        Manifest.permission.ACCESS_COARSE_LOCATION to "粗定位",
        Manifest.permission.POST_NOTIFICATIONS to "通知"
    )
    val granted = mutableListOf<String>()
    val missing = mutableListOf<String>()
    names.forEach { (perm, label) ->
        if (context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) granted += label else missing += label
    }
    return granted to missing
}


@Composable
private fun SmallChip(text: String, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Jade.copy(alpha = 0.16f) else InkRaised)
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text,
            style = TextStyle(
                color = if (active) Jade else TextMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}
