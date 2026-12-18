// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

/**
 * QEMU `screendump` 写出来的 PPM（P6，二进制 RGB）。
 *
 * 与 VNC 无关：这条路不经过 RFB，QEMU 自己把当前显示内容落成文件，
 * 所以 VNC 握手失败、WebView 也起不来时，仍然能拿到画面。
 */
object PpmImage {

    data class Image(val width: Int, val height: Int, val argb: IntArray) {
        fun toArgb8888(): android.graphics.Bitmap =
            android.graphics.Bitmap.createBitmap(argb, width, height, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /** 解析失败返回 null（不是 P6、头不完整、像素不够）。 */
    fun parse(bytes: ByteArray, maxPixels: Int = 64 * 1024 * 1024): Image? {
        var i = 0
        fun skipSpaceAndComments() {
            while (i < bytes.size) {
                val c = bytes[i].toInt().toChar()
                if (c == '#') {
                    while (i < bytes.size && bytes[i].toInt().toChar() != '\n') i++
                } else if (c.isWhitespace()) {
                    i++
                } else {
                    return
                }
            }
        }

        fun readInt(): Int? {
            skipSpaceAndComments()
            var value = 0
            var digits = 0
            while (i < bytes.size) {
                val c = bytes[i].toInt().toChar()
                if (c in '0'..'9') {
                    value = value * 10 + (c - '0')
                    digits++
                    i++
                } else {
                    break
                }
            }
            return if (digits == 0) null else value
        }

        skipSpaceAndComments()
        if (i + 1 >= bytes.size) return null
        if (bytes[i].toInt().toChar() != 'P') return null
        if (bytes[i + 1].toInt().toChar() != '6') return null
        i += 2

        val width = readInt() ?: return null
        val height = readInt() ?: return null
        val maxval = readInt() ?: return null
        if (width <= 0 || height <= 0 || maxval !in 1..255) return null
        if (width.toLong() * height > maxPixels) return null
        // 头与像素之间必须正好一个空白字符。
        if (i >= bytes.size || !bytes[i].toInt().toChar().isWhitespace()) return null
        i++

        val pixels = width.toLong() * height
        if (bytes.size - i < pixels * 3) return null
        val argb = IntArray(pixels.toInt())
        var p = i
        for (n in argb.indices) {
            val r = bytes[p].toInt() and 0xFF
            val g = bytes[p + 1].toInt() and 0xFF
            val b = bytes[p + 2].toInt() and 0xFF
            p += 3
            argb[n] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Image(width, height, argb)
    }
}