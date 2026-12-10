package com.ortui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.theme.CouiTheme
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * COUI bottom capsule with AndroidLiquidGlass's liquid pointer tab:
 * the pointer follows a horizontal drag (spring-smoothed, lens-like scale),
 * snaps to the nearest tab on release, and the item labels stay COUI-only.
 */
@Composable
fun LiquidDock(selected: AppTab, onSelect: (AppTab) -> Unit) {
    val colors = CouiTheme.colorScheme
    val scope = rememberCoroutineScope()
    val pointer = remember { Animatable(selected.ordinal.toFloat()) }
    var pressed by remember { mutableStateOf(false) }

    LaunchedEffect(selected) {
        pointer.animateTo(
            selected.ordinal.toFloat(),
            spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)
        )
    }

    Column(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .height(74.dp)
                .clip(RoundedCornerShape(29.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(
                            colors.container.copy(alpha = 0.88f),
                            colors.background.copy(alpha = 0.92f)
                        )
                    )
                )
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.55f), RoundedCornerShape(29.dp))
                .pointerInput(Unit) {
                    val itemPx = size.width / AppTab.entries.size
                    detectHorizontalDragGestures(
                        onDragStart = { pressed = true },
                        onDragCancel = { pressed = false },
                        onDragEnd = {
                            pressed = false
                            val target = pointer.value.roundToInt()
                                .coerceIn(0, AppTab.entries.lastIndex)
                            scope.launch {
                                pointer.animateTo(
                                    target.toFloat(),
                                    spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow)
                                )
                            }
                            onSelect(AppTab.entries[target])
                        },
                        onHorizontalDrag = { change, amount ->
                            change.consume()
                            scope.launch {
                                pointer.snapTo(
                                    (pointer.value + amount / itemPx)
                                        .coerceIn(0f, AppTab.entries.lastIndex.toFloat())
                                )
                            }
                        }
                    )
                }
        ) {
            val itemWidth = maxWidth / AppTab.entries.size

            // Liquid pointer: a capsule that moves under the labels and stretches while held.
            Box(
                Modifier
                    .offset(x = itemWidth * pointer.value + 6.dp, y = 7.dp)
                    .width(itemWidth - 12.dp)
                    .height(60.dp)
                    .graphicsLayer {
                        val stretch = if (pressed) 1.035f else 1f
                        scaleX = stretch
                        scaleY = if (pressed) 1.01f else 0.98f
                    }
                    .clip(RoundedCornerShape(24.dp))
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                colors.accent.copy(alpha = 0.32f),
                                colors.accent.copy(alpha = 0.16f),
                                Color.White.copy(alpha = 0.025f)
                            )
                        )
                    )
                    .border(1.dp, colors.accent.copy(alpha = 0.55f), RoundedCornerShape(24.dp))
            )

            // Lens highlight travelling with the pointer; no extra state, so it stays cheap.
            Canvas(Modifier.fillMaxWidth().height(74.dp)) {
                val cx = size.width / AppTab.entries.size * pointer.value + size.width / (AppTab.entries.size * 2f)
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color.White.copy(alpha = 0.16f), Color.Transparent),
                        center = Offset(cx, size.height * 0.18f),
                        radius = size.width / AppTab.entries.size * 0.72f
                    ),
                    radius = size.width / AppTab.entries.size * 0.72f,
                    center = Offset(cx, size.height * 0.18f)
                )
            }

            Row(Modifier.fillMaxWidth().height(74.dp)) {
                AppTab.entries.forEach { tab ->
                    val active = tab == selected
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clickable { onSelect(tab) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Image(
                            imageVector = tab.icon(),
                            contentDescription = tab.label,
                            modifier = Modifier
                                .size(if (active) 22.dp else 20.dp)
                                .graphicsLayer {
                                    scaleX = if (active) 1.06f else 1f
                                    scaleY = if (active) 1.06f else 1f
                                    alpha = if (active) 1f else 0.68f
                                },
                            colorFilter = ColorFilter.tint(
                                if (active) colors.onSurface else colors.onSurfaceVariant
                            )
                        )
                        Spacer(Modifier.height(5.dp))
                        BasicText(
                            tab.label,
                            style = TextStyle(
                                color = if (active) colors.onSurface else colors.onSurfaceVariant,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                            )
                        )
                    }
                }
            }
        }
    }
}
