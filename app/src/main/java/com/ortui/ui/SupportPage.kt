package com.ortui.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Group
import com.itos.coui.layout.Item
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme
import com.ortui.data.ConfigRepository

@Composable
fun SupportPage(config: ConfigRepository.State) {
    val colors = CouiTheme.colorScheme
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        Group(title = "支持的镜像与运行方式") {
            Item(
                summary = {
                    Text(
                        text = "支持完整可引导磁盘、ISO，以及 boot.img + system/vendor 分区（实验性 kernel/ramdisk 直启）。GSI 需要匹配的内核；分区启动失败会明确给出原因，不再只显示黑屏。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "Android（AOSP / LineageOS / GSI，目标 API 37）", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "通用 GSI：只含 system 分区的 GSI 会与导入的 boot.img 配对；必须使用能识别 virtio-blk、支持对应 page size 的 GKI 内核，否则会明确报内核/分区不匹配。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "通用 GSI（实验性）", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "QEMU 直接加载内核与根文件系统，适合作为辅助系统或工具环境。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "Linux（vmlinuz + initrd + rootfs）", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "Windows / Linux PC 桌面：x86_64 ISO 或安装好的 qcow2/vhd 可作为 PC 启动；Windows 安装需要你自备原版 ISO，应用不分发 Windows。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "Windows / Linux PC 系统（实验性）", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "厂商全量包（HyperOS / ColorOS / realme UI / One UI 等）：解包出 boot.img 与 system/vendor 后可实验性启动；私有 bootloader、vbmeta、HAL 与 GKI 不匹配时会明确报错。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "厂商定制 ROM（HyperOS / ColorOS / realme UI 等）", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "支持 OpenHarmony 标准系统镜像（.img/.bin），如 RK3568 / DAYU200 等开发板镜像；这是开源鸿蒙 OpenHarmony，不是华为手机上的鸿蒙系统。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "开源鸿蒙 OpenHarmony", kind = CouiTextKind.ItemTitle)
            }
        }

        Group(title = "iOS：内置 iDroid") {
            Item(
                summary = {
                    Text(
                        text = "iOS 由内置 iDroid 直接运行 iOS 用户空间（非 QEMU）。.ipsw 仍只做识别；请到 iOS 页进入 iDroid 向导下载 Apple 固件。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "iOS 镜像", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "1. 在电脑上安装爱思助手（i4Tools）；\n2. 连接 iPhone，进入「刷机越狱」查看可下载的 .ipsw 固件；\n3. 需要保留固件时用「下载」或从 iTunes/Finder 的固件缓存导出；\n4. 把 .ipsw 传到手机后可在导入页识别版本；真正运行请到 iOS 页打开 iDroid，由它下载所需固件。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "用爱思助手获取 / 导出固件", kind = CouiTextKind.ItemTitle)
            }
        }

        Group(title = "Magisk 与 LSPosed") {
            Item(
                summary = {
                    Text(
                        text = "建议使用已预置 Magisk（root）与 LSPosed（LSP）的原生安卓镜像，或在可写系统中自行刷入；模拟启动日志会展示挂载阶段，但不会真的获得 root。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "虚拟机内的 root / 模块", kind = CouiTextKind.ItemTitle)
            }
        }

        Group(title = "已知限制") {
            Item(
                summary = {
                    Text(
                        text = "OPPO .ozip 使用公开 AES key 表尝试解密；未知机型/新版会明确报 key 不匹配。super.img 由内置 Kotlin LP 解析器直接导出 raw 分区，不再依赖 lpunpack。qcow2/vhd 在设备存在 qemu-img 时转换。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "无法自动转换的格式", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "当前 ${config.profiles.size} 条机型配置，来源 ${config.source.label}（${config.updatedLabel}）。可在导入页立即刷新或导入自己的 txt。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "机型配置", kind = CouiTextKind.ItemTitle)
            }
        }

        Group(title = "实验性能力与边界") {
            Item(
                summary = {
                    Text(
                        text = "以下能力标为实验性：Android 分区直启、厂商全量包、GSI、Windows/Linux PC、WebView JS RFB 与 noVNC 兜底。原因会显示在 VNC 顶部；失败会自动从原生 RFB 降级到自研 JS RFB，再到 noVNC。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "显示与启动降级链", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "16 KB page size：boot 头/内核以 16K 页构建时会标注并追加 androidboot.page_size=16384；guest 内核本身必须支持 16K 页，否则仍会失败。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "16 KB page size", kind = CouiTextKind.ItemTitle)
            }
        }

        Group(title = "宿主要求") {
            Item(trailing = { Text(text = "Android 12+", kind = CouiTextKind.ItemValue, color = colors.accent) }) {
                Text(text = "最低系统", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(summary = { Text(text = "arm64-v8a 优先，x86_64 设备可运行 x86 镜像", kind = CouiTextKind.ItemSummary) }) {
                Text(text = "架构", kind = CouiTextKind.ItemTitle)
            }
        }
    }
}
