// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.itos.coui.theme.CouiColorScheme
import com.itos.coui.theme.CouiTheme

/** Every colour the UI draws with. Two instances: dark (OLED) and light (daylight). */
data class OrtPalette(
    val dark: Boolean,
    val accent: Color,
    val background: Color,
    val surface: Color,
    val card: Color,
    val line: Color,
    val textMain: Color,
    val textMuted: Color,
    val panelTop: Color,
    val panelBottom: Color,
    val panelLine: Color,
    val backdropA: Color,
    val backdropB: Color,
    val scanline: Color
)

val DarkPalette = OrtPalette(
    dark = true,
    accent = Color(0xFF7DD3FC),
    background = Color(0xFF061018),
    surface = Color(0xFF0E131B),
    card = Color(0xFF121924),
    line = Color(0xFF222B38),
    textMain = Color(0xFFF2F6FC),
    textMuted = Color(0xFF8A98AB),
    panelTop = Color(0xFF161E29),
    panelBottom = Color(0xFF0E141D),
    panelLine = Color(0x0EFFFFFF),
    backdropA = Color(0x267DD3FC),
    backdropB = Color(0x1A5EC8F0),
    scanline = Color(0x05FFFFFF)
)

val LightPalette = OrtPalette(
    dark = false,
    accent = Color(0xFF2AA7DB),
    background = Color(0xFFF2F8FC),
    surface = Color(0xFFFFFFFF),
    card = Color(0xFFFFFFFF),
    line = Color(0xFFDCE4EF),
    textMain = Color(0xFF0E141C),
    textMuted = Color(0xFF5A6779),
    panelTop = Color(0xFFFFFFFF),
    panelBottom = Color(0xFFF0F4FA),
    panelLine = Color(0x14000000),
    backdropA = Color(0x1F2AA7DB),
    backdropB = Color(0x1450BDE8),
    scanline = Color(0x08000000)
)

val LocalOrtPalette = staticCompositionLocalOf { DarkPalette }

/** Set by the settings toggle; null follows the system. */
val LocalOrtDarkTheme = staticCompositionLocalOf<Boolean?> { null }

// Palette-backed colours. Each is read inside composition, so a light/dark switch
// re-renders every caller; the raw constants below stay for the COUI scheme tables.
val Jade: Color @Composable @ReadOnlyComposable get() = LocalOrtPalette.current.accent
val JadeDeep: Color @Composable @ReadOnlyComposable get() = if (LocalOrtPalette.current.dark) Color(0xFF1E6E8C) else Color(0xFF1E7FA8)
val Ink: Color @Composable @ReadOnlyComposable get() = LocalOrtPalette.current.background
val InkRaised: Color @Composable @ReadOnlyComposable get() = LocalOrtPalette.current.surface
val InkCard: Color @Composable @ReadOnlyComposable get() = LocalOrtPalette.current.card
val InkLine: Color @Composable @ReadOnlyComposable get() = LocalOrtPalette.current.line
val TextMain: Color @Composable @ReadOnlyComposable get() = LocalOrtPalette.current.textMain
val TextMuted: Color @Composable @ReadOnlyComposable get() = LocalOrtPalette.current.textMuted

private val DarkScheme = CouiColorScheme(
    accent = DarkPalette.accent,
    onAccent = Color(0xFF001A12),
    surface = DarkPalette.surface,
    container = DarkPalette.card,
    onSurface = DarkPalette.textMain,
    onSurfaceVariant = DarkPalette.textMuted,
    outlineVariant = DarkPalette.line,
    accentOnSurface = DarkPalette.accent,
    menuSurface = Color(0xFF151D28),
    checkboxAccent = DarkPalette.accent,
    menuCheckboxAccent = DarkPalette.accent,
    background = DarkPalette.background,
    card = DarkPalette.card
)

private val LightScheme = CouiColorScheme(
    accent = LightPalette.accent,
    onAccent = Color.White,
    surface = LightPalette.surface,
    container = LightPalette.card,
    onSurface = LightPalette.textMain,
    onSurfaceVariant = LightPalette.textMuted,
    outlineVariant = LightPalette.line,
    accentOnSurface = LightPalette.accent,
    menuSurface = Color(0xFFF7FAFF),
    checkboxAccent = LightPalette.accent,
    menuCheckboxAccent = LightPalette.accent,
    background = LightPalette.background,
    card = LightPalette.card
)

@Composable
fun OrtTheme(
    darkTheme: Boolean? = LocalOrtDarkTheme.current,
    content: @Composable () -> Unit
) {
    val dark = darkTheme ?: isSystemInDarkTheme()
    val palette = if (dark) DarkPalette else LightPalette
    CompositionLocalProvider(LocalOrtPalette provides palette) {
        CouiTheme(
            darkTheme = dark,
            colorScheme = if (dark) DarkScheme else LightScheme,
            content = content
        )
    }
}

/**
 * OS-style ambient light. Low contrast in both themes; the light one drops the glow
 * strength so cards keep their contrast on white.
 */
@Composable
fun OrtBackdrop() {
    val palette = LocalOrtPalette.current
    val transition = rememberInfiniteTransition(label = "ambient")
    val drift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(14000), RepeatMode.Reverse),
        label = "drift"
    )
    Canvas(Modifier.fillMaxSize()) {
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(
                    palette.backdropA,
                    if (palette.dark) Color(0x080A1A3A) else Color(0x061668E3),
                    Color.Transparent
                ),
                center = Offset(size.width * (0.15f + drift * 0.08f), -size.height * 0.05f),
                radius = size.width * 0.95f
            )
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(
                    palette.backdropB,
                    if (palette.dark) Color(0x06071220) else Color(0x040C5FD0),
                    Color.Transparent
                ),
                center = Offset(size.width * (0.92f - drift * 0.06f), size.height * 0.72f),
                radius = size.width * 0.9f
            )
        )
        val line = palette.scanline
        var y = 0f
        while (y < size.height) {
            drawLine(line, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
            y += 28f
        }
    }
}

@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    accent: Color = Color.Transparent,
    content: @Composable () -> Unit
) {
    val palette = LocalOrtPalette.current
    val shape = RoundedCornerShape(26.dp)
    Box(
        modifier
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(
                        palette.panelTop.copy(alpha = 0.94f),
                        palette.panelBottom.copy(alpha = 0.96f)
                    )
                )
            )
            .border(1.dp, palette.panelLine, shape)
    ) {
        if (accent != Color.Transparent) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            listOf(accent.copy(alpha = if (palette.dark) 0.10f else 0.07f), Color.Transparent),
                            radius = 520f
                        )
                    )
            )
        }
        Box(Modifier.padding(18.dp)) { content() }
    }
}
