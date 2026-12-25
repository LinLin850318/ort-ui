// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui.pages

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.ui.kit.GhostButton
import com.ortui.ui.kit.KeyValue
import com.ortui.ui.kit.Panel
import com.ortui.ui.kit.PrimaryButton
import com.ortui.ui.kit.Screen
import com.ortui.ui.kit.SectionTitle
import com.ortui.ui.kit.SettingRow
import com.ortui.ui.kit.StatusPill
import com.ortui.ui.kit.Tone
import com.ortui.ui.kit.TonalButton
import com.ortui.host.HostBridge

/**
 * 设备页：宿主桥。
 *
 * 客机和 App 共用同一个网络栈，所以客机里 `curl http://127.0.0.1:<port>/v1/battery`
 * 拿到的就是这台手机的电量——不装驱动、不需要 root。这一页负责开桥、发权限、给地址。
 */
@Composable
fun DevicePage(onBack: () -> Unit) {
    val context = LocalContext.current
    var status by remember { mutableStateOf<HostBridge.Status?>(null) }
    var virtual by remember { mutableStateOf(false) }
    var perms by remember { mutableStateOf(permissionSummary(context)) }
    var copied by remember { mutableStateOf<String?>(null) }
    val bridge = (context.applicationContext as com.ortui.OrtApp).bridge

    val requestPerms = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        perms = permissionSummary(context)
        copied = "权限状态已刷新"
    }

    fun copy(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        copied = "$label 已复制"
    }

    Screen {
        item {
            Panel {
                Row {
                    Text(
                        "宿主桥",
                        style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    )
                    Spacer(Modifier.width(8.dp))
                    StatusPill(
                        if (status?.running == true) "已开放" else "未启动",
                        if (status?.running == true) Tone.OK else Tone.NEUTRAL
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "只监听 127.0.0.1，每条请求都要带 token。客机里直接 curl 本机即可。",
                    style = TextStyle(
                        fontSize = 11.5.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
                Spacer(Modifier.height(8.dp))
                KeyValue("客机地址", status?.guestUrl?.ifBlank { "启动后生成" } ?: "启动后生成", mono = true)
                KeyValue("Token", status?.token?.ifBlank { "——" } ?: "——", mono = true)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton(if (status?.running == true) "重启桥" else "启动桥", Modifier.weight(1f)) {
                        status = runCatching { bridge.start(HostBridge.PORT) }.getOrElse { bridge.status }
                        copied = "宿主桥已启动"
                    }
                    GhostButton("停止", Modifier.weight(0.6f), enabled = status?.running == true) {
                        bridge.stop()
                        status = bridge.status
                        copied = "已停止"
                    }
                }
                if (copied != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        copied!!,
                        style = TextStyle(fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }

        item { SectionTitle("设备权限", "给多少用多少") }
        item {
            Panel {
                KeyValue("已授权", perms.first.joinToString(" ").ifBlank { "无" })
                KeyValue("缺失", perms.second.joinToString(" ").ifBlank { "无" })
                Spacer(Modifier.height(8.dp))
                TonalButton("一键申请", Modifier.fillMaxWidth()) {
                    requestPerms.launch(wantedPermissions())
                }
            }
        }

        item { SectionTitle("设备映射", if (virtual) "虚拟数据" else "宿主真实") }
        item {
            Panel {
                Text(
                    "客机读到的电量、定位、传感器，是这台手机的真实状态，还是一套可重复的假数据。装机测试用虚拟，日常用真实。",
                    style = TextStyle(
                        fontSize = 11.5.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TonalButton("宿主真实", Modifier.weight(1f)) {
                        bridge.virtualDevices = false
                        virtual = false
                    }
                    TonalButton("虚拟数据", Modifier.weight(1f)) {
                        bridge.virtualDevices = true
                        virtual = true
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "当前：${if (virtual) "虚拟数据" else "宿主真实"} · POST /v1/mapping?mode=${if (virtual) "virtual" else "real"}",
                    style = TextStyle(
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            }
        }

        item { SectionTitle("接口清单", "/v1/*") }
        item {
            Panel {
                listOf(
                    "/v1/host" to "厂商、型号、Android、ABI、核数、屏幕、内存、存储",
                    "/v1/battery" to "电量、充电状态、温度、电压、健康",
                    "/v1/network" to "WiFi/蜂窝/以太/VPN、是否计费、IP",
                    "/v1/sensors" to "加速度、陀螺、磁力、光感、距离、计步、气压、重力",
                    "/v1/location" to "最近一次定位（需授权）",
                    "/v1/clipboard" to "GET 读剪贴板，POST 写入",
                    "/v1/notify" to "往通知栏推一条",
                    "/v1/files" to "列 inbox / outbox",
                    "/v1/file" to "GET 下载、PUT 上传",
                    "/v1/apps" to "装了哪些应用",
                    "/v1/volume" to "读 / 设媒体音量",
                    "/v1/vibrate" to "震一下"
                ).forEach { (path, desc) ->
                    KeyValue(path, desc, mono = false)
                }
            }
        }

        item { SectionTitle("客机里这样用", "Curl") }
        item {
            Panel {
                val base = status?.guestUrl?.ifBlank { "http://127.0.0.1:${HostBridge.PORT}" }
                    ?: "http://127.0.0.1:${HostBridge.PORT}"
                val token = status?.token?.ifBlank { "<token>" } ?: "<token>"
                listOf(
                    "yg battery",
                    "yg clip 你好",
                    "curl '$base/v1/host?token=$token'",
                    "curl -T ./a.txt '$base/v1/file?path=inbox/a.txt&token=$token'"
                ).forEach { line ->
                    Text(
                        line,
                        style = TextStyle(
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            lineHeight = 16.sp
                        )
                    )
                }
                Spacer(Modifier.height(8.dp))
                GhostButton("复制全部命令", Modifier.fillMaxWidth()) {
                    copy(
                        "命令",
                        "curl '$base/v1/host?token=$token'\ncurl '$base/v1/battery?token=$token'"
                    )
                }
            }
        }

        item { SectionTitle("运行时事实", "不吹") }
        item {
            Panel {
                KeyValue("执行", "PRoot + 本机 arm64，无整机虚拟化")
                KeyValue("隔离", "文件系统视图隔离；进程与网络与 App 共用")
                KeyValue("挂载", "/dev /proc /sys 与宿主共享，另加 /mnt/share")
                KeyValue("权限", "缺哪个，对应接口只返回原因，不会崩")
            }
        }

        // 这一块是给"跑不起来"准备的：ABI、页大小、/system/bin/sh 能不能跑、proot 的
        // stdout/stderr 原文。用户不用装 adb，点一下复制就能把事实发出来。
        item { SectionTitle("PRoot 诊断", "点一下复制") }
        item {
            var lines by remember { mutableStateOf<List<String>>(emptyList()) }
            var running by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                running = true
                lines = runCatching {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.ortui.native.ProotRuntime.diagnose(context)
                    }
                }.getOrDefault(listOf("诊断跑不起来"))
                running = false
            }
            Panel {
                if (running) {
                    Text("正在跑诊断…", style = TextStyle(fontSize = 12.sp))
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    lines.forEach { line ->
                        Text(
                            line,
                            style = TextStyle(fontSize = 11.5.sp, lineHeight = 17.sp),
                            modifier = Modifier.padding(vertical = 1.dp)
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton("复制诊断", Modifier.weight(1f), enabled = !running) {
                        copy("PRoot 诊断", lines.joinToString("\n"))
                    }
                    GhostButton("复制日志", Modifier.weight(1f), enabled = !running) {
                        val dir = com.ortui.native.ProotRuntime.logDir(context)
                        val tail = dir.listFiles()?.sortedByDescending { it.lastModified() }?.take(3)
                            ?.joinToString("\n\n") { f ->
                                "### ${f.name}\n" + runCatching { f.readText().take(6000) }.getOrDefault("（读不了）")
                            } ?: "还没有日志"
                        copy("PRoot 日志", tail)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "日志目录：files/logs（应用私有）",
                    style = TextStyle(fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                )
            }
        }
    }
}

private fun wantedPermissions(): Array<String> = buildList {
    add(Manifest.permission.ACCESS_FINE_LOCATION)
    add(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    add(Manifest.permission.READ_MEDIA_IMAGES)
}.toTypedArray()

private fun permissionSummary(context: Context): Pair<List<String>, List<String>> {
    val granted = mutableListOf<String>()
    val missing = mutableListOf<String>()
    listOf(
        "定位" to Manifest.permission.ACCESS_FINE_LOCATION,
        "通知" to if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS
        else Manifest.permission.ACCESS_NOTIFICATION_POLICY,
        "媒体" to Manifest.permission.READ_MEDIA_IMAGES
    ).forEach { (label, perm) ->
        if (context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) {
            granted += label
        } else {
            missing += label
        }
    }
    return granted to missing
}
