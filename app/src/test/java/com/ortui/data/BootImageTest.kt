package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class BootImageTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun v0RoundTripAndExtract() {
        val file = temp.newFile("boot_v0.img")
        val page = 2048
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength((page * 2 + 4).toLong())
            writeAscii(raf, 0, "ANDROID!")
            writeInt(raf, 8, 4)
            writeInt(raf, 16, 4)
            writeInt(raf, 36, page)
            writeInt(raf, 40, 0)
            writeAscii(raf, 64, "console=ttyAMA0")
            writeBytes(raf, 2048, byteArrayOf(1, 2, 3, 4))
            writeBytes(raf, 4096, byteArrayOf(5, 6, 7, 8))
        }
        val info = BootImage.parse(file)
        assertEquals(0, info.version)
        assertEquals(page, info.pageSize)
        assertEquals(4096L, info.ramdiskOffset)
        assertEquals("console=ttyAMA0", info.cmdline)

        val out = temp.newFolder("v0-out")
        val extracted = BootImage.extract(file, out)
        assertEquals(listOf<Byte>(1, 2, 3, 4), extracted.kernel.readBytes().toList())
        assertEquals(listOf<Byte>(5, 6, 7, 8), extracted.ramdisk!!.readBytes().toList())
    }

    @Test
    fun v3RoundTripAnd16KPage() {
        val file = temp.newFile("boot_v3.img")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength((4096 * 2 + 4).toLong())
            writeAscii(raf, 0, "ANDROID!")
            writeInt(raf, 8, 4)
            writeInt(raf, 12, 4)
            writeInt(raf, 16, 0x123456)
            writeInt(raf, 20, 1580)
            writeInt(raf, 40, 3)
            writeAscii(raf, 44, "androidboot.hardware=test page_size=16k")
            writeBytes(raf, 4096, byteArrayOf(9, 9, 9, 9))
            writeBytes(raf, 8192, byteArrayOf(8, 8, 8, 8))
        }
        val info = BootImage.parse(file)
        assertEquals(3, info.version)
        assertEquals(4096, info.pageSize)
        assertTrue(info.cmdline.contains("page_size=16k"))
        assertFalse(info.is16KPage) // header page size is 4K; cmdline is only a hint
    }

    @Test
    fun unsupportedHeaderVersionIsExplicit() {
        val file = temp.newFile("boot_v5.img")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(8192)
            writeAscii(raf, 0, "ANDROID!")
            writeInt(raf, 8, 4)
            writeInt(raf, 12, 4)
            writeInt(raf, 20, 1580)
            writeInt(raf, 40, 5)
        }
        try {
            BootImage.parse(file)
            fail("v5 should be rejected")
        } catch (e: BootImageException) {
            assertTrue(e.message!!.contains("v5"))
            assertTrue(e.message!!.contains("v0..v4"))
        }
    }

    @Test
    fun nonBootFileIsRejected() {
        val file = temp.newFile("not-boot.img")
        file.writeText("hello")
        assertFalse(BootImage.isBootImage(file))
        assertNull(runCatching { BootImage.parse(file) }.getOrNull())
    }

    private fun writeAscii(raf: RandomAccessFile, offset: Long, text: String) {
        raf.seek(offset)
        raf.write(text.toByteArray(Charsets.US_ASCII))
    }

    private fun writeInt(raf: RandomAccessFile, offset: Long, value: Int) {
        raf.seek(offset)
        raf.writeInt(Integer.reverseBytes(value))
    }

    private fun writeBytes(raf: RandomAccessFile, offset: Long, value: ByteArray) {
        raf.seek(offset)
        raf.write(value)
    }
}
