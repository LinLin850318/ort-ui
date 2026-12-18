package com.ortui

import com.ortui.data.SuperImage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * 用代码构造合法的 LP metadata（对齐 AOSP liblp 的 packed 结构），
 * 不提交任何二进制 super.img 资源。
 */
class SuperImageTest {

    private val sector = 512L

    @Test
    fun `linear and zero extents export exact partition`() {
        val dir = tempDir()
        try {
            val data = ByteArray(4 * 512) { (it % 251).toByte() }
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, dataSector = 128, data = data,
                partitions = listOf(
                    TestPartition(
                        "system",
                        listOf(
                            TestExtent(4, 0, 128, 0),
                            TestExtent(2, 1, 0, 0)
                        )
                    )
                )
            )
            SuperImage.open(superFile).use { image ->
                assertEquals(1, image.metadata.partitions.size)
                val partition = image.metadata.partitions[0]
                assertEquals("system", partition.name)
                assertEquals(6 * sector, partition.sizeBytes)
                val out = File(dir, "system.img")
                val written = image.export(partition, out)
                assertEquals(6 * sector, written)
                val bytes = out.readBytes()
                assertEquals(6 * 512, bytes.size)
                assertArrayEquals(data, bytes.copyOfRange(0, 4 * 512))
                assertTrue(bytes.copyOfRange(4 * 512, 6 * 512).all { it == 0.toByte() })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `write back replaces a partition in place and zeroes the tail`() {
        val dir = tempDir()
        try {
            val old = ByteArray(8 * 512) { 0x5A.toByte() }
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, dataSector = 128, data = old,
                partitions = listOf(
                    TestPartition("system", listOf(TestExtent(8, 0, 128, 0)))
                )
            )
            val replacement = File(dir, "new-system.img")
            val payload = ByteArray(5 * 512) { 0x11.toByte() }
            replacement.writeBytes(payload)

            SuperImage.open(superFile, writable = true).use { image ->
                val partition = image.metadata.partitions[0]
                assertEquals(5 * 512L, image.writeBack(partition, replacement))
            }

            SuperImage.open(superFile).use { image ->
                val out = File(dir, "readback.img")
                image.export(image.metadata.partitions[0], out)
                val bytes = out.readBytes()
                assertEquals(8 * 512, bytes.size)
                assertArrayEquals(payload, bytes.copyOfRange(0, 5 * 512))
                assertTrue(
                    "写回后剩余空间必须清零",
                    bytes.copyOfRange(5 * 512, 8 * 512).all { it == 0.toByte() }
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `write back refuses an image larger than the partition`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, dataSector = 128, data = ByteArray(4 * 512),
                partitions = listOf(TestPartition("system", listOf(TestExtent(4, 0, 128, 0))))
            )
            val tooBig = File(dir, "big.img")
            tooBig.writeBytes(ByteArray(6 * 512))
            SuperImage.open(superFile, writable = true).use { image ->
                val partition = image.metadata.partitions[0]
                val error = assertThrows(SuperImage.SuperImageException::class.java) {
                    image.writeBack(partition, tooBig)
                }
                assertTrue(error.message.orEmpty().contains("超过分区"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `metadata slot is auto selected when slot zero is empty`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(superFile, 128, ByteArray(512), listOf(TestPartition("vendor", listOf(TestExtent(1, 0, 128, 0)))), slot = 1)
            SuperImage.open(superFile).use { image ->
                assertEquals(1, image.slot)
                assertEquals("vendor", image.metadata.partitions.single().name)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `slot suffix is applied to slot suffixed partitions`() {
        val dir = tempDir()
        try {
            val attributes = 1 shl 1 // SLOT_SUFFIXED
            val superA = File(dir, "super-a.img")
            buildSuper(
                superA, 128, ByteArray(512),
                listOf(TestPartition("system", listOf(TestExtent(1, 0, 128, 0)), attributes = attributes)),
                slot = 0
            )
            SuperImage.open(superA, slot = 0).use { image ->
                assertEquals("system_a", image.metadata.partitions.single().name)
                assertEquals(0, image.metadata.partitions.single().attributes and attributes)
            }
            val superB = File(dir, "super-b.img")
            buildSuper(
                superB, 128, ByteArray(512),
                listOf(TestPartition("system", listOf(TestExtent(1, 0, 128, 0)), attributes = attributes)),
                slot = 1
            )
            SuperImage.open(superB, slot = 1).use { image ->
                assertEquals("system_b", image.metadata.partitions.single().name)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `expanded v1_2 header parses flags`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, 128, ByteArray(512),
                listOf(TestPartition("product", listOf(TestExtent(1, 0, 128, 0)))),
                minor = 2, headerFlags = 1
            )
            SuperImage.open(superFile).use { image ->
                assertEquals(2, image.metadata.minorVersion)
                assertEquals(1, image.metadata.headerFlags)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `backup metadata is used when primary is corrupt`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, 128, ByteArray(512),
                listOf(TestPartition("odm", listOf(TestExtent(1, 0, 128, 0)))),
                corruptPrimaryHeader = true
            )
            SuperImage.open(superFile).use { image ->
                assertEquals("odm", image.metadata.partitions.single().name)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `corrupted geometry checksum is rejected with reason`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, 128, ByteArray(512),
                listOf(TestPartition("system", listOf(TestExtent(1, 0, 128, 0)))),
                corruptGeometry = true
            )
            val error = assertThrows(SuperImage.SuperImageException::class.java) {
                SuperImage.open(superFile).close()
            }
            assertTrue(error.message.orEmpty().contains("geometry"))
            assertTrue(error.message.orEmpty().contains("SHA-256"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `unsupported metadata version is rejected with reason`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, 128, ByteArray(512),
                listOf(TestPartition("system", listOf(TestExtent(1, 0, 128, 0)))),
                minor = 3
            )
            val error = assertThrows(SuperImage.SuperImageException::class.java) {
                SuperImage.open(superFile).close()
            }
            assertTrue(error.message.orEmpty().contains("版本"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `export rejects extent beyond end of file`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, 128, ByteArray(512),
                listOf(TestPartition("broken", listOf(TestExtent(4, 0, 100_000, 0))))
            )
            SuperImage.open(superFile).use { image ->
                val error = assertThrows(SuperImage.SuperImageException::class.java) {
                    image.export(image.metadata.partitions.single(), File(dir, "broken.img"))
                }
                assertTrue(error.message.orEmpty().contains("超出"))
                assertFalse(File(dir, "broken.img").exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `export rejects second block device`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, 128, ByteArray(512),
                listOf(TestPartition("split", listOf(TestExtent(1, 0, 128, 1)))),
                blockDeviceCount = 2
            )
            SuperImage.open(superFile).use { image ->
                val error = assertThrows(SuperImage.SuperImageException::class.java) {
                    image.export(image.metadata.partitions.single(), File(dir, "split.img"))
                }
                assertTrue(error.message.orEmpty().contains("块设备"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `export rejects unknown target type`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(
                superFile, 128, ByteArray(512),
                listOf(TestPartition("weird", listOf(TestExtent(1, 2, 128, 0))))
            )
            SuperImage.open(superFile).use { image ->
                val error = assertThrows(SuperImage.SuperImageException::class.java) {
                    image.export(image.metadata.partitions.single(), File(dir, "weird.img"))
                }
                assertTrue(error.message.orEmpty().contains("target_type"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `sparse super is converted before parsing and temp file removed`() {
        val dir = tempDir()
        try {
            val rawFile = File(dir, "super-raw.img")
            buildSuper(rawFile, 128, ByteArray(512), listOf(TestPartition("system", listOf(TestExtent(1, 0, 128, 0)))))
            val raw = rawFile.readBytes()
            val padded = raw.copyOf(((raw.size + 4095) / 4096) * 4096)
            val sparseFile = File(dir, "super.img")
            sparseFile.writeBytes(wrapSparse(padded))
            assertFalse(SuperImage.isSuper(sparseFile))
            SuperImage.open(sparseFile).use { image ->
                assertEquals("system", image.metadata.partitions.single().name)
            }
            assertFalse(File(dir, "${sparseFile.name}.super-raw.tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `isSuper only matches LP geometry magic`() {
        val dir = tempDir()
        try {
            val superFile = File(dir, "super.img")
            buildSuper(superFile, 128, ByteArray(512), listOf(TestPartition("system", listOf(TestExtent(1, 0, 128, 0)))))
            assertTrue(SuperImage.isSuper(superFile))
            val other = File(dir, "other.bin")
            other.writeBytes(ByteArray(1024) { 0x41 })
            assertFalse(SuperImage.isSuper(other))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- 合成 super 构造 ----

    private data class TestExtent(
        val numSectors: Long,
        val type: Int,
        val targetData: Long,
        val source: Int
    )

    private data class TestPartition(
        val name: String,
        val extents: List<TestExtent>,
        val attributes: Int = 0
    )

    private fun buildSuper(
        file: File,
        dataSector: Long,
        data: ByteArray,
        partitions: List<TestPartition>,
        metadataMaxSize: Int = 12288,
        slotCount: Int = 2,
        logicalBlockSize: Int = 4096,
        minor: Int = 0,
        slot: Int = 0,
        blockDeviceCount: Int = 1,
        headerFlags: Int = 0,
        corruptGeometry: Boolean = false,
        corruptPrimaryHeader: Boolean = false
    ): File {
        val firstLogicalSector = (4096L + (4096L + metadataMaxSize.toLong() * slotCount) * 2) / sector
        val dataStart = dataSector * sector
        val fileSize = maxOf(dataStart + data.size, (firstLogicalSector + 8) * sector)
        val bytes = ByteArray(fileSize.toInt())

        val geometry = ByteArray(4096)
        putInt(geometry, 0, 0x616c4467)
        putInt(geometry, 4, 52)
        putInt(geometry, 40, metadataMaxSize)
        putInt(geometry, 44, slotCount)
        putInt(geometry, 48, logicalBlockSize)
        sha256(geometry.copyOfRange(0, 52).also { it.fill(0, 8, 40) }).copyInto(geometry, 8)
        if (corruptGeometry) geometry[8] = (geometry[8].toInt() xor 0xFF).toByte()
        geometry.copyInto(bytes, 4096)
        geometry.copyInto(bytes, 8192)

        val metadata = buildMetadata(
            partitions, blockDeviceCount, firstLogicalSector, fileSize, minor, headerFlags
        )
        val primary = (12288L + metadataMaxSize.toLong() * slot).toInt()
        val backup = (12288L + metadataMaxSize.toLong() * slotCount + metadataMaxSize.toLong() * slot).toInt()
        metadata.copyInto(bytes, primary)
        metadata.copyInto(bytes, backup)
        if (corruptPrimaryHeader) {
            bytes.fill(0, primary, primary + 4)
        }

        data.copyInto(bytes, dataStart.toInt())
        file.writeBytes(bytes)
        return file
    }

    private fun buildMetadata(
        partitions: List<TestPartition>,
        blockDeviceCount: Int,
        firstLogicalSector: Long,
        fileSize: Long,
        minor: Int,
        headerFlags: Int
    ): ByteArray {
        val extentCount = partitions.sumOf { it.extents.size }
        val partitionBytes = ByteArray(52 * partitions.size)
        val extentBytes = ByteArray(24 * extentCount)
        val groupBytes = ByteArray(48)
        val blockBytes = ByteArray(64 * blockDeviceCount)

        putCString(groupBytes, 0, 36, "default")
        for (i in 0 until blockDeviceCount) {
            val base = i * 64
            putLong(blockBytes, base, firstLogicalSector)
            putInt(blockBytes, base + 8, 1024 * 1024)
            putLong(blockBytes, base + 16, fileSize)
            putCString(blockBytes, base + 24, 36, if (i == 0) "super" else "super_extra")
        }

        var extentIndex = 0
        partitions.forEachIndexed { index, partition ->
            val base = index * 52
            putCString(partitionBytes, base, 36, partition.name)
            putInt(partitionBytes, base + 36, partition.attributes)
            putInt(partitionBytes, base + 40, extentIndex)
            putInt(partitionBytes, base + 44, partition.extents.size)
            putInt(partitionBytes, base + 48, 0)
            partition.extents.forEach { extent ->
                val e = extentIndex * 24
                putLong(extentBytes, e, extent.numSectors)
                putInt(extentBytes, e + 8, extent.type)
                putLong(extentBytes, e + 12, extent.targetData)
                putInt(extentBytes, e + 20, extent.source)
                extentIndex++
            }
        }

        val tables = partitionBytes + extentBytes + groupBytes + blockBytes
        val headerSize = if (minor >= 2) 256 else 128
        val header = ByteArray(headerSize)
        putInt(header, 0, 0x414C5030)
        putShort(header, 4, 10)
        putShort(header, 6, minor)
        putInt(header, 8, headerSize)
        putInt(header, 44, tables.size)
        sha256(tables).copyInto(header, 48)

        putInt(header, 80, 0)
        putInt(header, 84, partitions.size)
        putInt(header, 88, 52)
        putInt(header, 92, partitionBytes.size)
        putInt(header, 96, extentCount)
        putInt(header, 100, 24)
        putInt(header, 104, partitionBytes.size + extentBytes.size)
        putInt(header, 108, 1)
        putInt(header, 112, 48)
        putInt(header, 116, partitionBytes.size + extentBytes.size + groupBytes.size)
        putInt(header, 120, blockDeviceCount)
        putInt(header, 124, 64)
        if (headerSize >= 132) putInt(header, 128, headerFlags)

        sha256(header.copyOf().also { it.fill(0, 12, 44) }).copyInto(header, 12)
        return header + tables
    }

    private fun wrapSparse(raw: ByteArray, blockSize: Int = 4096): ByteArray {
        require(raw.size % blockSize == 0)
        val blocks = raw.size / blockSize
        val out = ByteArrayOutputStream()
        writeLeInt(out, 0xED26FF3A.toInt())
        writeLeShort(out, 1)
        writeLeShort(out, 0)
        writeLeShort(out, 28)
        writeLeShort(out, 12)
        writeLeInt(out, blockSize)
        writeLeInt(out, blocks)
        writeLeInt(out, 1)
        writeLeInt(out, 0)
        writeLeShort(out, 0xCAC1)
        writeLeShort(out, 0)
        writeLeInt(out, blocks)
        writeLeInt(out, 12 + raw.size)
        out.write(raw)
        return out.toByteArray()
    }

    // ---- 小端写入手册 ----

    private fun putShort(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putInt(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun putLong(bytes: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) bytes[offset + i] = ((value ushr (8 * i)) and 0xFF).toByte()
    }

    private fun putCString(bytes: ByteArray, offset: Int, length: Int, value: String) {
        val raw = value.toByteArray(Charsets.US_ASCII)
        raw.copyInto(bytes, offset, 0, minOf(raw.size, length))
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

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun tempDir(): File = Files.createTempDirectory("ort-super").toFile()
}
