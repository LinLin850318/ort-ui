package com.ortui

import com.ortui.data.DeviceConfigParser
import com.ortui.data.ImageFormat
import com.ortui.data.PackageInspector
import com.ortui.data.ProfileMatcher
import com.ortui.data.UnpackFormats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

class UnpackFormatsTest {

    @Test
    fun `sparse converts to raw with raw fill and dont care chunks`() {
        val input = ByteArrayInputStream(sparseSample())
        val out = ByteArrayOutputStream()
        val written = UnpackFormats.sparseToRaw(input, out)
        assertEquals(3L * 4096, written)
        val bytes = out.toByteArray()
        assertEquals(3 * 4096, bytes.size)
        assertTrue(bytes.sliceArray(0 until 4096).all { it == 0xAB.toByte() })
        val fill = bytes.sliceArray(4096 until 8192)
        assertEquals(0x44.toByte(), fill[0])
        assertEquals(0x33.toByte(), fill[1])
        assertEquals(0x22.toByte(), fill[2])
        assertEquals(0x11.toByte(), fill[3])
        assertTrue(bytes.sliceArray(8192 until 12288).all { it == 0.toByte() })
    }

    @Test
    fun `truncated sparse reports which chunk failed`() {
        val full = sparseSample()
        val truncated = full.copyOfRange(0, full.size - 100)
        val error = runCatching {
            UnpackFormats.sparseToRaw(ByteArrayInputStream(truncated), ByteArrayOutputStream())
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(error!!.message.orEmpty().contains("chunk"))
    }

    @Test
    fun `transfer list rebuilds system image`() {
        val target = File.createTempFile("ort-system", ".img")
        try {
            RandomAccessFile(target, "rw").use { out ->
                val list = ByteArrayInputStream("4\n1 1\n0 1\n2 1 0\n".toByteArray())
                val dat = ByteArrayInputStream(ByteArray(4096) { 0x5A })
                UnpackFormats.rebuildSystem(list, dat, out)
            }
            val bytes = target.readBytes()
            assertEquals(3 * 4096, bytes.size)
            assertTrue(bytes.sliceArray(0 until 4096).all { it == 0x5A.toByte() })
            assertTrue(bytes.sliceArray(4096 until 8192).all { it == 0.toByte() })
            assertEquals(0x5A.toByte(), bytes[8192])
        } finally {
            target.delete()
        }
    }

    @Test
    fun `image format detection uses magic`() {
        val boot = tempFile(byteArrayOf('A'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
            'O'.code.toByte(), 'I'.code.toByte(), 'D'.code.toByte(), '!'.code.toByte()) + ByteArray(64))
        assertEquals(ImageFormat.BOOT, UnpackFormats.detect(boot))

        val ext4 = tempFile(ByteArray(2048).also {
            it[1080] = 0x53
            it[1081] = 0xEF.toByte()
        })
        assertEquals(ImageFormat.EXT4, UnpackFormats.detect(ext4))

        val f2fs = tempFile(ByteArray(2048).also {
            it[1024] = 0x10
            it[1025] = 0x20
            it[1026] = 0xF5.toByte()
            it[1027] = 0xF2.toByte()
        })
        assertEquals(ImageFormat.F2FS, UnpackFormats.detect(f2fs))

        val sparse = tempFile(byteArrayOf(0x3A, 0xFF.toByte(), 0x26, 0xED.toByte()) + ByteArray(64))
        assertEquals(ImageFormat.SPARSE, UnpackFormats.detect(sparse))

        val iso = tempFile(ByteArray(33000).also {
            "CD001".toByteArray().copyInto(it, 32769)
        })
        assertEquals(ImageFormat.ISO, UnpackFormats.detect(iso))
    }

    @Test
    fun `only partitioned raw images count as whole disks`() {
        val mbr = tempFile(ByteArray(1024).also {
            it[510] = 0x55
            it[511] = 0xAA.toByte()
        })
        assertTrue(UnpackFormats.isWholeDisk(mbr))

        val partition = tempFile(ByteArray(2048).also {
            it[1080] = 0x53
            it[1081] = 0xEF.toByte()
        })
        assertFalse(UnpackFormats.isWholeDisk(partition))
    }

    @Test
    fun `config parser is robust to unknown fields and bad lines`() {
        val text = """
            # comment
            [device]
            vendor = Xiaomi
            brand = 小米
            model = 小米18 Pro
            os = HyperOS
            os_version = 4.*
            unknown_field = ignored
            bad line without equals
            image_keywords = xiaomi, hyperos ,miui

            [other]
            model = should be ignored

            [device]
            vendor = OPPO
            model = Find X10
        """.trimIndent()
        val profiles = DeviceConfigParser.parse(text, "test.txt")
        assertEquals(2, profiles.size)
        assertEquals("小米18 Pro", profiles[0].model)
        assertEquals(listOf("xiaomi", "hyperos", "miui"), profiles[0].imageKeywords)
        assertEquals("ignored", profiles[0].extra["unknown_field"])
        assertEquals("Find X10", profiles[1].model)
    }

    @Test
    fun `wildcard match is case insensitive`() {
        assertTrue(ProfileMatcher.wildcardMatch("Xiaomi/*/*:17/*", "xiaomi/pudding/pudding:17/TP1A/eng"))
        assertTrue(ProfileMatcher.wildcardMatch("4.*", "4.0.5"))
        assertFalse(ProfileMatcher.wildcardMatch("ColorOS", "HyperOS"))
        assertTrue(ProfileMatcher.wildcardMatch("*", "anything"))
    }

    @Test
    fun `image entry recognition`() {
        assertTrue(PackageInspector.isImageEntry("images/system.img"))
        assertTrue(PackageInspector.isImageEntry("payload.bin"))
        assertTrue(PackageInspector.isImageEntry("system.new.dat.br"))
        assertTrue(PackageInspector.isImageEntry("linux.iso"))
        assertFalse(PackageInspector.isImageEntry("META-INF/com/android/metadata"))
        assertFalse(PackageInspector.isImageEntry("payload_properties.txt"))
    }

    // ---- 合成样本：不依赖提交进仓库的二进制资源 ----

    private fun sparseSample(): ByteArray {
        val out = ByteArrayOutputStream()
        // 头部：magic, major, minor, fileHdr, chunkHdr, blockSize, totalBlocks, totalChunks, checksum
        writeLeInt(out, 0xED26FF3A.toInt())
        writeLeShort(out, 1)
        writeLeShort(out, 0)
        writeLeShort(out, 28)
        writeLeShort(out, 12)
        writeLeInt(out, 4096)
        writeLeInt(out, 3)
        writeLeInt(out, 3)
        writeLeInt(out, 0)
        // chunk 1: RAW，1 块 0xAB
        writeLeShort(out, 0xCAC1)
        writeLeShort(out, 0)
        writeLeInt(out, 1)
        writeLeInt(out, 12 + 4096)
        out.write(ByteArray(4096) { 0xAB.toByte() })
        // chunk 2: FILL，1 块 0x11223344
        writeLeShort(out, 0xCAC2)
        writeLeShort(out, 0)
        writeLeInt(out, 1)
        writeLeInt(out, 12 + 4)
        writeLeInt(out, 0x11223344)
        // chunk 3: DONT_CARE，1 块
        writeLeShort(out, 0xCAC3)
        writeLeShort(out, 0)
        writeLeInt(out, 1)
        writeLeInt(out, 12)
        return out.toByteArray()
    }

    private fun writeLeInt(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeLeShort(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    private fun tempFile(bytes: ByteArray): File =
        File.createTempFile("ort-detect", ".bin").apply { writeBytes(bytes) }
}
