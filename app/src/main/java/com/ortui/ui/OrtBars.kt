// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.ui.liquid.tabs.LiquidBottomTab
import com.ortui.ui.liquid.tabs.LiquidBottomTabs

/**
 * The bars of this app, as the MyTools home draws them: a flat top bar with the page name on
 * its left and one action on its right, and a floating capsule at the bottom whose items carry
 * an icon and a label with the selected one on a solid accent pill. Both are opaque surfaces;
 * nothing is sampled from behind, so they look the same on every device and cost nothing to
 * draw. The window insets are taken here, once, so a page never draws under the clock.
 */

@Composable
fun OrtTopBar(
    title: String,
    subtitle: String? = null,
    tag: String? = null,
    action: (@Composable () -> Unit)? = null,
    navigation: (@Composable () -> Unit)? = null,
    onTitleLongPress: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = if (navigation == null) 20.dp else 8.dp, end = 16.dp, top = 6.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (navigation != null) {
            navigation()
            Spacer(Modifier.width(4.dp))
        }
        Column(
            Modifier
                .weight(1f)
                .then(
                    if (onTitleLongPress != null) Modifier.pointerInput(Unit) {
                        detectTapGestures(onLongPress = { onTitleLongPress() })
                    } else Modifier
                )
        ) {
            BasicText(
                text = title,
                style = TextStyle(
                    color = TextMain,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                ),
            )
            if (!subtitle.isNullOrEmpty()) {
                BasicText(
                    text = subtitle,
                    style = TextStyle(
                        color = TextMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.8.sp,
                    ),
                )
            }
        }
        if (tag != null) StatusChip(text = tag, active = true)
        if (action != null) {
            Spacer(Modifier.width(8.dp))
            action()
        }
    }
}

@Composable
fun OrtBottomBar(
    selected: AppTab,
    onSelect: (AppTab) -> Unit,
    backdrop: com.ortui.ui.liquid.backdrop.Backdrop,
    modifier: Modifier = Modifier,
) {
    // MyTools（MoYun-Toolbox）那套液态玻璃底栏：LiquidBottomTabs 负责指示药丸跟随手指、
    // 阻尼回弹与背景折射，这里只提供图标和文字，不再画任何胶囊或指示条。
    val tabs = AppTab.entries
    LiquidBottomTabs(
        selectedTabIndex = { selected.ordinal },
        onTabSelected = { index -> tabs.getOrNull(index)?.let(onSelect) },
        backdrop = backdrop,
        tabsCount = tabs.size,
        containerColor = InkRaised.copy(alpha = 0.72f),
        accentColor = Jade,
        isLightTheme = false,
        blurRadius = 12.dp,
        modifier = modifier.navigationBarsPadding().fillMaxWidth().height(72.dp).padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        tabs.forEach { tab ->
            val active = tab == selected
            LiquidBottomTab(
                onClick = { if (!active) onSelect(tab) },
                selected = active,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    androidx.compose.foundation.Image(
                        painter = rememberVectorPainter(tab.icon()),
                        contentDescription = tab.label,
                        colorFilter = ColorFilter.tint(if (active) Color(0xFF07120D) else TextMuted),
                        modifier = Modifier.size(20.dp),
                    )
                    BasicText(
                        text = tab.label,
                        style = TextStyle(
                            color = if (active) Color(0xFF07120D) else TextMuted,
                            fontSize = 10.sp,
                            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun OrtBottomItem(
    tab: AppTab,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val inset by animateDpAsState(if (active) 3.dp else 5.dp, tween(160), label = "itemInset")
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = modifier
            .height(52.dp)
            .padding(horizontal = 2.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (active) Jade else Color.Transparent)
            .clickable(
                interactionSource = interaction,
                indication = androidx.compose.foundation.LocalIndication.current,
                onClick = onClick,
            )
            .padding(vertical = inset),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(contentAlignment = Alignment.Center) {
            androidx.compose.foundation.Image(
                painter = rememberVectorPainter(tab.icon()),
                contentDescription = tab.label,
                colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                    if (active) Color(0xFF07120D) else TextMuted
                ),
                modifier = Modifier.size(21.dp),
            )
        }
        Spacer(Modifier.height(2.dp))
        BasicText(
            text = tab.label,
            style = TextStyle(
                color = if (active) Color(0xFF07120D) else TextMuted,
                fontSize = 10.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                letterSpacing = 0.2.sp,
            ),
        )
    }
}
