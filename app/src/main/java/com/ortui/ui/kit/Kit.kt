// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui.kit

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 组件库：只做这一件事——把"一张卡片、一行设置、一个状态点"这类反复出现的东西收口。
 *
 * 全部建立在 Material 3 之上（Card / Button / Surface），所以点击、涟漪、无障碍、
 * 深浅色对比度都不用自己操心。上一版自己画的 BasicText + clickable 那种做法，
 * 最容易出的问题就是"看着像能点，其实点不动"，这一版不留这条路。
 */

/** 页面骨架：LazyColumn + 统一留白，长列表不会一次性组合几千个节点。 */
@Composable
fun Screen(
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit
) {
    val state = rememberLazyListState()
    LazyColumn(
        state = state,
        modifier = modifier.fillMaxWidth(),
        // 底部 100dp 是给浮起的胶囊底栏让位：底栏不占布局，是 overlay。
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 100.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content
    )
}

/** 小节标题：小字 + 字母间距，和卡片拉开层次。 */
@Composable
fun SectionTitle(text: String, hint: String? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 2.dp, top = 18.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text,
            style = TextStyle(
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
        if (hint != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                hint,
                style = TextStyle(color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 基础卡片。`onClick` 非空时整张卡可点，带涟漪。 */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(20.dp)
    val colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest
    )
    val border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    if (onClick == null) {
        Card(modifier = modifier.fillMaxWidth(), shape = shape, colors = colors, border = border) {
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content
            )
        }
    } else {
        Card(onClick = onClick, modifier = modifier.fillMaxWidth(), shape = shape, colors = colors, border = border) {
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content
            )
        }
    }
}

/** 强调卡：装系统 / 起容器这类"主操作"用。底色是两道色调叠出来的渐变，不是死板一块色。 */
@Composable
fun HeroCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = Color.Transparent),
        border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.18f))
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            scheme.primaryContainer.copy(alpha = 0.92f),
                            scheme.primaryContainer.copy(alpha = 0.55f)
                        )
                    )
                )
                .padding(horizontal = 16.dp, vertical = 15.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content
        )
    }
}

/** 状态点 + 文字：在线、运行中、可用，一眼分清。 */
@Composable
fun StatusPill(
    text: String,
    tone: Tone = Tone.NEUTRAL,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val (fg, bg) = when (tone) {
        Tone.OK -> scheme.primary to scheme.primary.copy(alpha = 0.14f)
        Tone.WARN -> scheme.tertiary to scheme.tertiary.copy(alpha = 0.14f)
        Tone.BAD -> scheme.error to scheme.error.copy(alpha = 0.14f)
        Tone.NEUTRAL -> scheme.onSurfaceVariant to scheme.onSurfaceVariant.copy(alpha = 0.12f)
    }
    Surface(color = bg, shape = RoundedCornerShape(50), modifier = modifier) {
        Row(
            Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(6.dp).background(fg, CircleShape))
            Spacer(Modifier.width(5.dp))
            Text(text, style = TextStyle(color = fg, fontSize = 11.sp, fontWeight = FontWeight.Medium))
        }
    }
}

enum class Tone { OK, WARN, BAD, NEUTRAL }

/** 一整行设置项：左图标、标题 + 说明、右侧尾随内容，整行可点。 */
@Composable
fun SettingRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null
) {
    val scheme = MaterialTheme.colorScheme
    val alpha = if (enabled) 1f else 0.45f
    Surface(
        color = Color.Transparent,
        shape = RoundedCornerShape(14.dp),
        onClick = if (onClick != null && enabled) onClick else ({ }),
        enabled = onClick != null && enabled
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = scheme.primary.copy(alpha = 0.12f * alpha),
                shape = RoundedCornerShape(11.dp)
            ) {
                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        icon,
                        contentDescription = null,
                        tint = scheme.primary.copy(alpha = alpha),
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = TextStyle(
                        color = scheme.onSurface.copy(alpha = alpha),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = TextStyle(
                            color = scheme.onSurfaceVariant.copy(alpha = alpha),
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp
                        )
                    )
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(8.dp))
                trailing()
            }
        }
    }
}

/** 键值行：等宽显示，值可以长换行。 */
@Composable
fun KeyValue(key: String, value: String, mono: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            key,
            modifier = Modifier.weight(0.9f),
            style = TextStyle(color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.5.sp)
        )
        Text(
            value.ifBlank { "—" },
            modifier = Modifier.weight(1.3f),
            style = TextStyle(
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default
            )
        )
    }
}

/** 主按钮 / 次按钮 / 弱按钮，三档就够用。 */
@Composable
fun PrimaryButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 11.dp)
    ) { Text(text, fontSize = 13.5.sp, fontWeight = FontWeight.Medium) }
}

@Composable
fun TonalButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
    ) { Text(text, fontSize = 13.sp) }
}

@Composable
fun GhostButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        )
    ) { Text(text, fontSize = 13.sp) }
}

/**
 * 横向可滚的过滤胶囊：全部 / 国外 / 国产 / 需转换。
 *
 * 选中的那块用动画过渡（颜色 + 描边一起变），手感比"啪一下换色"好；
 * 依然是 Surface(onClick)，点得到。
 */
@Composable
fun FilterRow(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEachIndexed { index, label ->
            val active = index == selected
            val bg by animateColorAsState(
                targetValue = if (active) scheme.primaryContainer else scheme.surfaceContainerHigh,
                animationSpec = spring(dampingRatio = 0.75f, stiffness = 700f),
                label = "chip-bg"
            )
            val fg by animateColorAsState(
                targetValue = if (active) scheme.primary else scheme.onSurfaceVariant,
                animationSpec = spring(dampingRatio = 0.85f, stiffness = 700f),
                label = "chip-fg"
            )
            Surface(
                onClick = { onSelect(index) },
                shape = RoundedCornerShape(50),
                color = bg
            ) {
                Text(
                    label,
                    Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    style = TextStyle(
                        color = fg,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                    )
                )
            }
        }
    }
}

/** 日志窗：等宽、深底、自动截到最后 200 行。 */
@Composable
fun LogPane(
    lines: List<String>,
    modifier: Modifier = Modifier,
    maxLines: Int = 12
) {
    val shown = lines.takeLast(maxLines)
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.padding(10.dp)) {
            if (shown.isEmpty()) {
                Text(
                    "还没有输出",
                    style = TextStyle(color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                )
            }
            shown.forEach { line ->
                Text(
                    line,
                    style = TextStyle(
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 10.5.sp,
                        lineHeight = 15.sp,
                        fontFamily = FontFamily.Monospace
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 空状态：告诉用户下一步该点哪。 */
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    body: String,
    action: (@Composable () -> Unit)? = null
) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.size(38.dp)
        )
        Spacer(Modifier.height(10.dp))
        Text(
            title,
            style = TextStyle(
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
        )
        Spacer(Modifier.height(4.dp))
        Text(
            body,
            style = TextStyle(
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                lineHeight = 18.sp
            )
        )
        if (action != null) {
            Spacer(Modifier.height(12.dp))
            action()
        }
    }
}

/** 通过 / 失败这种一行式结论，用图标而不是颜色堆视觉。 */
@Composable
fun ResultRow(ok: Boolean, text: String, detail: String? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
        Icon(
            if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 1.dp).size(15.dp)
        )
        Spacer(Modifier.width(7.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text,
                style = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontSize = 12.sp)
            )
            if (detail != null) {
                Text(
                    detail,
                    style = TextStyle(
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )
                )
            }
        }
    }
}
