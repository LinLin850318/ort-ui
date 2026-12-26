package com.ortui.ui.moyun

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.List
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.ui.moyun.liquid.backdrop.Backdrop

enum class BottomTab(val label: String) {
    HOME("首页"),
    FEATURES("功能"),
    SETTINGS("设置"),
}

private fun iconFor(tab: BottomTab) = when (tab) {
    BottomTab.HOME -> Icons.Rounded.Home
    BottomTab.FEATURES -> Icons.Rounded.List
    BottomTab.SETTINGS -> Icons.Rounded.Settings
}

/**
 * 固定胶囊底栏：白底（深色下深底）+ 当前项浅蓝圆角块 + 图标在上文字在下。
 * 不跟随滚动、不做拖动指示器，只有页签数量由 BottomTab 决定。
 */
@Composable
fun FluidBottomBar(
    backdrop: Backdrop,
    selected: BottomTab,
    onSelect: (BottomTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabs = BottomTab.entries
    val dark = isSystemInDarkTheme()
    val container = if (dark) Color(0xFF1B1C1F) else Color.White
    val accent = if (dark) Color(0xFF9CBBFF) else Color(0xFF2F6BFF)
    val accentBg = if (dark) Color(0xFF24324C) else Color(0xFFDDE9FF)
    val idle = if (dark) Color(0xFF8B9099) else Color(0xFF8A8F98)

    Box(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(72.dp)
                .shadow(
                    elevation = 12.dp,
                    shape = RoundedCornerShape(28.dp),
                    ambientColor = Color.Black.copy(alpha = 0.10f),
                    spotColor = Color.Black.copy(alpha = 0.14f),
                )
                .clip(RoundedCornerShape(28.dp))
                .background(container)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { tab ->
                val active = tab == selected
                val interaction = remember { MutableInteractionSource() }
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(22.dp))
                        .background(if (active) accentBg else Color.Transparent)
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                        ) { if (!active) onSelect(tab) }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = iconFor(tab),
                        contentDescription = tab.label,
                        tint = if (active) accent else idle,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = tab.label,
                        fontSize = 11.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) accent else idle,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

data class FluidBarItem(val label: String, val icon: ImageVector)

/**
 * 多页签版本的固定胶囊底栏：与 [FluidBottomBar] 同一套尺寸/圆角/配色，
 * 只是页签数量由调用方决定；悬浮在内容之上，下方不再垫任何通栏底板或边框。
 */
@Composable
fun FluidCapsuleBar(
    items: List<FluidBarItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = isSystemInDarkTheme()
    val container = if (dark) Color(0xFF1B1C1F) else Color.White
    val accent = if (dark) Color(0xFF9CBBFF) else Color(0xFF2F6BFF)
    val accentBg = if (dark) Color(0xFF24324C) else Color(0xFFDDE9FF)
    val idle = if (dark) Color(0xFF8B9099) else Color(0xFF8A8F98)
    Box(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(72.dp)
                .shadow(
                    elevation = 12.dp,
                    shape = RoundedCornerShape(28.dp),
                    ambientColor = Color.Black.copy(alpha = 0.10f),
                    spotColor = Color.Black.copy(alpha = 0.14f),
                )
                .clip(RoundedCornerShape(28.dp))
                .background(container)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEachIndexed { index, item ->
                val active = index == selectedIndex
                val interaction = remember { MutableInteractionSource() }
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(22.dp))
                        .background(if (active) accentBg else Color.Transparent)
                        .clickable(interactionSource = interaction, indication = null) {
                            if (!active) onSelect(index)
                        }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = item.label,
                        tint = if (active) accent else idle,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = item.label,
                        fontSize = 11.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) accent else idle,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
