package com.ortui.qemu

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Synthetic RFB frames for the pure-JVM protocol parser. */
class RfbProtocolTest {

    private fun stream(block: DataOutputStream.() -> Unit): DataInputStream {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { it.block() }
        return DataInputStream(ByteArrayInputStream(buffer.toByteArray()))
    }

    @Test
    fun rawRectIsDecodedToArgb() {
        val input = stream {
            writeByte(0) // FramebufferUpdate
            writeByte(0)
            writeShort(1) // one rect
            writeShort(2)
            writeShort(3)
            writeShort(2)
            writeShort(1)
            writeInt(0) // raw
            write(byteArrayOf(0x11, 0x22, 0x33, 0x00))
            write(byteArrayOf(0x44, 0x55, 0x66, 0x00))
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        val rect = update.rects.single() as RfbProtocol.Rect.Pixels
        assertEquals(2, rect.x)
        assertEquals(3, rect.y)
        assertEquals(2, rect.width)
        assertEquals(1, rect.height)
        assertEquals(0xFF332211.toInt(), rect.argb[0])
        assertEquals(0xFF665544.toInt(), rect.argb[1])
    }

    @Test
    fun copyRectIsParsed() {
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(1)
            writeShort(5)
            writeShort(6)
            writeShort(10)
            writeShort(20)
            writeInt(1) // CopyRect
            writeShort(7)
            writeShort(8)
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        val rect = update.rects.single() as RfbProtocol.Rect.Copy
        assertEquals(5, rect.x)
        assertEquals(6, rect.y)
        assertEquals(10, rect.width)
        assertEquals(20, rect.height)
        assertEquals(7, rect.srcX)
        assertEquals(8, rect.srcY)
    }

    @Test
    fun desktopSizePseudoEncoding() {
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(1)
            writeShort(0)
            writeShort(0)
            writeShort(800)
            writeShort(600)
            writeInt(-223)
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        val rect = update.rects.single() as RfbProtocol.Rect.DesktopSize
        assertEquals(800, rect.width)
        assertEquals(600, rect.height)
    }

    @Test
    fun extendedDesktopSizeSkipsScreenPayload() {
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(1)
            writeShort(1) // reason
            writeShort(0) // result
            writeShort(1024)
            writeShort(768)
            writeInt(-308)
            writeByte(1) // one screen
            repeat(3) { writeByte(0) } // padding
            repeat(16) { writeByte(0) } // screen geometry
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        val rect = update.rects.single() as RfbProtocol.Rect.DesktopSize
        assertEquals(1024, rect.width)
        assertEquals(768, rect.height)
    }

    @Test
    fun desktopSizeDoesNotDesyncTheFollowingRect() {
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(2)
            // DesktopSize(-223)：没有 payload
            writeShort(0); writeShort(0); writeShort(640); writeShort(480)
            writeInt(-223)
            // 紧随其后的 raw rect 必须仍然对齐
            writeShort(1); writeShort(1); writeShort(1); writeShort(1)
            writeInt(0)
            write(byteArrayOf(0x10, 0x20, 0x30, 0x00))
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        assertEquals(2, update.rects.size)
        val raw = update.rects[1] as RfbProtocol.Rect.Pixels
        assertEquals(0xFF302010.toInt(), raw.argb[0])
    }


    @Test
    fun richCursor239IsDecodedWithMask() {
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(1)
            writeShort(3) // hotspot x
            writeShort(4) // hotspot y
            writeShort(2)
            writeShort(1)
            writeInt(-239)
            write(byteArrayOf(0x11, 0x22, 0x33, 0x00, 0x44, 0x55, 0x66, 0x00))
            writeByte(0x80) // only first pixel opaque
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        val cursor = update.rects.single() as RfbProtocol.Rect.Cursor
        assertEquals(3, cursor.hotX)
        assertEquals(4, cursor.hotY)
        assertEquals(2, cursor.width)
        assertEquals(1, cursor.height)
        assertEquals(0xFF332211.toInt(), cursor.argb[0])
        assertEquals(0, cursor.argb[1] ushr 24)
    }

    @Test
    fun xCursor240IsDecoded() {
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(1)
            writeShort(0)
            writeShort(0)
            writeShort(2)
            writeShort(1)
            writeInt(-240)
            // foreground red / background blue, each 3x uint16
            writeShort(0xFFFF); writeShort(0); writeShort(0)
            writeShort(0); writeShort(0); writeShort(0xFFFF)
            writeByte(0x80) // first pixel inked
            writeByte(0x80) // first pixel opaque
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        val cursor = update.rects.single() as RfbProtocol.Rect.Cursor
        assertEquals(2, cursor.width)
        assertEquals(1, cursor.height)
        assertTrue(((cursor.argb[0] shr 16) and 0xFF) > 200)
        assertEquals(0, cursor.argb[1]) // background is transparent
    }

    @Test
    fun richCursorParsesPixelsAndMask() {
        // 10x2: two mask bytes per row, colours from the client pixel format.
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(1)
            writeShort(3) // hotspot x
            writeShort(4) // hotspot y
            writeShort(10)
            writeShort(2)
            writeInt(RfbProtocol.ENCODING_CURSOR_SHAPE)
            for (i in 0 until 20) writePixel(0x102030 + i)
            // Row 0: pixels 0 and 9 visible; row 1: pixels 1 and 8 visible.
            write(byteArrayOf(0x80.toByte(), 0x40, 0x40, 0x80.toByte()))
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        val cursor = update.rects.single() as RfbProtocol.Rect.Cursor
        assertEquals(3, cursor.hotX)
        assertEquals(4, cursor.hotY)
        assertEquals(10, cursor.width)
        assertEquals(2, cursor.height)
        assertEquals(20, cursor.argb.size)
        val visible = listOf(0, 9, 11, 18)
        for (index in cursor.argb.indices) {
            val expectedColour = 0xFF000000.toInt() or (0x102030 + index)
            if (index in visible) {
                assertEquals("pixel $index", expectedColour, cursor.argb[index])
            } else {
                assertEquals("pixel $index alpha", 0, cursor.argb[index] ushr 24)
            }
        }
    }

    @Test
    fun xCursorUsesForegroundBackgroundAndMask() {
        // 9x2: foreground (10,20,30), background (40,50,60), row stride 2.
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(1)
            writeShort(1)
            writeShort(2)
            writeShort(9)
            writeShort(2)
            writeInt(RfbProtocol.ENCODING_XCURSOR)
            // RFB XCursor colours are 16-bit per channel. Values <= 0xFF are
            // kept as-is by the parser, so the expected colours stay the same.
            writeShort(10); writeShort(20); writeShort(30)
            writeShort(40); writeShort(50); writeShort(60)
            // Bitmap: row 0 pixels 0, 2, 8; row 1 pixel 1 is background (0).
            write(byteArrayOf(0xA0.toByte(), 0x80.toByte(), 0, 0))
            // Mask: row 0 pixels 0, 1, 2, 8; row 1 pixel 1.
            write(byteArrayOf(0xE0.toByte(), 0x80.toByte(), 0x40, 0))
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        val cursor = update.rects.single() as RfbProtocol.Rect.Cursor
        val fg = 0xFF0A141E.toInt()
        val bg = 0xFF28323C.toInt()
        assertEquals(fg, cursor.argb[0])
        assertEquals(bg, cursor.argb[1])
        assertEquals(fg, cursor.argb[2])
        assertEquals(0, cursor.argb[3] ushr 24)
        assertEquals(fg, cursor.argb[8])
        assertEquals(0, cursor.argb[9] ushr 24)
        assertEquals(bg, cursor.argb[10]) // row 1, pixel 1
    }

    @Test
    fun zeroSizedCursorHidesItWithoutPayload() {
        for (encoding in intArrayOf(
            RfbProtocol.ENCODING_CURSOR_SHAPE,
            RfbProtocol.ENCODING_XCURSOR
        )) {
            val input = stream {
                writeByte(0)
                writeByte(0)
                writeShort(1)
                writeShort(7)
                writeShort(8)
                writeShort(0)
                writeShort(0)
                writeInt(encoding)
            }
            val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
            val cursor = update.rects.single() as RfbProtocol.Rect.Cursor
            assertEquals(7, cursor.hotX)
            assertEquals(8, cursor.hotY)
            assertTrue(cursor.argb.isEmpty())
        }
    }

    @Test
    fun cursorDoesNotDesyncTheFollowingRect() {
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(2)
            // 3x1 rich cursor: three 4-byte pixels, one mask byte.
            writeShort(0); writeShort(0); writeShort(3); writeShort(1)
            writeInt(RfbProtocol.ENCODING_CURSOR_SHAPE)
            for (i in 0 until 3) writePixel(0x203040 + i)
            writeByte(0xE0)
            // The next raw rect must still be aligned.
            writeShort(1); writeShort(1); writeShort(1); writeShort(1)
            writeInt(0)
            write(byteArrayOf(0x10, 0x20, 0x30, 0x00))
        }
        val update = RfbProtocol.readServerMessage(input) as RfbProtocol.ServerMessage.Update
        assertEquals(2, update.rects.size)
        assertTrue(update.rects[0] is RfbProtocol.Rect.Cursor)
        val raw = update.rects[1] as RfbProtocol.Rect.Pixels
        assertEquals(0xFF302010.toInt(), raw.argb[0])
    }

    @Test
    fun oversizedCursorIsRejectedBeforeAllocating() {
        val input = stream {
            writeByte(0)
            writeByte(0)
            writeShort(1)
            writeShort(0)
            writeShort(0)
            writeShort(65535)
            writeShort(65535)
            writeInt(RfbProtocol.ENCODING_CURSOR_SHAPE)
        }
        assertThrows(java.io.IOException::class.java) {            RfbProtocol.readServerMessage(input)
        }
    }

    private fun DataOutputStream.writePixel(rgb: Int) {
        writeByte(rgb and 0xFF) // blue
        writeByte((rgb shr 8) and 0xFF) // green
        writeByte((rgb shr 16) and 0xFF) // red
        writeByte(0) // padding
    }

    @Test
    fun bellAndCutText() {
        val bell = stream { writeByte(2) }
        assertEquals(RfbProtocol.ServerMessage.Bell, RfbProtocol.readServerMessage(bell))

        val text = "hello"
        val cut = stream {
            writeByte(3)
            writeByte(0)
            writeInt(text.length)
            write(text.toByteArray(Charsets.ISO_8859_1))
        }
        val message = RfbProtocol.readServerMessage(cut) as RfbProtocol.ServerMessage.CutText
        assertEquals(text, message.text)
    }

    @Test
    fun clientMessagesHaveTheRightBytes() {
        assertArrayEquals(
            byteArrayOf(5, 1, 0, 10, 0, 20),
            RfbProtocol.pointerMessage(10, 20, 1)
        )
        assertArrayEquals(
            byteArrayOf(4, 1, 0, 0, 0, 0, 0, 97),
            RfbProtocol.keyMessage(97, true)
        )

        val encodings = RfbProtocol.setEncodingsMessage(intArrayOf(0, 1, -223))
        assertEquals(2, encodings[0].toInt())
        val count = ((encodings[2].toInt() and 0xFF) shl 8) or (encodings[3].toInt() and 0xFF)
        assertEquals(3, count)

        val pixelFormat = RfbProtocol.setPixelFormatMessage()
        assertEquals(20, pixelFormat.size)
        assertEquals(0, pixelFormat[0].toInt())
        assertEquals(32, pixelFormat[4].toInt())

        val request = RfbProtocol.framebufferUpdateRequestMessage(true, 0, 0, 640, 480)
        assertEquals(10, request.size)
        assertEquals(1, request[1].toInt())
        assertTrue(request[2].toInt() == 0)
    }
}
