// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.SettingsBrightness
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.BuildConfig
import com.ortui.OrtApp
import com.ortui.ui.kit.GhostButton
import com.ortui.ui.kit.KeyValue
import com.ortui.ui.kit.Panel
import com.ortui.ui.kit.Screen
import com.ortui.ui.kit.SectionTitle
import com.ortui.ui.kit.SettingRow
import com.ortui.ui.kit.StatusPill
import com.ortui.ui.kit.Tone
import com.ortui.ui.theme.Palette
import kotlinx.coroutines.launch
import com.ortui.ui.theme.hsl
import com.ortui.ui.theme.hslColor

/**
 * 设置页：外观（主题模式 + 10 套配色 + 自定义色相）、设备入口、关于。
 *
 * 主题这块照 Browsia 那套思路做：种子色决定整套 ColorScheme，而不是给每个页面
 * 各写一套硬编码颜色。所以换配色是全局一致的，不存在"某个页面没跟着变"。
 */
@Composable
fun SettingsPage(
    app: OrtApp,
    mode: Int,
    palette: Palette,
    seed: Color,
    onMode: (Int) -> Unit,
    onPalette: (Palette) -> Unit,
    onSeed: (Color) -> Unit,
    onOpenDevice: () -> Unit
) {
    val context = LocalContext.current
    val snack = com.ortui.ui.LocalSnack.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var hue by remember(seed) { mutableFloatStateOf(hueOf(seed)) }

    Screen {
        item { SectionTitle("外观", "跟随系统 / 浅色 / 深色") }
        item {
            Panel {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModeChip("跟随系统", Icons.Rounded.SettingsBrightness, mode == 0, Modifier.weight(1f)) {
                        onMode(0)
                    }
                    ModeChip("浅色", Icons.Rounded.LightMode, mode == 1, Modifier.weight(1f)) {
                        onMode(1)
                    }
                    ModeChip("深色", Icons.Rounded.DarkMode, mode == 2, Modifier.weight(1f)) {
                        onMode(2)
                    }
                }
            }
        }

        item { SectionTitle("配色", palette.label) }
        item {
            Panel {
                Palette.entries.chunked(3).forEach { row ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        row.forEach { item ->
                            val active = item == palette
                            Row(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        if (active) MaterialTheme.colorScheme.secondaryContainer
                                        else Color.Transparent
                                    )
                                    .border(
                                        1.dp,
                                        if (active) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.outlineVariant,
                                        RoundedCornerShape(12.dp)
                                    )
                                    .clickable { onPalette(item) }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier
                                        .size(14.dp)
                                        .background(
                                            when (item) {
                                                Palette.DYNAMIC -> MaterialTheme.colorScheme.primary
                                                Palette.CUSTOM -> seed
                                                else -> Color(item.seed)
                                            },
                                            CircleShape
                                        )
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    item.label,
                                    style = TextStyle(fontSize = 11.5.sp),
                                    maxLines = 1
                                )
                            }
                        }
                        if (row.size < 3) {
                            Spacer(Modifier.weight((3 - row.size).toFloat()))
                        }
                    }
                }

                if (palette == Palette.CUSTOM) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "色相 $hue°",
                        style = TextStyle(fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    )
                    Slider(
                        value = hue,
                        onValueChange = {
                            hue = it
                            onSeed(seedFromHue(it))
                        },
                        valueRange = 0f..360f
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(22.dp)
                                .background(seedFromHue(hue), CircleShape)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            hexOf(seedFromHue(hue)),
                            style = TextStyle(
                                fontSize = 11.5.sp,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                    }
                }
            }
        }

        item { SectionTitle("更新", "从更新服务取版本") }
        item {
            Panel {
                val update by com.ortui.data.UpdateStore.state.collectAsState()
                SettingRow(
                    Icons.Rounded.SystemUpdate,
                    "检查更新",
                    when {
                        update.checking -> "正在查…"
                        update.error != null -> "上次没查到：${update.error}"
                        else -> "当前 ${BuildConfig.VERSION_NAME}（vc${BuildConfig.VERSION_CODE}）"
                    },
                    enabled = !update.checking,
                    onClick = {
                        scope.launch {
                            com.ortui.data.UpdateStore.check(BuildConfig.VERSION_CODE)
                            val st = com.ortui.data.UpdateStore.state.value
                            val rel = st.release
                            snack(
                                when {
                                    rel == null -> "查不到版本信息：${st.error ?: "网络或配置有问题"}"
                                    rel.newerThan(BuildConfig.VERSION_CODE) -> "有新版本 ${rel.versionName}"
                                    else -> "已经是最新（${BuildConfig.VERSION_NAME}）"
                                }
                            )
                        }
                    },
                    trailing = {
                        Text(
                            when {
                                update.checking -> "…"
                                update.release?.newerThan(BuildConfig.VERSION_CODE) == true ->
                                    "有 ${update.release?.versionName}"
                                else -> "已是最新"
                            },
                            style = TextStyle(fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        )
                    }
                )
            }
        }

        item { SectionTitle("设备", "宿主桥 / 权限") }
        item {
            Panel {
                SettingRow(
                    Icons.Rounded.PhoneAndroid,
                    "设备与宿主桥",
                    "把电量、定位、传感器、剪贴板开给客机",
                    onClick = onOpenDevice,
                    trailing = {
                        StatusPill(
                            if (app.bridge.status.running) "在线" else "关闭",
                            if (app.bridge.status.running) Tone.OK else Tone.NEUTRAL
                        )
                    }
                )
            }
        }

        item { SectionTitle("关于", "YouGuest") }
        item {
            Panel {
                KeyValue("版本", "${BuildConfig.VERSION_NAME} · vc${BuildConfig.VERSION_CODE}")
                KeyValue("包名", BuildConfig.APPLICATION_ID)
                KeyValue("执行层", "PRoot 用户空间，无整机虚拟化")
                KeyValue("图形", "自研 RFB 3.8 客户端（ZRLE / Hextile / Raw）")
                KeyValue("许可", "AGPL-3.0-or-later")
                Spacer(Modifier.height(8.dp))
                Text(
                    "界面参照 Browsia（MPL-2.0）的 Material 3 组织方式重写；实现、协议与图形链路都是本项目自己的。",
                    style = TextStyle(
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            }
        }

        item { SectionTitle("排查", "卡住时先看这里") }
        item {
            Panel {
                SettingRow(
                    Icons.Rounded.Code,
                    "客机日志",
                    "yg-desktop status、yg-wine status 都在「终端」页里敲",
                    onClick = { com.ortui.ui.UiNav.go(com.ortui.ui.Tab.TERMINAL) }
                )
                SettingRow(
                    Icons.Rounded.Info,
                    "说明与边界",
                    "能跑 ≠ 和真机一样快：2D 办公可干活，三维重负载会掉帧",
                    onClick = { }
                )
            }
        }
    }
}

@Composable
private fun ModeChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (active) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceContainerHigh
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = if (active) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(5.dp))
        Text(
            label,
            style = TextStyle(
                fontSize = 11.5.sp,
                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                color = if (active) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant
            ),
            maxLines = 1
        )
    }
}

private fun hueOf(color: Color): Float = color.hsl()[0]

private fun seedFromHue(hue: Float): Color = hslColor(hue, 0.45f, 0.50f)

private fun hexOf(color: Color): String = String.format(
    "#%02X%02X%02X",
    (color.red * 255).toInt().coerceIn(0, 255),
    (color.green * 255).toInt().coerceIn(0, 255),
    (color.blue * 255).toInt().coerceIn(0, 255)
)
