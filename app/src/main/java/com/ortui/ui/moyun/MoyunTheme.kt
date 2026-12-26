package com.ortui.ui.moyun

import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class ThemeMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
}

object ThemeState {
    private const val PREFS = "toolbox_ui"
    private const val KEY = "theme_mode_v2"
    private var loaded = false

    var mode by mutableStateOf(ThemeMode.SYSTEM)
        private set

    fun load(context: Context) {
        if (loaded) return
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        mode = runCatching { ThemeMode.valueOf(raw ?: "") }.getOrDefault(ThemeMode.SYSTEM)
        loaded = true
    }

    fun set(context: Context, next: ThemeMode) {
        mode = next
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, next.name).apply()
    }
}

// 基底沿用 COUI 的浅灰底、白色圆角卡与轻描边；主色改成墨云的松石青，与默认蓝色分开。
val MoyunTeal = Color(0xFF0B7A70)
val MoyunTealDark = Color(0xFF5FD3C4)
val MoyunBlue = Color(0xFF2F6BDB)
val MoyunAmber = Color(0xFFC47A18)

val Signal = MoyunTealDark
val Copper = MoyunAmber
val Ice = Color(0xFF8AB4FF)
val Mint = MoyunTeal
val Amber = MoyunAmber
val Violet = Color(0xFF7A6BE8)

internal val MoyunDarkColors = darkColorScheme(
    primary = MoyunTealDark,
    onPrimary = Color(0xFF00312B),
    primaryContainer = Color(0xFF10423D),
    onPrimaryContainer = Color(0xFFBDF4EC),
    secondary = Color(0xFF9CC3FF),
    onSecondary = Color(0xFF10243F),
    secondaryContainer = Color(0xFF213A5B),
    onSecondaryContainer = Color(0xFFD8E6FF),
    tertiary = Color(0xFFF0BF74),
    onTertiary = Color(0xFF3B2700),
    background = Color(0xFF0D0F12),
    onBackground = Color(0xFFE9EDF0),
    surface = Color(0xFF0D0F12),
    onSurface = Color(0xFFE9EDF0),
    surfaceVariant = Color(0xFF1A1F24),
    onSurfaceVariant = Color(0xFF98A2AB),
    surfaceContainerLowest = Color(0xFF080A0C),
    surfaceContainerLow = Color(0xFF13171B),
    surfaceContainer = Color(0xFF181D22),
    surfaceContainerHigh = Color(0xFF20262C),
    surfaceContainerHighest = Color(0xFF2A3138),
    outline = Color(0xFF6D7882),
    outlineVariant = Color(0xFF2C343B),
    error = Color(0xFFFF8E86),
    onError = Color(0xFF400C08),
)

internal val MoyunLightColors = lightColorScheme(
    primary = MoyunTeal,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCFF4EE),
    onPrimaryContainer = Color(0xFF003731),
    secondary = MoyunBlue,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE7FF),
    onSecondaryContainer = Color(0xFF0B2A57),
    tertiary = MoyunAmber,
    onTertiary = Color.White,
    background = Color(0xFFF2F4F6),
    onBackground = Color(0xFF111418),
    surface = Color(0xFFF2F4F6),
    onSurface = Color(0xFF111418),
    surfaceVariant = Color(0xFFE7EBEF),
    onSurfaceVariant = Color(0xFF5C6672),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8FAFB),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFEFF2F4),
    surfaceContainerHighest = Color(0xFFE2E7EA),
    outline = Color(0xFF7A8591),
    outlineVariant = Color(0xFFD6DDE3),
    error = Color(0xFFB3261E),
    onError = Color.White,
)

internal val MoyunShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

internal val MoyunTypography = Typography(
    displaySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 32.sp, letterSpacing = (-0.6).sp, lineHeight = 38.sp),
    headlineLarge = TextStyle(fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 30.sp),
    headlineSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 21.sp),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 18.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 13.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 11.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 10.sp),
)

@Composable
fun isMoyunDark(): Boolean = when (ThemeState.mode) {
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
}

@Composable
private fun motionScheme(base: ColorScheme, api37: Boolean): ColorScheme {
    val spec = tween<Color>(if (api37) 320 else 160)
    val primary by animateColorAsState(base.primary, spec, label = "primary")
    val background by animateColorAsState(base.background, spec, label = "background")
    val surface by animateColorAsState(base.surface, spec, label = "surface")
    return base.copy(primary = primary, background = background, surface = surface)
}

@Composable
fun ToolboxTheme(
    darkTheme: Boolean = isMoyunDark(),
    content: @Composable () -> Unit,
) {
    val api37 = android.os.Build.VERSION.SDK_INT >= 37
    val base = if (darkTheme) MoyunDarkColors else MoyunLightColors
    MaterialTheme(
        colorScheme = motionScheme(base, api37),
        shapes = MoyunShapes,
        typography = MoyunTypography,
        content = content,
    )
}
