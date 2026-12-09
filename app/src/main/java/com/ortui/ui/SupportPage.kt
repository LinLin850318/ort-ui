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
                        text = "导入完整可引导镜像（.img/.qcow2，或含 boot+system 的包）后通过 QEMU 虚拟机运行；有 Magisk/LSPosed 的自制镜像体验更完整。",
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
                        text = "支持 .iso / .img / .qcow2 / .vhd / .vhdx 导入；Windows ISO 按卷标与 sources/install.wim 等目录特征自动识别。不内置任何微软镜像，请自备 ISO。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "Windows PC 系统（实验性）", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "纯 TCG 软件模拟，较慢；VHD/VHDX 会先用 qemu-img 转成 qcow2，只有 ISO 时自动创建安装磁盘。启动后自动连接 VNC 画面。",
                        kind = CouiTextKind.ItemSummary
                    )
                }
            ) {
                Text(text = "实验性：纯 TCG 软件模拟，较慢", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(
                summary = {
                    Text(
                        text = "卡刷包 / 线刷包会先解包并转成可启动镜像；纯卡刷包或加密包仍可能无法直接引导。",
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

        Group(title = "iOS：不做虚拟化") {
            Item(
                summary = {
                    Text(
                        text = "本应用不做 iOS 虚拟化，.ipsw 只会被识别并提示，无法启动。",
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
                        text = "1. 在电脑上安装爱思助手（i4Tools）；\n2. 连接 iPhone，进入「刷机越狱」查看可下载的 .ipsw 固件；\n3. 需要保留固件时用「下载」或从 iTunes/Finder 的固件缓存导出；\n4. 把 .ipsw 传到手机后可在本应用导入页识别版本，但不能启动。",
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
                        text = "OPPO .ozip 是加密包，只识别不解密；super.img 需要 lpunpack；qcow2 只有在设备存在 qemu-img 时才转换。",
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
