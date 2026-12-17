// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.icons.CouiIcons
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme

enum class AppTab(val label: String, val code: String, val subtitle: String) {
    DEVICE("设备", "SYS", "本机与启动"),
    IOS("Apple", "IOS", "iPhone 14 · iPad Pro 2026"),
    LIBRARY("系统", "LIB", "镜像与磁盘"),
    IMPORT("导入", "ADD", "包与分区"),
    SUPPORT("兼容", "CAP", "平台能力")
}

@Composable
fun AppTab.icon(): ImageVector = when (this) {
    AppTab.DEVICE -> CouiIcons.Filled.MultiPhone
    AppTab.IOS -> CouiIcons.Filled.PhoneStack
    AppTab.LIBRARY -> CouiIcons.Filled.Album
    AppTab.IMPORT -> CouiIcons.Filled.AddCircle
    AppTab.SUPPORT -> CouiIcons.Filled.ShieldCheck
}

@Composable
fun SectionLabel(text: String, trailing: String? = null) {
    // A long trailing hint used to be laid out beside the title inside one Row: the spacer
    // collapsed to zero and the two texts drew over each other ("BOOT.IMG 与 SYSTEM.IMG
    // 配对" with the boot/GSI sentence on top of it). Short hints stay on the right; long
    // ones drop to their own line so they can wrap instead of overlapping.
    val stacked = trailing != null && trailing.length > 14
    Column(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 10.dp, bottom = 8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text.uppercase(),
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                style = TextStyle(
                    color = TextMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.6.sp
                )
            )
            if (trailing != null && !stacked) {
                Spacer(Modifier.weight(1f))
                BasicText(
                    trailing,
                    maxLines = 1,
                    style = TextStyle(
                        color = TextMuted.copy(alpha = 0.72f),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                )
            }
        }
        if (trailing != null && stacked) {
            Spacer(Modifier.height(3.dp))
            BasicText(
                trailing,
                maxLines = 2,
                style = TextStyle(
                    color = TextMuted.copy(alpha = 0.72f),
                    fontSize = 10.sp,
                    lineHeight = 14.4.sp,
                    fontFamily = FontFamily.Monospace
                )
            )
        }
    }
}

/**
 * A section title that is also the switch for the list under it. Long model and version
 * lists start folded, so the page opens on its structure instead of on forty rows.
 */
@Composable
fun CollapsibleLabel(
    text: String,
    count: Int? = null,
    trailing: String? = null,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggle)
            .padding(start = 4.dp, end = 4.dp, top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Chevron(expanded)
        Spacer(Modifier.size(6.dp))
        BasicText(
            text.uppercase(),
            style = TextStyle(
                color = if (expanded) TextMain.copy(alpha = 0.72f) else TextMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 1.6.sp
            )
        )
        if (count != null) {
            Spacer(Modifier.size(6.dp))
            BasicText(
                "$count",
                style = TextStyle(color = Jade.copy(alpha = 0.85f), fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
            )
        }
        if (trailing != null) {
            Spacer(Modifier.weight(1f))
            BasicText(
                trailing,
                style = TextStyle(
                    color = TextMuted.copy(alpha = 0.72f),
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace
                )
            )
        }
    }
}

/** Points right when the list is folded, down when it is open. */
@Composable
private fun Chevron(expanded: Boolean) {
    val color = TextMuted.copy(alpha = 0.85f)
    Canvas(Modifier.size(9.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.5.dp.toPx()
        if (expanded) {
            drawLine(color, Offset(0f, h * 0.32f), Offset(w / 2f, h * 0.68f), strokeWidth = stroke)
            drawLine(color, Offset(w / 2f, h * 0.68f), Offset(w, h * 0.32f), strokeWidth = stroke)
        } else {
            drawLine(color, Offset(w * 0.32f, 0f), Offset(w * 0.68f, h / 2f), strokeWidth = stroke)
            drawLine(color, Offset(w * 0.68f, h / 2f), Offset(w * 0.32f, h), strokeWidth = stroke)
        }
    }
}

@Composable
fun StatusChip(text: String, active: Boolean = true, warn: Boolean = false) {
    val color = when {
        warn -> Color(0xFFFFB86B)
        active -> Jade
        else -> TextMuted
    }
    Box(
        Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(color.copy(alpha = 0.11f))
            .border(1.dp, color.copy(alpha = 0.28f), RoundedCornerShape(20.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        BasicText(
            text = text,
            style = TextStyle(
                color = color,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.5.sp
            )
        )
    }
}

@Composable
fun StatTile(value: String, label: String, modifier: Modifier = Modifier) {
    GlassPanel(modifier.height(86.dp)) {
        Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.Center) {
            BasicText(
                value,
                style = TextStyle(
                    color = TextMain,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.6).sp
                )
            )
            Spacer(Modifier.height(4.dp))
            BasicText(
                label,
                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
            )
        }
    }
}

@Composable
fun MetaRow(
    label: String,
    value: String,
    valueColor: Color = TextMuted,
    onClick: (() -> Unit)? = null
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 长值（页大小、路径、错误原因）在窄屏上会和标签挤在同一行互相压字，
        // 所以超过阈值就转成上下两行；短值仍走左右分栏。
        val longValue = value.length > 22
        if (longValue) {
            Column(Modifier.weight(1f)) {
                BasicText(
                    text = label,
                    style = TextStyle(color = TextMain, fontSize = 14.sp, lineHeight = 19.sp),
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                BasicText(
                    value,
                    style = TextStyle(
                        color = valueColor,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        fontFamily = FontFamily.Monospace
                    )
                )
            }
        } else {
            BasicText(
                text = label,
                style = TextStyle(color = TextMain, fontSize = 14.sp, lineHeight = 19.sp),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(12.dp))
            BasicText(
                value,
                style = TextStyle(
                    color = valueColor,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace,
                    textAlign = androidx.compose.ui.text.style.TextAlign.End
                ),
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1.2f)
            )
        }
    }
}

@Composable
fun ActionButton(
    text: String,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier
            .height(50.dp)
            .clip(shape)
            .background(
                if (primary) {
                    Brush.horizontalGradient(listOf(Jade, Jade.copy(alpha = 0.72f)))
                } else {
                    Brush.linearGradient(
                        listOf(
                            InkRaised.copy(alpha = if (LocalOrtPalette.current.dark) 1f else 0.9f),
                            InkCard
                        )
                    )
                }
            )
            .border(
                1.dp,
                if (primary) Jade.copy(alpha = 0.4f) else LocalOrtPalette.current.line,
                shape
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text,
            style = TextStyle(
                color = when {
                    !enabled -> TextMuted
                    primary -> if (LocalOrtPalette.current.dark) Color(0xFF001A12) else Color.White
                    else -> TextMain
                },
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.2.sp
            )
        )
    }
}

@Composable
fun TerminalLine(text: String, color: Color = TextMuted) {
    BasicText(
        text = text,
        style = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = color,
            lineHeight = 15.sp
        )
    )
}

/** 进度条：导入页、ROM 市场共用一套，别各画一个。 */
@Composable
fun OrtProgressBar(value: Int, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(5.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(LocalOrtPalette.current.line.copy(alpha = 0.55f))
    ) {
        Box(
            Modifier
                .fillMaxWidth(value.coerceIn(0, 100) / 100f)
                .height(5.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(Jade, Jade.copy(alpha = 0.62f))
                    )
                )
        )
    }
}
