package com.ortui.qemu

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * RFB 3.8 wire format: client messages and server message parsing.
 * Pure JVM (no Android classes) so it can be unit tested with synthetic frames.
 */
object RfbProtocol {

    const val VERSION = "RFB 003.008\n"

    sealed class ServerMessage {
        data class Update(val rects: List<Rect>) : ServerMessage()
        data class ColourMap(val count: Int) : ServerMessage()
        data object Bell : ServerMessage()
        data class CutText(val text: String) : ServerMessage()
    }

    sealed class Rect {
        data class Pixels(
            val x: Int,
            val y: Int,
            val width: Int,
            val height: Int,
            val argb: IntArray
        ) : Rect() {
            override fun equals(other: Any?): Boolean =
                other is Pixels && x == other.x && y == other.y &&
                    width == other.width && height == other.height &&
                    argb.contentEquals(other.argb)

            override fun hashCode(): Int =
                (((x * 31 + y) * 31 + width) * 31 + height) * 31 + argb.contentHashCode()
        }

        data class Copy(
            val x: Int,
            val y: Int,
            val width: Int,
            val height: Int,
            val srcX: Int,
            val srcY: Int
        ) : Rect()

        data class DesktopSize(val width: Int, val height: Int) : Rect()

        /**
         * -239 RichCursor / -240 XCursor 的本地形状。
         * x/y 是 hotspot；argb 为 width*height 的 ARGB_8888 图像。
         */
        data class Cursor(
            val hotspotX: Int,
            val hotspotY: Int,
            val width: Int,
            val height: Int,
            val argb: IntArray,
            val rich: Boolean
        ) : Rect() {
            override fun equals(other: Any?): Boolean =
                other is Cursor && hotspotX == other.hotspotX && hotspotY == other.hotspotY &&
                    width == other.width && height == other.height && argb.contentEquals(other.argb)

            override fun hashCode(): Int =
                (((hotspotX * 31 + hotspotY) * 31 + width) * 31 + height) * 31 + argb.contentHashCode()
        }
    }

    const val ENCODING_RAW = 0
    const val ENCODING_COPY_RECT = 1
    const val ENCODING_DESKTOP_SIZE = -223
    const val ENCODING_RICH_CURSOR = -239
    const val ENCODING_X_CURSOR = -240
    const val ENCODING_EXTENDED_DESKTOP_SIZE = -308

    /** The pixel format the client asks for: 32 bpp, 0x00RRGGBB. */
    fun pixelFormat(): ByteArray = byteArrayOf(
        32, 24, 0, 1, // bpp, depth, big endian, true colour
        0, 255.toByte(), 0, 255.toByte(), 0, 255.toByte(), // max red, green, blue
        16, 8, 0, // shifts
        0, 0, 0
    )

    fun setPixelFormatMessage(): ByteArray = byteArrayOf(0, 0, 0, 0) + pixelFormat()

    fun setEncodingsMessage(encodings: IntArray): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(2)
            out.writeByte(0)
            out.writeShort(encodings.size)
            encodings.forEach { out.writeInt(it) }
        }
        return buffer.toByteArray()
    }

    fun framebufferUpdateRequestMessage(
        incremental: Boolean,
        x: Int,
        y: Int,
        width: Int,
        height: Int
    ): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(3)
            out.writeByte(if (incremental) 1 else 0)
            out.writeShort(x)
            out.writeShort(y)
            out.writeShort(width)
            out.writeShort(height)
        }
        return buffer.toByteArray()
    }

    fun pointerMessage(x: Int, y: Int, buttons: Int): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(5)
            out.writeByte(buttons)
            out.writeShort(x)
            out.writeShort(y)
        }
        return buffer.toByteArray()
    }

    fun keyMessage(keysym: Int, down: Boolean): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(4)
            out.writeByte(if (down) 1 else 0)
            out.writeShort(0)
            out.writeInt(keysym)
        }
        return buffer.toByteArray()
    }

    /** Converts one little-endian 0x00RRGGBB pixel to 0xFFRRGGBB. */
    fun pixelArgb(bytes: ByteArray, offset: Int): Int =
        0xFF000000.toInt() or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            (bytes[offset].toInt() and 0xFF)

    fun readServerMessage(input: DataInputStream): ServerMessage =
        when (val type = input.readUnsignedByte()) {
            0 -> {
                input.readUnsignedByte() // padding
                val rects = input.readUnsignedShort()
                ServerMessage.Update((0 until rects).map { readRect(input) })
            }
            1 -> {
                input.readUnsignedByte()
                val count = input.readUnsignedShort()
                input.skipBytes(count * 6)
                ServerMessage.ColourMap(count)
            }
            2 -> ServerMessage.Bell
            3 -> {
                input.readUnsignedByte()
                val length = input.readInt()
                val bytes = ByteArray(length)
                input.readFully(bytes)
                ServerMessage.CutText(String(bytes, Charsets.ISO_8859_1))
            }
            else -> throw IOException("unknown RFB server message type $type")
        }

    private fun readRect(input: DataInputStream): Rect {
        val x = input.readUnsignedShort()
        val y = input.readUnsignedShort()
        val width = input.readUnsignedShort()
        val height = input.readUnsignedShort()
        return when (val encoding = input.readInt()) {
            0 -> {
                val pixels = IntArray(width * height)
                val row = ByteArray(width * 4)
                for (r in 0 until height) {
                    input.readFully(row)
                    for (c in 0 until width) {
                        pixels[r * width + c] = pixelArgb(row, c * 4)
                    }
                }
                Rect.Pixels(x, y, width, height, pixels)
            }
            1 -> Rect.Copy(
                x, y, width, height,
                input.readUnsignedShort(), input.readUnsignedShort()
            )
            // DesktopSize（-223）没有附加数据；ExtendedDesktopSize（-308）才有。
            ENCODING_DESKTOP_SIZE -> Rect.DesktopSize(width, height)
            ENCODING_RICH_CURSOR -> readRichCursor(input, x, y, width, height)
            ENCODING_X_CURSOR -> readXCursor(input, x, y, width, height)
            ENCODING_EXTENDED_DESKTOP_SIZE -> {
                val screens = input.readUnsignedByte()
                input.readFully(ByteArray(3)) // padding
                input.readFully(ByteArray(screens * 16)) // 每屏 16 字节几何信息
                Rect.DesktopSize(width, height)
            }
            else -> throw IOException("unsupported RFB encoding $encoding")
        }
    }

    /**
     * -239 RichCursor：像素为客户端当前 pixel format（这里固定 BGRX 32bpp），
     * 随后是一张按行字节对齐的 1bpp 透明 mask。
     */
    private fun readRichCursor(
        input: DataInputStream,
        hotspotX: Int,
        hotspotY: Int,
        width: Int,
        height: Int
    ): Rect.Cursor {
        requireCursorSize(width, height, 4)
        val argb = IntArray(width * height)
        val row = ByteArray(width * 4)
        val maskRow = ByteArray((width + 7) / 8)
        for (r in 0 until height) {
            input.readFully(row)
            input.readFully(maskRow)
            for (c in 0 until width) {
                val opaque = (maskRow[c / 8].toInt() and (0x80 ushr (c % 8))) != 0
                argb[r * width + c] = if (opaque) pixelArgb(row, c * 4) else 0
            }
        }
        return Rect.Cursor(hotspotX, hotspotY, width, height, argb, rich = true)
    }

    /**
     * -240 XCursor：12 字节（前景/背景各 6 字节 RGB16），
     * 然后是 1bpp 位图与 1bpp mask；透明像素不绘制。
     */
    private fun readXCursor(
        input: DataInputStream,
        hotspotX: Int,
        hotspotY: Int,
        width: Int,
        height: Int
    ): Rect.Cursor {
        requireCursorSize(width, height, 1)
        val foreground = readRgb16(input)
        val background = readRgb16(input)
        val argb = IntArray(width * height)
        val bitmapRow = ByteArray((width + 7) / 8)
        val maskRow = ByteArray((width + 7) / 8)
        for (r in 0 until height) {
            input.readFully(bitmapRow)
            input.readFully(maskRow)
            for (c in 0 until width) {
                val inked = (bitmapRow[c / 8].toInt() and (0x80 ushr (c % 8))) != 0
                val opaque = (maskRow[c / 8].toInt() and (0x80 ushr (c % 8))) != 0
                argb[r * width + c] = if (opaque) {
                    if (inked) foreground else background
                } else 0
            }
        }
        return Rect.Cursor(hotspotX, hotspotY, width, height, argb, rich = false)
    }

    private fun requireCursorSize(width: Int, height: Int, bytesPerPixel: Int) {
        require(width in 0..512 && height in 0..512) {
            "RFB cursor size out of range: ${width}x$height"
        }
        if (width == 0 || height == 0) return
        require(width.toLong() * height.toLong() * bytesPerPixel <= 4L * 1024 * 1024) {
            "RFB cursor payload too large: ${width}x$height"
        }
    }

    /**
     * RFB XCursor 颜色固定为 3 个 16 位通道（6 字节）。按协议把 0..65535
     * 归一到 8 位；部分服务端发送 0..255 的低字节，这里保留兼容。
     */
    private fun readRgb16(input: DataInputStream): Int {
        val r = channel16(input.readUnsignedShort())
        val g = channel16(input.readUnsignedShort())
        val b = channel16(input.readUnsignedShort())
        return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }

    private fun channel16(value: Int): Int =
        if (value <= 0xFF) value else (value * 255 + 32767) / 65535
}
