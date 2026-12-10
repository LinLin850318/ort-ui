package com.ortui.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.theme.CouiTheme

/**
 * The app's only bottom bar, in COUI's own shape: a flat full-width panel in the surface
 * colour, a hairline on top, and five equal items where the selected one carries a filled
 * capsule of the accent tint with its label. No blur, no external glass library, no drag
 * pointer — the tab is the only hit target, so a tap lands on the first frame.
 */
@Composable
fun CouiDock(selected: AppTab, onSelect: (AppTab) -> Unit) {
    val colors = CouiTheme.colorScheme
    val palette = LocalOrtPalette.current

    Column(
        Modifier
            .fillMaxWidth()
            .background(colors.surface.copy(alpha = if (palette.dark) 0.96f else 0.98f))
            .navigationBarsPadding()
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.outlineVariant.copy(alpha = 0.55f))
        )
        Row(
            Modifier
                .fillMaxWidth()
                .height(64.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppTab.entries.forEach { tab ->
                val active = tab == selected
                val scale by animateFloatAsState(
                    targetValue = if (active) 1f else 0.94f,
                    animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessLow),
                    label = "icon"
                )
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(horizontal = 2.dp, vertical = 7.dp)
                        .clip(RoundedCornerShape(15.dp))
                        .background(if (active) colors.accent.copy(alpha = if (palette.dark) 0.16f else 0.12f) else Color.Transparent)
                        .clickable { onSelect(tab) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Image(
                        imageVector = tab.icon(),
                        contentDescription = tab.label,
                        modifier = Modifier
                            .size(23.dp)
                            .graphicsLayer { scaleX = scale; scaleY = scale },
                        colorFilter = ColorFilter.tint(
                            if (active) colors.accent else colors.onSurfaceVariant
                        )
                    )
                    Spacer(Modifier.height(3.dp))
                    BasicText(
                        tab.label,
                        style = TextStyle(
                            color = if (active) colors.accent else colors.onSurfaceVariant,
                            fontSize = 11.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                        )
                    )
                }
            }
        }
    }
}
