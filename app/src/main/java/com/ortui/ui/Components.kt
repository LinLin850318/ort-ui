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
    IOS("Apple", "IOS", "iPhone · iPad · Mac"),
    LIBRARY("系统", "LIB", "镜像与磁盘"),
    IMPORT("导入", "ADD", "包与分区"),
    SUPPORT("兼容", "CAP", "平台能力"),
    CONSOLE("控制台", "LOG", "运行与日志")
}

@Composable
fun AppTab.icon(): ImageVector = when (this) {
    AppTab.DEVICE -> CouiIcons.Filled.MultiPhone
    AppTab.IOS -> CouiIcons.Filled.PhoneStack
    AppTab.LIBRARY -> CouiIcons.Filled.Album
    AppTab.IMPORT -> CouiIcons.Filled.AddCircle
    AppTab.SUPPORT -> CouiIcons.Filled.ShieldCheck
    AppTab.CONSOLE -> CouiIcons.Filled.ListFilter
}

/**
 * Fusion dock:
 *  - COUI: frosted floating capsule with a spring-driven active pill.
 *  - MyLog: monospace index/readout strip, scanlines and a live pulse.
 */
@Composable
fun FusionDock(selected: AppTab, onSelect: (AppTab) -> Unit) {
    val colors = CouiTheme.colorScheme
    val position by animateFloatAsState(
        targetValue = selected.ordinal.toFloat(),
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "dock"
    )
    val live = rememberInfiniteTransition(label = "live")
    val pulse by live.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), repeatMode = RepeatMode.Reverse),
        label = "pulse"
    )

    Column(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 14.dp, end = 14.dp, bottom = 8.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(
                text = "[${selected.code}]",
                style = TextStyle(
                    color = colors.accent.copy(alpha = 0.9f),
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.sp
                )
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                text = selected.subtitle,
                style = TextStyle(
                    color = TextMuted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.7.sp
                )
            )
            Spacer(Modifier.weight(1f))
            BasicText(
                text = "LIVE",
                style = TextStyle(
                    color = TextMuted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.sp
                )
            )
            Spacer(Modifier.width(5.dp))
            Box(
                Modifier
                    .size(5.dp)
                    .graphicsLayer { alpha = pulse }
                    .clip(RoundedCornerShape(3.dp))
                    .background(colors.accent)
            )
        }

        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .height(68.dp)
                .clip(RoundedCornerShape(27.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color(0xF21A2026),
                            Color(0xF20C1014)
                        )
                    )
                )
                .border(1.dp, Color.White.copy(alpha = 0.075f), RoundedCornerShape(27.dp))
        ) {
            val itemWidth = maxWidth / AppTab.entries.size
            Canvas(Modifier.fillMaxWidth().height(68.dp)) {
                val left = itemWidth.toPx() * position + 7.dp.toPx()
                val top = 7.dp.toPx()
                val width = itemWidth.toPx() - 14.dp.toPx()
                val height = size.height - 14.dp.toPx()
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color(0x333DE8B0),
                            Color(0x223DE8B0),
                            Color(0x113DE8B0)
                        )
                    ),
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(20.dp.toPx())
                )
                drawRoundRect(
                    color = Color(0x663DE8B0),
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(20.dp.toPx()),
                    style = Stroke(width = 1.dp.toPx())
                )
                val scan = Color.White.copy(alpha = 0.022f)
                var x = 0f
                while (x < size.width) {
                    drawLine(scan, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                    x += 12f
                }
                val glow = Color(0xFF3DE8B0).copy(alpha = 0.22f)
                drawLine(glow, Offset(left + 18f, top), Offset(left + width - 18f, top), strokeWidth = 1f)
            }

            Row(Modifier.fillMaxWidth().height(68.dp)) {
                AppTab.entries.forEach { tab ->
                    val active = tab == selected
                    val iconColor by animateColorAsState(
                        targetValue = if (active) Color(0xFFEFFFF9) else TextMuted,
                        animationSpec = tween(220),
                        label = "icon"
                    )
                    val scale by animateFloatAsState(
                        targetValue = if (active) 1.06f else 0.92f,
                        animationSpec = spring(dampingRatio = 0.6f),
                        label = "scale"
                    )
                    val icon = tab.icon()
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clickable { onSelect(tab) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        androidx.compose.foundation.Image(
                            imageVector = icon,
                            contentDescription = tab.label,
                            modifier = Modifier
                                .size(20.dp)
                                .graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    alpha = if (active) 1f else 0.72f
                                },
                            colorFilter = ColorFilter.tint(iconColor)
                        )
                        Spacer(Modifier.height(4.dp))
                        BasicText(
                            text = tab.label,
                            style = TextStyle(
                                color = iconColor,
                                fontSize = 9.sp,
                                fontFamily = if (active) FontFamily.Monospace else FontFamily.Default,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                letterSpacing = if (active) 0.8.sp else 0.2.sp
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SectionLabel(text: String, trailing: String? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BasicText(
            text.uppercase(),
            style = TextStyle(
                color = TextMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 1.6.sp
            )
        )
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
                style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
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
        Text(text = label, kind = CouiTextKind.ItemTitle, color = TextMain)
        Spacer(Modifier.weight(1f))
        BasicText(
            value,
            style = TextStyle(
                color = valueColor,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        )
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
                    Brush.horizontalGradient(
                        listOf(Color(0xFF3DE8B0), Color(0xFF25B993))
                    )
                } else {
                    Brush.linearGradient(listOf(Color(0xFF232A31), Color(0xFF181D22)))
                }
            )
            .border(
                1.dp,
                if (primary) Color(0x663DE8B0) else Color.White.copy(alpha = 0.08f),
                shape
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text,
            style = TextStyle(
                color = if (!enabled) TextMuted else if (primary) Color(0xFF001A12) else TextMain,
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
