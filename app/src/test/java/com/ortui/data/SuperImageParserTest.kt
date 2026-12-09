package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class SuperImageParserTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun parseSyntheticLpAndExportRawPartitions() {
        val file = temp.newFile("super.img")
        val dataStart = 8192L
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(dataStart + 4L * 512)
            writeInt(raf, 0, SuperImageParser.GEOMETRY_MAGIC)
            writeInt(raf, 4, 52)
            writeInt(raf, 8, 0)
            writeInt(raf, 12, 4096)
            writeInt(raf, 16, 2)
            writeInt(raf, 20, 4096)

            writeInt(raf, 4096, SuperImageParser.METADATA_MAGIC)
            writeShort(raf, 4100, 10)
            writeShort(raf, 4102, 2)
            writeInt(raf, 4104, 256)
            writeInt(raf, 4112, 536)
            writeInt(raf, 4116, 0)
            writeInt(raf, 4120, 0)

            // partitions table at metadata+256: system (2 extents), boot (1 extent)
            writeInt(raf, 4096 + 24, 256)
            writeInt(raf, 4096 + 28, 2)
            writeInt(raf, 4096 + 32, 52)
            // extents at metadata+360
            writeInt(raf, 4096 + 36, 360)
            writeInt(raf, 4096 + 40, 3)
            writeInt(raf, 4096 + 44, 24)
            // groups at metadata+432
            writeInt(raf, 4096 + 48, 432)
            writeInt(raf, 4096 + 52, 1)
            writeInt(raf, 4096 + 56, 40)
            // block devices at metadata+472
            writeInt(raf, 4096 + 60, 472)
            writeInt(raf, 4096 + 64, 1)
            writeInt(raf, 4096 + 68, 64)

            writeName(raf, 4096 + 256, "system")
            writeInt(raf, 4096 + 256 + 40, 0)
            writeInt(raf, 4096 + 256 + 44, 2)
            writeInt(raf, 4096 + 256 + 48, 0)

            writeName(raf, 4096 + 256 + 52, "boot")
            writeInt(raf, 4096 + 256 + 52 + 40, 2)
            writeInt(raf, 4096 + 256 + 52 + 44, 1)
            writeInt(raf, 4096 + 256 + 52 + 48, 0)

            // system extent 0: linear, 2 sectors at physical sector 16 (dataStart)
            writeInt(raf, 4096 + 360 + 0, 2)
            writeInt(raf, 4096 + 360 + 4, 0)
            writeLong(raf, 4096 + 360 + 8, 16)
            writeInt(raf, 4096 + 360 + 16, 0)
            // system extent 1: zero, 1 sector
            writeInt(raf, 4096 + 360 + 24, 1)
            writeInt(raf, 4096 + 360 + 28, 1)
            writeLong(raf, 4096 + 360 + 32, 0)
            writeInt(raf, 4096 + 360 + 40, 0)
            // boot extent: linear, 1 sector at physical sector 18
            writeInt(raf, 4096 + 360 + 48, 1)
            writeInt(raf, 4096 + 360 + 52, 0)
            writeLong(raf, 4096 + 360 + 56, 19)
            writeInt(raf, 4096 + 360 + 64, 0)

            writeName(raf, 4096 + 472, "super")
            writeInt(raf, 4096 + 472 + 56, 0)
            writeInt(raf, 4096 + 472 + 60, 0)

            // data: 4 sectors
            raf.seek(dataStart)
            val data = ByteArray(4 * 512)
            for (i in 0 until 2 * 512) data[i] = 0x5A
            for (i in 2 * 512 until 3 * 512) data[i] = 0x33
            data[3 * 512] = 0x55
            data[3 * 512 + 1] = 0xAA.toByte()
            raf.write(data)
        }

        val out = temp.newFolder("super-parts")
        val result = SuperImageParser.parse(file, out)
        assertEquals(2, result.partitions.size)
        val system = result.partitions.first { it.name == "system" }
        val boot = result.partitions.first { it.name == "boot" }
        assertEquals(3L * 512, system.size)
        assertEquals(1L * 512, boot.size)
        assertTrue(system.file.readBytes().take(1024).all { it == 0x5A.toByte() })
        assertTrue(system.file.readBytes().drop(1024).all { it == 0.toByte() })
        assertTrue(boot.bootable)
        assertEquals(0x55.toByte(), boot.file.readBytes()[0])
        assertEquals(0xAA.toByte(), boot.file.readBytes()[1])
    }

    @Test(expected = SuperImageException::class)
    fun corruptMetadataFailsExplicitly() {
        val file = temp.newFile("bad-super.img")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(8192)
            writeInt(raf, 0, SuperImageParser.GEOMETRY_MAGIC)
            writeInt(raf, 4, 52)
            writeInt(raf, 12, 4096)
            writeInt(raf, 16, 1)
            writeInt(raf, 20, 4096)
        }
        SuperImageParser.parse(file, temp.newFolder("bad-out"))
    }

    private fun writeInt(raf: RandomAccessFile, offset: Long, value: Int) {
        raf.seek(offset)
        raf.writeInt(Integer.reverseBytes(value))
    }

    private fun writeShort(raf: RandomAccessFile, offset: Long, value: Int) {
        raf.seek(offset)
        raf.writeShort(Integer.reverseBytes(value and 0xFFFF).toInt() shr 16)
    }

    private fun writeLong(raf: RandomAccessFile, offset: Long, value: Long) {
        raf.seek(offset)
        raf.writeLong(java.lang.Long.reverseBytes(value))
    }

    private fun writeName(raf: RandomAccessFile, offset: Long, name: String) {
        raf.seek(offset)
        val bytes = ByteArray(36)
        name.toByteArray(Charsets.US_ASCII).copyInto(bytes)
        raf.write(bytes)
    }
}
