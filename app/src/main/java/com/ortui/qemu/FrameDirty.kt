// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

/**
 * 帧缓冲的脏矩形。
 *
 * RFB 一次只更新屏幕的一小块（光标、一行文字、一个按钮），整帧重传既费 CPU 又费带宽。
 * 这里把连续的几次更新并成一个矩形，GL 那边只上传这一块。矩形取并集而不是列表，
 * 是因为一帧里通常只有几个相邻区域在动，并集通常还是很小；真出现分散更新时，
 * 并集退化成接近整帧，也只是回到原来的代价。
 */
class FrameDirty {

    data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val isEmpty: Boolean get() = width <= 0 || height <= 0
    }

    private var left = 0
    private var top = 0
    private var right = 0
    private var bottom = 0
    private var pending = false

    /** 标记一块区域。超出 [frameWidth]×[frameHeight] 的部分会被裁掉。 */
    fun add(x: Int, y: Int, width: Int, height: Int, frameWidth: Int, frameHeight: Int) {
        if (width <= 0 || height <= 0 || frameWidth <= 0 || frameHeight <= 0) return
        val l = x.coerceIn(0, frameWidth)
        val t = y.coerceIn(0, frameHeight)
        val r = (x + width).coerceIn(0, frameWidth)
        val b = (y + height).coerceIn(0, frameHeight)
        if (r <= l || b <= t) return
        if (!pending) {
            left = l; top = t; right = r; bottom = b; pending = true
        } else {
            if (l < left) left = l
            if (t < top) top = t
            if (r > right) right = r
            if (b > bottom) bottom = b
        }
    }

    /** 标整帧（重建纹理、切换画面尺寸时用）。 */
    fun addAll(frameWidth: Int, frameHeight: Int) = add(0, 0, frameWidth, frameHeight, frameWidth, frameHeight)

    /** 取走当前并集并清空；没有更新返回 null。 */
    fun take(): Rect? {
        if (!pending) return null
        pending = false
        return Rect(left, top, right, bottom)
    }

    fun clear() {
        pending = false
    }
}
