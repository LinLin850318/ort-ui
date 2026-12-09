package com.ortui.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.itos.coui.theme.CouiColorScheme
import com.itos.coui.theme.CouiTheme

/** ColorOS 17 jade accent with the terminal green MyLog already used for logs. */
val Jade = Color(0xFF3DE8B0)
val JadeDeep = Color(0xFF0B6B55)
val Ink = Color(0xFF07090B)
val InkRaised = Color(0xFF101317)
val InkCard = Color(0xFF15191E)
val InkLine = Color(0xFF252B31)
val TextMain = Color(0xFFF2F5F4)
val TextMuted = Color(0xFF8B969D)

val OrtDarkScheme = CouiColorScheme(
    accent = Jade,
    onAccent = Color(0xFF001A12),
    surface = InkRaised,
    container = InkCard,
    onSurface = TextMain,
    onSurfaceVariant = TextMuted,
    outlineVariant = InkLine,
    accentOnSurface = Jade,
    menuSurface = Color(0xFF1A1F24),
    checkboxAccent = Jade,
    menuCheckboxAccent = Jade,
    background = Ink,
    card = InkCard
)

@Composable
fun OrtTheme(content: @Composable () -> Unit) {
    CouiTheme(darkTheme = true, colorScheme = OrtDarkScheme, content = content)
}

/**
 * OS-style ambient light. It is intentionally low contrast so the dock and
 * cards stay readable on OLED panels.
 */
@Composable
fun OrtBackdrop() {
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
                colors = listOf(Color(0x263DE8B0), Color(0x080A2B24), Color.Transparent),
                center = Offset(size.width * (0.15f + drift * 0.08f), -size.height * 0.05f),
                radius = size.width * 0.95f
            )
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(Color(0x1A4C8DFF), Color(0x06071220), Color.Transparent),
                center = Offset(size.width * (0.92f - drift * 0.06f), size.height * 0.72f),
                radius = size.width * 0.9f
            )
        )
        val line = Color.White.copy(alpha = 0.018f)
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
    val shape = RoundedCornerShape(26.dp)
    Box(
        modifier
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(
                        Color(0xFF191E24).copy(alpha = 0.94f),
                        Color(0xFF101419).copy(alpha = 0.96f)
                    )
                )
            )
            .border(1.dp, Color.White.copy(alpha = 0.055f), shape)
    ) {
        if (accent != Color.Transparent) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            listOf(accent.copy(alpha = 0.10f), Color.Transparent),
                            radius = 520f
                        )
                    )
            )
        }
        Box(Modifier.padding(18.dp)) { content() }
    }
}
