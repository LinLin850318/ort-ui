// Adapted from SideKey / Kyant Backdrop for ShizukuNext; modified namespace and compatibility.
package com.ortui.ui.moyun.liquid.tabs

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import android.os.Build
import androidx.compose.ui.util.fastRoundToInt
import com.ortui.ui.moyun.liquid.backdrop.Backdrop
import com.ortui.ui.moyun.liquid.backdrop.backdrops.layerBackdrop
import com.ortui.ui.moyun.liquid.backdrop.backdrops.rememberCombinedBackdrop
import com.ortui.ui.moyun.liquid.backdrop.backdrops.rememberLayerBackdrop
import com.ortui.ui.moyun.liquid.tabs.utils.DampedDragAnimation
import com.ortui.ui.moyun.liquid.tabs.utils.InteractiveHighlight
import com.ortui.ui.moyun.liquid.backdrop.drawBackdrop
import com.ortui.ui.moyun.liquid.backdrop.effects.blur
import com.ortui.ui.moyun.liquid.backdrop.effects.lens
import com.ortui.ui.moyun.liquid.backdrop.effects.vibrancy
import com.ortui.ui.moyun.liquid.backdrop.highlight.Highlight
import com.ortui.ui.moyun.liquid.backdrop.shadow.InnerShadow
import com.ortui.ui.moyun.liquid.backdrop.shadow.Shadow
import androidx.compose.foundation.shape.RoundedCornerShape
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

@Composable
fun LiquidBottomTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (index: Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Transparent,
    accentColor: Color = Color.Unspecified,
    isLightTheme: Boolean = !isSystemInDarkTheme(),
    blurRadius: Dp = 8.dp,
    content: @Composable RowScope.() -> Unit
) {
    require(tabsCount > 0)
    val onSelected = rememberUpdatedState(onTabSelected)
    val tabsBackdrop = rememberLayerBackdrop()
    // ── 关键修复①：选中同步链断裂（点击后指示药丸不动 / 停在错误槽位）──────────
    // 调用方（MoyunLiquidNavBar）每次重组都会生成新的 selectedTabIndex lambda
    // （捕获了新的 selectedIndex）。旧实现把它直接当 remember key：
    //   a) `remember(selectedTabIndex)` 会重建 currentIndex 状态实例，而仍在运行的
    //      snapshotFlow 观测的是旧实例 → 外部选中变化永远收不到 → 药丸不随点击移动；
    //   b) pointerInput 闭包捕获旧 lambda → 读到过期 index。
    // 现改为：状态实例只创建一次 + 经 rememberUpdatedState 永远读"最新 lambda"。
    val selectedTab = rememberUpdatedState(selectedTabIndex)
    var currentIndex by remember { mutableIntStateOf(selectedTabIndex()) }

    BoxWithConstraints(
        modifier.pointerInput(tabsCount) {
            // 兜底点击：按点击 x 坐标直接定位目标 tab（tab 自身 clickable 是主路径），
            // 与拖动互不冲突（tap 不超过 touch slop，drag 手势不会抢占）。
            // 注意内容 Row 左右各有 4dp padding，必须先扣除再算槽位，
            // 否则每个 tab 末尾 4dp 区域会映射到下一个 tab（点击错位一格）。
            detectTapGestures { offset ->
                val tw = (size.width - 8f.dp.toPx()) / tabsCount
                val target = ((offset.x - 4f.dp.toPx()) / tw).toInt().coerceIn(0, tabsCount - 1)
                if (target != selectedTab.value()) onSelected.value(target)
            }
        },
        contentAlignment = Alignment.CenterStart
    ) {
        val density = LocalDensity.current
        val tabWidth = with(density) {
            (constraints.maxWidth.toFloat() - 8f.dp.toPx()) / tabsCount
        }

        val offsetAnimation = remember { Animatable(0f) }
        val panelOffset by remember(density, constraints.maxWidth) {
            derivedStateOf {
                val fraction = (offsetAnimation.value / constraints.maxWidth).fastCoerceIn(-1f, 1f)
                with(density) {
                    4f.dp.toPx() * fraction.sign * EaseOut.transform(abs(fraction))
                }
            }
        }

        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val animationScope = rememberCoroutineScope()
        val dampedDragAnimation = remember(animationScope, tabWidth, tabsCount, isLtr) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = selectedTab.value().toFloat(),
                valueRange = 0f..(tabsCount - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = 1f,
                onDragStarted = {},
                onDragStopped = {
                    // 注意：此处必须走 Int 版 coerceIn。fastCoerceIn 只有 Float/Double 重载，
                    // 传 Int 实参会被推断成 Double，使 targetIndex 变 Double 并在下文连锁报错
                    // （currentIndex: Int 赋值失败、onSelected.value(Int) 类型不匹配）。
                    // 第 128 行的 fastCoerceIn(0f, ...) 写法是正确的，不要跟着改。
                    val targetIndex = targetValue.fastRoundToInt().coerceIn(0, tabsCount - 1)
                    currentIndex = targetIndex
                    if (targetIndex != selectedTab.value()) onSelected.value(targetIndex)
                    animateToValue(targetIndex.toFloat())
                    animationScope.launch {
                        offsetAnimation.animateTo(
                            0f,
                            spring(1f, 300f, 0.5f)
                        )
                    }
                },
                onDrag = { _, dragAmount ->
                    updateValue(
                        (targetValue + dragAmount.x / tabWidth * if (isLtr) 1f else -1f)
                            .fastCoerceIn(0f, (tabsCount - 1).toFloat())
                    )
                    animationScope.launch {
                        offsetAnimation.snapTo(offsetAnimation.value + dragAmount.x)
                    }
                }
            )
        }
        // ── 关键修复②：外部 selectedIndex 是唯一事实源 ─────────────────────────
        // 以"最新 lambda 的返回值"为流：变化时同步 currentIndex 并驱动指示器动画。
        // 旧实现是两个 effect（一个 keyed 在 lambda 实例上、一个观测旧 State 实例），
        // lambda 换实例后链条断裂 → 点击切换 tab 后药丸位置不改变。
        // 守卫 `index != currentIndex`：初始发射与拖动回写（onDragStopped 已设
        // currentIndex 并自行动画）都会被跳过，避免重复动画。
        LaunchedEffect(dampedDragAnimation) {
            snapshotFlow { selectedTab.value() }
                .collectLatest { index ->
                    if (index != currentIndex) {
                        currentIndex = index
                        dampedDragAnimation.animateToValue(index.toFloat())
                    }
                }
        }

        val api36Full = Build.VERSION.SDK_INT >= 36
        val interactiveHighlight = remember(animationScope, dampedDragAnimation, tabWidth, isLtr) {
            InteractiveHighlight(
                animationScope = animationScope,
                position = { size, offset ->
                    Offset(
                        if (isLtr) (dampedDragAnimation.value + 0.5f) * tabWidth + panelOffset
                        else size.width - (dampedDragAnimation.value + 0.5f) * tabWidth + panelOffset,
                        size.height / 2f
                    )
                }
            )
        }

        Row(
            Modifier
                .graphicsLayer {
                    translationX = panelOffset
                }
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { RoundedCornerShape(50) },
                    effects = {
                        vibrancy()
                        blur(blurRadius.toPx())
                        if (api36Full) {
                            // API 36+：外框也参与折射，并开启色散与深度，形成完整液态玻璃
                            lens(
                                26f.dp.toPx(),
                                18f.dp.toPx(),
                                depthEffect = true,
                                chromaticAberration = true
                            )
                        } else {
                            lens(24f.dp.toPx(), 24f.dp.toPx())
                        }
                    },
                    onDrawSurface = { drawRect(containerColor) }
                )
                .then(interactiveHighlight.modifier)
                .height(64f.dp)
                .fillMaxWidth()
                .padding(4f.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )

        CompositionLocalProvider(
            LocalLiquidBottomTabScale provides { 1f }
        ) {
            Row(
                Modifier
                    .clearAndSetSemantics {}
                    .alpha(0f)
                    .layerBackdrop(tabsBackdrop)
                    .graphicsLayer {
                        translationX = panelOffset
                    }
                    .drawBackdrop(
                        backdrop = backdrop,
                        shape = { RoundedCornerShape(50) },
                        effects = {
                            val progress = dampedDragAnimation.pressProgress
                            vibrancy()
                            blur(blurRadius.toPx())
                            lens(
                                24f.dp.toPx() * progress,
                                24f.dp.toPx() * progress,
                                depthEffect = api36Full,
                                chromaticAberration = api36Full
                            )
                        },
                        highlight = {
                            val progress = dampedDragAnimation.pressProgress
                            Highlight.Default.copy(alpha = progress)
                        },
                        onDrawSurface = { drawRect(containerColor) }
                    )
                    .then(interactiveHighlight.modifier)
                    .height(56f.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 4f.dp)
                    .drawWithContent {
                        drawIntoCanvas { canvas ->
                            canvas.saveLayer(Rect(Offset.Zero, size), Paint().apply {
                                colorFilter = ColorFilter.tint(accentColor)
                            })
                            drawContent()
                            canvas.restore()
                        }
                    },
                verticalAlignment = Alignment.CenterVertically,
                content = content
            )
        }

        Box(
            Modifier
                .padding(horizontal = 4f.dp)
                .graphicsLayer {
                    translationX =
                        if (isLtr) dampedDragAnimation.value * tabWidth + panelOffset
                        else size.width - (dampedDragAnimation.value + 1f) * tabWidth + panelOffset
                }
                .then(interactiveHighlight.gestureModifier)
                .then(dampedDragAnimation.modifier)
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(backdrop, tabsBackdrop),
                    shape = { RoundedCornerShape(50) },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        lens(
                            10f.dp.toPx() * progress,
                            14f.dp.toPx() * progress,
                            depthEffect = api36Full,
                            chromaticAberration = true
                        )
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        Highlight.Default.copy(alpha = progress)
                    },
                    shadow = {
                        val progress = dampedDragAnimation.pressProgress
                        Shadow(alpha = progress)
                    },
                    innerShadow = {
                        val progress = dampedDragAnimation.pressProgress
                        InnerShadow(
                            radius = 8f.dp * progress,
                            alpha = progress
                        )
                    },
                     onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        drawRect(
                            if (isLightTheme) Color.Black.copy(0.1f)
                            else Color.White.copy(0.1f),
                            alpha = 1f - progress
                        )
                        drawRect(Color.Black.copy(alpha = 0.03f * progress))
                    }
                )
                .height(56f.dp)
                .fillMaxWidth(1f / tabsCount)
        )
    }
}
