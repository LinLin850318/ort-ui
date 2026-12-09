package com.ortui.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.itos.coui.button.Button
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Group
import com.itos.coui.layout.Item
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme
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
    onStart: (DeviceProfile) -> Unit
) {
    val qemuReport by QemuSelfCheck.report.collectAsState()
    val colors = CouiTheme.colorScheme
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        Group(title = "本机设备") {
            Item(summary = {
                Text(text = "Android ${caps.release} · API ${caps.sdkInt}", kind = CouiTextKind.ItemSummary)
            }) {
                Text(text = "${caps.manufacturer} ${caps.model}".trim(), kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = { Text(text = caps.primaryAbi, kind = CouiTextKind.ItemValue) }) {
                Text(text = "架构", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = { Text(text = human(caps.totalRamBytes), kind = CouiTextKind.ItemValue) }) {
                Text(text = "内存", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = { Text(text = human(caps.availableStorageBytes), kind = CouiTextKind.ItemValue) }) {
                Text(text = "可用存储", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = { Text(text = if (caps.kvmAvailable) "KVM" else "TCG", kind = CouiTextKind.ItemValue) }) {
                Text(text = "虚拟化", kind = CouiTextKind.ItemTitle)
            }
        }

        Group(title = "引擎", footer = "找不到 libqemu-system-*.so 时自动降级为演示引擎，不会崩溃。") {
            Item(trailing = {
                Text(
                    text = qemuReport?.summary
                        ?: if (caps.engineReady) "QEMU 就绪" else "未安装",
                    kind = CouiTextKind.ItemValue,
                    color = if (qemuReport?.ok == true ||
                        (qemuReport == null && caps.engineReady)
                    ) colors.accent else colors.onSurfaceVariant
                )
            }) {
                Text(text = "QEMU 引擎", kind = CouiTextKind.ItemTitle)
            }
            qemuReport?.let { report ->
                Divider()
                Item(summary = { Text(text = report.pageSizeSummary, kind = CouiTextKind.ItemSummary) }) {
                    Text(text = "页大小 / 16 KB 兼容", kind = CouiTextKind.ItemTitle)
                }
            }
        }

        Group(
            title = "模拟机型（${config.profiles.size}）",
            footer = "配置来源：${config.source.label} · ${config.updatedLabel}。选择机型后启动的是模拟输出。"
        ) {
            if (config.profiles.isEmpty()) {
                Item {
                    Text(text = "配置为空，可在导入页刷新或导入自己的 txt", kind = CouiTextKind.ItemSummary)
                }
            }
            config.profiles.forEachIndexed { index, profile ->
                if (index > 0) Divider()
                Item(
                    onClick = { onSelect(profile) },
                    trailing = {
                        Text(
                            text = if (profile.id == selected?.id) "已选" else profile.vendor,
                            kind = CouiTextKind.ItemValue,
                            color = if (profile.id == selected?.id) colors.accent else colors.onSurfaceVariant
                        )
                    },
                    summary = { Text(text = profile.summary, kind = CouiTextKind.ItemSummary) }
                ) {
                    Text(text = profile.title, kind = CouiTextKind.ItemTitle)
                }
            }
        }

        if (selected != null) {
            Group(title = "模拟启动", footer = "日志与界面都会标注「模拟输出」，不会执行真实系统镜像。") {
                Item(summary = { Text(text = selected.summary, kind = CouiTextKind.ItemSummary) }) {
                    Text(text = selected.title, kind = CouiTextKind.ItemTitle)
                }
                Button(
                    modifier = Modifier
                        .padding(horizontal = 32.dp, vertical = 8.dp)
                        .fillMaxWidth(),
                    text = "启动演示（模拟输出）",
                    onClick = { onStart(selected) },
                    style = CouiButtonStyle.Primary
                )
            }
        }
    }
}
