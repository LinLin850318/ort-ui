// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.ortui.ui.moyun.MoyunDarkColors
import com.ortui.ui.moyun.MoyunLightColors
import com.ortui.ui.moyun.MoyunShapes
import com.ortui.ui.moyun.MoyunTypography

/**
 * 配色方案：换了 UI 这一层之后，颜色不再是散落在各个页面里的十六进制常量，
 * 而是一个"种子色 → 完整 ColorScheme"的推导链。
 *
 * 好处很直接：换主题只换一个种子色，卡片、按钮、描边、文字对比度一起跟着变，
 * 不会再出现某个页面的字压在浅底上看不清这种问题。
 */
enum class Palette(val label: String, val seed: Long) {
    DYNAMIC("跟随壁纸", 0L),
    JADE("青玉", 0xFF3FA98E),
    OLIVE("橄榄", 0xFF7E8C3A),
    VELVET("丝绒", 0xFF9C6ADE),
    MIST("晨雾", 0xFF6E8FB0),
    GLACIER("冰川", 0xFF3E88C7),
    DUSK("暮色", 0xFFB4626E),
    TITANIUM("钛灰", 0xFF6E7681),
    FOREST("深林", 0xFF3C7A4E),
    CUSTOM("自定义", 0L);

    companion object {
        fun of(name: String?): Palette = entries.firstOrNull { it.name == name } ?: JADE
    }
}

// ---- 颜色推导：HSL 比 RGB 好调，只动明度和饱和度就能得到一整条色阶 ----

/**
 * 自己实现 HSL：Android 只给了 colorToHSV / HSVToColor，没有 HSL，而 HSL 的"明度"
 * 才是真正线性的亮度轴（HSV 的 V 在亮部会挤在一起），配色推导要的是后者。
 * 色相 h 用度 0–360，饱和度 s 与明度 l 用 0–1。
 */
fun Color.hsl(): FloatArray {
    val r = red
    val g = green
    val b = blue
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val l = (max + min) / 2f
    val d = max - min
    if (d < 1e-6f) return floatArrayOf(0f, 0f, l)
    val s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
    val h = when (max) {
        r -> (g - b) / d + if (g < b) 6f else 0f
        g -> (b - r) / d + 2f
        else -> (r - g) / d + 4f
    } * 60f
    return floatArrayOf(h, s, l)
}

fun hslColor(h: Float, s: Float, l: Float): Color {
    val hh = (((h % 360f) + 360f) % 360f) / 360f
    val ss = s.coerceIn(0f, 1f)
    val ll = l.coerceIn(0f, 1f)
    if (ss < 1e-6f) return Color(ll, ll, ll)
    val q = if (ll < 0.5f) ll * (1f + ss) else ll + ss - ll * ss
    val p = 2f * ll - q
    fun ch(t0: Float): Float {
        var t = t0
        if (t < 0f) t += 1f
        if (t > 1f) t -= 1f
        return when {
            t < 1f / 6f -> p + (q - p) * 6f * t
            t < 0.5f -> q
            t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
            else -> p
        }
    }
    return Color(ch(hh + 1f / 3f), ch(hh), ch(hh - 1f / 3f))
}

/** 同色相、同饱和度，只改明度：用来生成 primary / primaryContainer 那一串。 */
private fun Color.tone(l: Float, sScale: Float = 1f): Color {
    val a = hsl()
    return hslColor(a[0], a[1] * sScale, l)
}

/** 中性表面：保留一丝种子色的色相，但饱和度压到很低，看起来才像"白纸"而不是"带色的纸"。 */
private fun Color.neutral(l: Float, s: Float = 0.05f): Color {
    val a = hsl()
    return hslColor(a[0], s, l)
}

fun lightScheme(seed: Color): ColorScheme = lightColorScheme(
    primary = seed.tone(0.42f),
    onPrimary = Color.White,
    primaryContainer = seed.tone(0.90f, 0.7f),
    onPrimaryContainer = seed.tone(0.22f),
    inversePrimary = seed.tone(0.78f),
    secondary = seed.tone(0.48f, 0.45f),
    onSecondary = Color.White,
    secondaryContainer = seed.tone(0.92f, 0.5f),
    onSecondaryContainer = seed.tone(0.24f),
    tertiary = hslColor(seed.hsl()[0] + 24f, seed.hsl()[1] * 0.7f, 0.48f),
    onTertiary = Color.White,
    tertiaryContainer = seed.tone(0.92f, 0.45f),
    onTertiaryContainer = seed.tone(0.24f),
    background = seed.neutral(0.985f, 0.015f),
    onBackground = seed.neutral(0.12f, 0.08f),
    surface = seed.neutral(0.985f, 0.015f),
    onSurface = seed.neutral(0.11f, 0.08f),
    surfaceVariant = seed.neutral(0.93f, 0.04f),
    onSurfaceVariant = seed.neutral(0.34f, 0.06f),
    surfaceDim = seed.neutral(0.86f, 0.05f),
    surfaceBright = seed.neutral(1f, 0.01f),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = seed.neutral(0.965f, 0.03f),
    surfaceContainer = seed.neutral(0.945f, 0.035f),
    surfaceContainerHigh = seed.neutral(0.92f, 0.04f),
    surfaceContainerHighest = seed.neutral(0.895f, 0.045f),
    inverseSurface = seed.neutral(0.22f, 0.06f),
    inverseOnSurface = seed.neutral(0.95f, 0.02f),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    outline = seed.neutral(0.55f, 0.08f),
    outlineVariant = seed.neutral(0.82f, 0.05f),
    scrim = Color.Black,
    surfaceTint = seed.tone(0.42f)
)

fun darkScheme(seed: Color): ColorScheme = darkColorScheme(
    primary = seed.tone(0.80f, 0.75f),
    onPrimary = seed.tone(0.18f),
    primaryContainer = seed.tone(0.32f, 0.75f),
    onPrimaryContainer = seed.tone(0.90f, 0.5f),
    inversePrimary = seed.tone(0.45f),
    secondary = seed.tone(0.78f, 0.35f),
    onSecondary = seed.tone(0.16f),
    secondaryContainer = seed.tone(0.30f, 0.35f),
    onSecondaryContainer = seed.tone(0.90f, 0.3f),
    tertiary = seed.tone(0.76f, 0.5f),
    onTertiary = seed.tone(0.16f),
    tertiaryContainer = seed.tone(0.30f, 0.4f),
    onTertiaryContainer = seed.tone(0.90f, 0.3f),
    background = seed.neutral(0.075f, 0.03f),
    onBackground = seed.neutral(0.92f, 0.03f),
    surface = seed.neutral(0.075f, 0.03f),
    onSurface = seed.neutral(0.93f, 0.03f),
    surfaceVariant = seed.neutral(0.20f, 0.04f),
    onSurfaceVariant = seed.neutral(0.72f, 0.04f),
    surfaceDim = seed.neutral(0.06f, 0.03f),
    surfaceBright = seed.neutral(0.24f, 0.04f),
    surfaceContainerLowest = seed.neutral(0.05f, 0.03f),
    surfaceContainerLow = seed.neutral(0.105f, 0.035f),
    surfaceContainer = seed.neutral(0.13f, 0.035f),
    surfaceContainerHigh = seed.neutral(0.165f, 0.04f),
    surfaceContainerHighest = seed.neutral(0.20f, 0.045f),
    inverseSurface = seed.neutral(0.92f, 0.03f),
    inverseOnSurface = seed.neutral(0.16f, 0.04f),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC),
    outline = seed.neutral(0.52f, 0.05f),
    outlineVariant = seed.neutral(0.28f, 0.04f),
    scrim = Color.Black,
    surfaceTint = seed.tone(0.80f, 0.75f)
)

/**
 * 全站主题：改成墨云工具箱（MoYun-Toolbox）那一套完整方案 —— 固定色板、统一圆角阶梯、
 * 统一字阶，外加换主题时的颜色补间。
 *
 * 之前是"种子色推导整条色阶"，好处是任意配色都能自洽，坏处是每换一个种子色，卡片、
 * 描边、按钮的对比关系都要重新对一遍，页面里几处压字看不清就是这么来的。现在色板是
 * 定值，界面在浅色/深色下都有唯一正确答案。
 *
 * [palette] / [custom] 仍然接收：默认档就是墨云定色板，其余种子色继续按旧推导链生成，
 * 设置页里换配色依然是真的会换，选回默认就回到墨云。
 */
@Composable
fun YouGuestTheme(
    mode: Int,
    palette: Palette,
    custom: Color,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (mode) {
        1 -> false
        2 -> true
        else -> systemDark
    }
    // 默认那档（青玉 / 跟随壁纸）走墨云定色板；其余种子色仍按 HSL 推导整条色阶，
    // 这样设置页的配色选择不是摆设 —— 选墨云外的颜色是真的会换，选回来就回到墨云。
    val scheme: ColorScheme = when (palette) {
        Palette.JADE, Palette.DYNAMIC -> if (dark) MoyunDarkColors else MoyunLightColors
        Palette.CUSTOM -> if (dark) darkScheme(custom) else lightScheme(custom)
        else -> if (dark) darkScheme(Color(palette.seed)) else lightScheme(Color(palette.seed))
    }
    MaterialTheme(
        colorScheme = scheme,
        shapes = MoyunShapes,
        typography = MoyunTypography,
        content = content,
    )
}
