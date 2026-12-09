package com.ortui.ui

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.itos.coui.button.Button
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Group
import com.itos.coui.layout.Item
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme
import dev.idroid.panel.IosBridge
import dev.idroid.panel.MainActivity

/**
 * iDroid 已作为同一 APK 内的 Activity/Service 和 native 库接入；这里只做入口、
 * 设备门槛与首次使用说明，实际固件下载、准备和 iOS 启动由 iDroid 自己的向导完成。
 */
@Composable
fun IosPage() {
    val context = LocalContext.current
    val colors = CouiTheme.colorScheme
    val firmware = IosBridge.firmwareInstalled(context)
    val missing = IosBridge.missingCpuFeatures()

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        Group(title = "iOS / iDroid") {
            Item(
                trailing = {
                    Text(
                        text = if (firmware) "固件已安装" else "待安装",
                        kind = CouiTextKind.ItemValue,
                        color = if (firmware) colors.accent else colors.onSurfaceVariant
                    )
                },
                summary = {
                    Text(
                        text = "iDroid 已内置于本应用：它直接在本机 arm64 CPU 上运行 iOS 用户空间，" +
                            "不是 QEMU 虚拟机，也不走 VNC。首次进入会打开 iDroid 自己的设备检查和固件向导。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "iOS 引擎", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = {
                Text(
                    text = when {
                        missing == "" -> "不是 arm64"
                        missing == null -> "满足"
                        else -> "缺少指令"
                    },
                    kind = CouiTextKind.ItemValue,
                    color = if (missing == null) colors.accent else colors.onSurfaceVariant
                )
            }, summary = {
                if (missing != null && missing.isNotEmpty()) {
                    Text(text = "缺少：$missing", kind = CouiTextKind.ItemSummary)
                }
            }) {
                Text(text = "CPU 指令集", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = {
                Text(
                    text = "${IosBridge.pageSizeKb()} KB 页",
                    kind = CouiTextKind.ItemValue,
                    color = if (IosBridge.pageSizeKb() == 4) colors.accent else colors.onSurfaceVariant
                )
            }, summary = {
                if (IosBridge.pageSizeKb() != 4) {
                    Text(
                        text = "iDroid 的预编译引擎按 4 KB 页构建；16 KB 页设备可能无法加载 " +
                            "libidroidpanel.so。这是上游二进制的限制，本应用会在启动时记录 ikernel.log。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            }) {
                Text(text = "内存页大小", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = {
                Text(text = "约 50 GB", kind = CouiTextKind.ItemValue)
            }, summary = {
                Text(
                    text = "需要 arm64 Armv8.3、Linux 5.13+、建议 8 GB 内存与约 50 GB 可用空间；" +
                        "固件从 Apple 服务器下载约 11 GB，期间请保持网络和前台。",
                    kind = CouiTextKind.ItemSummary
                )
            }) {
                Text(text = "设备要求", kind = CouiTextKind.ItemTitle)
            }
        }

        Button(
            modifier = Modifier
                .padding(horizontal = 32.dp, vertical = 8.dp)
                .fillMaxWidth(),
            text = if (firmware) "打开 iOS" else "打开 iDroid 向导",
            onClick = {
                context.startActivity(Intent(context, MainActivity::class.java))
            },
            style = CouiButtonStyle.Primary
        )

        Group(title = "首次使用与运行") {
            Item(summary = {
                Text(
                    text = "1. 进入后按 iDroid 向导检查处理器、内核、内存、存储与 GPU；\n" +
                        "2. 在开发者选项中打开「停用子进程限制」，并允许后台运行；\n" +
                        "3. 下载并准备 iOS 固件（约 11 GB，需约 50 GB 空间）；\n" +
                        "4. 准备完成后启动 iOS；首次启动约一分钟，之后更快。",
                    kind = CouiTextKind.ItemSummary
                )
            }) {
                Text(text = "向导会做什么", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(summary = {
                Text(
                    text = "iDroid 由 tiann/iDroid 提供，它是独立项目，不是 Apple 或 Google 的官方产品。" +
                        "iOS 固件版权归 Apple，下载与使用需遵守 Apple 的许可；本应用不附带任何 Apple 固件。",
                    kind = CouiTextKind.ItemSummary
                )
            }) {
                Text(text = "来源与许可", kind = CouiTextKind.ItemTitle)
            }
        }
    }
}
