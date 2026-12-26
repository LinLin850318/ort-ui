// Adapted from SideKey / Kyant Backdrop for ShizukuNext; modified namespace and compatibility.
package com.ortui.ui.moyun.liquid.backdrop.effects

import androidx.compose.ui.graphics.RenderEffect
import com.ortui.ui.moyun.liquid.backdrop.BackdropEffectScope
import com.ortui.ui.moyun.liquid.backdrop.RuntimeShader
import com.ortui.ui.moyun.liquid.backdrop.internal.RuntimeShaderEffect
import com.ortui.ui.moyun.liquid.backdrop.internal.chain
import com.ortui.ui.moyun.liquid.backdrop.isRenderEffectSupported
import com.ortui.ui.moyun.liquid.backdrop.isRuntimeShaderSupported
import org.intellij.lang.annotations.Language
import kotlin.contracts.ExperimentalContracts

fun BackdropEffectScope.effect(effect: RenderEffect) {
    if (!isRenderEffectSupported()) return

    renderEffect = renderEffect.chain(effect)
}

@OptIn(ExperimentalContracts::class)
fun BackdropEffectScope.runtimeShaderEffect(
    key: String,
    @Language("AGSL") shaderString: String,
    uniformShaderName: String,
    block: RuntimeShader.() -> Unit
) {
    if (!isRuntimeShaderSupported()) return

    val effect =
        RuntimeShaderEffect(
            runtimeShader = obtainRuntimeShader(key, shaderString).apply(block),
            uniformShaderName = uniformShaderName
        )
    renderEffect = renderEffect.chain(effect)
}
