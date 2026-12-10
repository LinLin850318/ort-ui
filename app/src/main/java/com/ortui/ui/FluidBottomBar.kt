package com.ortui.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.ui.liquid.backdrop.Backdrop
import com.ortui.ui.liquid.backdrop.isRenderEffectSupported
import com.ortui.ui.liquid.tabs.LiquidBottomTab
import com.ortui.ui.liquid.tabs.LiquidBottomTabs
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalLayoutDirection

/**
 * The bottom bar of My Tools, used as-is: the same liquid-glass engine, the same 78 dp bar,
 * the same 16 dp / 6 dp insets, the same pill that follows the finger with damping and
 * refracts the page behind it. Only the tab set differs — ORT-UI has five.
 */
@Composable
fun FluidBottomBar(
    backdrop: Backdrop,
    selected: AppTab,
    onSelect: (AppTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabs = AppTab.entries
    val dark = LocalOrtPalette.current.dark
    val surfaceAlpha = if (isRenderEffectSupported()) {
        if (dark) 0.58f else 0.52f
    } else {
        0.96f
    }
    val selectedTint by animateColorAsState(
        targetValue = Jade,
        animationSpec = tween(180, easing = LinearEasing),
        label = "selectedTint",
    )
    val unselectedTint by animateColorAsState(
        targetValue = TextMuted,
        animationSpec = tween(180, easing = LinearEasing),
        label = "unselectedTint",
    )

    LiquidBottomTabs(
        selectedTabIndex = { selected.ordinal },
        onTabSelected = { index -> tabs.getOrNull(index)?.let(onSelect) },
        backdrop = backdrop,
        tabsCount = tabs.size,
        containerColor = InkRaised.copy(alpha = surfaceAlpha),
        accentColor = Jade,
        isLightTheme = !dark,
        blurRadius = if (android.os.Build.VERSION.SDK_INT >= 36) 14.dp else 10.dp,
        modifier = modifier.fillMaxWidth().height(78.dp).padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        tabs.forEach { tab ->
            val active = tab == selected
            LiquidBottomTab(onClick = { if (!active) onSelect(tab) }, selected = active) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Image(
                        painter = androidx.compose.ui.graphics.vector.rememberVectorPainter(tab.icon()),
                        contentDescription = tab.label,
                        modifier = Modifier.size(22.dp),
                        colorFilter = ColorFilter.tint(if (active) selectedTint else unselectedTint),
                    )
                    BasicText(
                        tab.label,
                        maxLines = 1,
                        style = TextStyle(
                            color = if (active) selectedTint else unselectedTint,
                            fontSize = 10.sp,
                            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                        ),
                    )
                }
            }
        }
    }
}
