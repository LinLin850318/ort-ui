@file:Suppress("DEPRECATION_ERROR")

// Adapted from SideKey / Kyant Backdrop for ShizukuNext; modified namespace and compatibility.
package com.ortui.ui.liquid.backdrop.internal

import android.graphics.BlurMaskFilter
import androidx.compose.ui.graphics.Paint
import com.ortui.ui.liquid.backdrop.RuntimeShader
import com.ortui.ui.liquid.backdrop.asAndroidRuntimeShader

internal fun Paint.blur(radius: Float) {
    this.asFrameworkPaint().maskFilter =
        if (radius > 0f) BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL)
        else null
}

internal fun Paint.setRuntimeShader(runtimeShader: RuntimeShader?) {
    this.asFrameworkPaint().shader = runtimeShader?.asAndroidRuntimeShader()
}
