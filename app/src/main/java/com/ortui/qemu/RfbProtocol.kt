// SPDX-License-Identifier: AGPL-3.0-or-later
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

    /** Cursor pseudo-encoding (Rich Cursor): pixels in the client format plus a bitmask. */
    const val ENCODING_CURSOR_SHAPE = -239

    /** X Cursor pseudo-encoding: two RGB colours plus bitmap and transparency bitmask. */
    const val ENCODING_XCURSOR = -240

    /** Upper bound for one cursor image, so a corrupt header cannot allocate wildly. */
    private const val MAX_CURSOR_PIXELS = 1 shl 20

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
         * Local cursor shape from the Cursor (-239) or XCursor (-240)
         * pseudo-encoding. [hotX]/[hotY] are the hotspot, [argb] holds
         * width*height pixels with 0 or 255 alpha; an empty array hides it.
         */
        data class Cursor(
            val hotX: Int,
            val hotY: Int,
            val width: Int,
            val height: Int,
            val argb: IntArray
        ) : Rect() {
            override fun equals(other: Any?): Boolean =
                other is Cursor && hotX == other.hotX && hotY == other.hotY &&
                    width == other.width && height == other.height &&
                    argb.contentEquals(other.argb)

            override fun hashCode(): Int =
                (((hotX * 31 + hotY) * 31 + width) * 31 + height) * 31 + argb.contentHashCode()
        }
    }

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

    /**
     * ClientCutText：把宿主剪贴板推给客机。
     *
     * QEMU 的 VNC 服务端会把它交给客机里的剪贴板代理（Linux 的 qemu-guest-agent、
     * Windows 的 qemu-ga 服务）；客机没装代理时这条消息会被静默丢弃，不会报错。
     */
    fun cutTextMessage(text: String): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val buffer = java.io.ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(6)
            out.writeByte(0)
            out.writeByte(0)
            out.writeByte(0)
            out.writeInt(bytes.size)
            out.write(bytes)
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
            ENCODING_CURSOR_SHAPE -> readCursorShape(input, x, y, width, height)
            ENCODING_XCURSOR -> readXCursor(input, x, y, width, height)
            // DesktopSize（-223）没有附加数据；ExtendedDesktopSize（-308）才有。
            -223 -> Rect.DesktopSize(width, height)
            -308 -> {
                val screens = input.readUnsignedByte()
                input.readFully(ByteArray(3)) // padding
                input.readFully(ByteArray(screens * 16)) // 每屏 16 字节几何信息
                Rect.DesktopSize(width, height)
            }
            else -> throw IOException("unsupported RFB encoding $encoding")
        }
    }

    /**
     * Cursor (-239): width*height pixels in the client format, then a
     * row-aligned bitmask. The mask decides which pixels are part of the
     * cursor; the rest stay fully transparent.
     */
    private fun readCursorShape(
        input: DataInputStream,
        hotX: Int,
        hotY: Int,
        width: Int,
        height: Int
    ): Rect.Cursor {
        if (width == 0 || height == 0) return Rect.Cursor(hotX, hotY, width, height, IntArray(0))
        val count = cursorPixelCount(width, height)
        val argb = IntArray(count)
        val row = ByteArray(width * 4)
        for (r in 0 until height) {
            input.readFully(row)
            for (c in 0 until width) {
                argb[r * width + c] = pixelArgb(row, c * 4)
            }
        }
        applyMask(input, argb, width, height)
        return Rect.Cursor(hotX, hotY, width, height, argb)
    }

    /**
     * XCursor (-240): foreground and background RGB colours, then a 1-bit
     * image and a 1-bit transparency mask, each row padded to a whole byte.
     */
    private fun readXCursor(
        input: DataInputStream,
        hotX: Int,
        hotY: Int,
        width: Int,
        height: Int
    ): Rect.Cursor {
        if (width == 0 || height == 0) return Rect.Cursor(hotX, hotY, width, height, IntArray(0))
        val count = cursorPixelCount(width, height)
        val foreground = readRgb16(input)
        val background = readRgb16(input)
        val stride = (width + 7) / 8
        val bitmap = ByteArray(stride * height)
        input.readFully(bitmap)
        val mask = ByteArray(stride * height)
        input.readFully(mask)
        val argb = IntArray(count)
        for (r in 0 until height) {
            for (c in 0 until width) {
                val index = r * stride + c / 8
                val bit = 0x80 ushr (c % 8)
                val visible = mask[index].toInt() and bit != 0
                argb[r * width + c] = when {
                    !visible -> 0
                    bitmap[index].toInt() and bit != 0 -> foreground
                    else -> background
                }
            }
        }
        return Rect.Cursor(hotX, hotY, width, height, argb)
    }

    /**
     * RFB XCursor colours are 16-bit per channel (6 bytes in total). Some
     * synthetic senders write 0..255 values, so a value that already fits in
     * one byte is kept as-is; anything larger is scaled from 0..65535.
     */
    private fun readRgb16(input: DataInputStream): Int {
        val r = channel16(input.readUnsignedShort())
        val g = channel16(input.readUnsignedShort())
        val b = channel16(input.readUnsignedShort())
        return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }

    private fun channel16(value: Int): Int =
        if (value <= 0xFF) value else (value * 255 + 32767) / 65535

    private fun applyMask(
        input: DataInputStream,
        argb: IntArray,
        width: Int,
        height: Int
    ) {
        val stride = (width + 7) / 8
        val row = ByteArray(stride)
        for (r in 0 until height) {
            input.readFully(row)
            for (c in 0 until width) {
                val visible = row[c / 8].toInt() and (0x80 ushr (c % 8)) != 0
                val index = r * width + c
                argb[index] = if (visible) {
                    argb[index] or 0xFF000000.toInt()
                } else {
                    argb[index] and 0x00FFFFFF
                }
            }
        }
    }

    private fun cursorPixelCount(width: Int, height: Int): Int {
        val count = width.toLong() * height
        if (count > MAX_CURSOR_PIXELS) {
            throw IOException("RFB cursor too large: ${width}x$height")
        }
        return count.toInt()
    }
}
