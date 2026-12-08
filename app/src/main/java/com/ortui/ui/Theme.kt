package com.ortui.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.itos.coui.theme.CouiColorScheme
import com.itos.coui.theme.CouiTheme

/** 沿用 v1.0 的深色科技感：近黑背景 + 薄荷绿强调色。 */
val OrtDarkScheme = CouiColorScheme(
    accent = Color(0xFF3DE8B0),
    onAccent = Color(0xFF04140E),
    surface = Color(0xFF0E1721),
    container = Color(0xFF16232F),
    onSurface = Color(0xFFEAF2F8),
    onSurfaceVariant = Color(0xFF8A9AAB),
    outlineVariant = Color(0xFF1E2E3C),
    accentOnSurface = Color(0xFF3DE8B0),
    background = Color(0xFF060A0F),
    card = Color(0xFF0E1721)
)

@Composable
fun OrtTheme(content: @Composable () -> Unit) {
    CouiTheme(darkTheme = true, colorScheme = OrtDarkScheme, content = content)
}
