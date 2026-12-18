package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * 镜像要按自己的头部认，不按文件名认：自编镜像被当成 OpenHarmony 拒绝启动就是这么来的。
 */
class ImageProbeTest {

    private fun temp(name: String): File =
        File.createTempFile("probe-", "-$name").also { it.deleteOnExit() }

    private fun ext4(label: String): File {
        val file = temp("ext4.img")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(4096L * 1024)
            val sb = ByteArray(1024)
            sb[0x38] = 0x53
            sb[0x39] = 0xEF.toByte()
            val name = label.toByteArray(Charsets.ISO_8859_1)
            System.arraycopy(name, 0, sb, 0x78, minOf(name.size, 16))
            raf.seek(1024)
            raf.write(sb)
        }
        return file
    }

    @Test
    fun `ext4 with a system label is a partition image`() {
        val probe = ImageProbe.of(ext4("system"))
        assertEquals("ext4", probe.fs)
        assertEquals("system", probe.volume)
        assertTrue(probe.android)
        assertTrue(probe.label.contains("system"))
    }

    @Test
    fun `ext4 with an unrelated label is still readable, not called android`() {
        val probe = ImageProbe.of(ext4("backup"))
        assertEquals("ext4", probe.fs)
        assertEquals("backup", probe.volume)
        assertFalse(probe.android)
    }

    @Test
    fun `erofs volume name is read from its superblock`() {
        val file = temp("erofs.img")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(4096L * 1024)
            val sb = ByteArray(2048)
            // magic 0xE0F5E1E2 at 1024, volume_name 16 bytes at 0x40 of the superblock
            sb[0] = 0xE2.toByte()
            sb[1] = 0xE1.toByte()
            sb[2] = 0xF5.toByte()
            sb[3] = 0xE0.toByte()
            val name = "vendor".toByteArray(Charsets.ISO_8859_1)
            System.arraycopy(name, 0, sb, 0x40, name.size)
            raf.seek(1024)
            raf.write(sb)
        }
        val probe = ImageProbe.of(file)
        assertEquals("erofs", probe.fs)
        assertEquals("vendor", probe.volume)
        assertTrue(probe.android)
    }

    @Test
    fun `sparse header is recognised as android sparse`() {
        val file = temp("sparse.img")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(64L * 1024)
            val head = byteArrayOf(0x3A, 0xFF.toByte(), 0x26, 0xED.toByte(), 1, 0, 0, 0)
            raf.seek(0)
            raf.write(head)
        }
        val probe = ImageProbe.of(file)
        assertEquals("sparse", probe.fs)
        assertTrue(probe.android)
        assertTrue(probe.note.contains("sparse"))
    }

    @Test
    fun `a file of noise is not given a filesystem it does not have`() {
        val file = temp("noise.img")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(4096L * 32)
        }
        val probe = ImageProbe.of(file)
        assertEquals("", probe.fs)
        assertEquals("", probe.label)
    }
}