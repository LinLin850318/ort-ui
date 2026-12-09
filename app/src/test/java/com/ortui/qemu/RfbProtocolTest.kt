package com.ortui.qemu

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
        assertEquals(3, cursor.hotspotX)
        assertEquals(4, cursor.hotspotY)
        assertEquals(2, cursor.width)
        assertEquals(1, cursor.height)
        assertEquals(0xFF332211.toInt(), cursor.argb[0])
        assertEquals(0, cursor.argb[1])
        assertTrue(cursor.rich)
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
        assertTrue(!cursor.rich)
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
