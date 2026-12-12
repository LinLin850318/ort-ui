package com.ortui.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SparseImageSourceTest {

    private fun tempDir(): File =
        File.createTempFile("sparse", "").let { it.delete(); it.mkdirs(); it }

    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
    private fun le32(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun header(totalBlocks: Int, totalChunks: Int, blockSize: Int = 4096): ByteArray {
        val b = ByteArray(28)
        System.arraycopy(le32(0xED26FF3A.toInt()), 0, b, 0, 4)
        System.arraycopy(le16(1), 0, b, 4, 2)
        System.arraycopy(le16(0), 0, b, 6, 2)
        System.arraycopy(le16(28), 0, b, 8, 2)
        System.arraycopy(le16(12), 0, b, 10, 2)
        System.arraycopy(le32(blockSize), 0, b, 12, 4)
        System.arraycopy(le32(totalBlocks), 0, b, 16, 4)
        System.arraycopy(le32(totalChunks), 0, b, 20, 4)
        System.arraycopy(le32(0), 0, b, 24, 4)
        return b
    }

    private fun chunk(type: Int, blocks: Int, payload: ByteArray?): ByteArray {
        val head = ByteArray(12)
        System.arraycopy(le32(type), 0, head, 0, 4)
        System.arraycopy(le32(blocks), 0, head, 4, 4)
        System.arraycopy(le32(12 + (payload?.size ?: 0)), 0, head, 8, 4)
        return head + (payload ?: ByteArray(0))
    }

    /** raw 1 块 + fill 2 块 + dontcare 1 块，共 4 块 16 KB。 */
    private fun buildSparse(file: File): ByteArray {
        val rawBlock = ByteArray(4096) { (it % 251).toByte() }
        val fill = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val bytes = header(4, 3) +
            chunk(0xCAC1, 1, rawBlock) +
            chunk(0xCAC2, 2, fill) +
            chunk(0xCAC3, 1, null)
        file.writeBytes(bytes)
        val expected = ByteArray(4 * 4096)
        rawBlock.copyInto(expected)
        for (i in 0 until 8192) expected[4096 + i] = fill[i % 4]
        return expected
    }

    @Test
    fun `reads raw fill and dont care chunks by logical offset`() {
        val dir = tempDir()
        try {
            val file = File(dir, "product.img")
            val expected = buildSparse(file)
            assertTrue(SparseImageSource.isSparse(file))
            SparseImageSource(file).use { src ->
                assertEquals(16384L, src.length)
                val out = ByteArray(16384)
                src.readFullyAt(0, out)
                assertArrayEquals(expected, out)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `reads that span chunk boundaries`() {
        val dir = tempDir()
        try {
            val file = File(dir, "vendor.img")
            val expected = buildSparse(file)
            SparseImageSource(file).use { src ->
                val out = ByteArray(6000)
                src.readFullyAt(3000, out, 0, out.size)
                assertArrayEquals(expected.copyOfRange(3000, 9000), out)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `rejects writes and out of range reads`() {
        val dir = tempDir()
        try {
            val file = File(dir, "system.img")
            buildSparse(file)
            SparseImageSource(file).use { src ->
                assertFalse(src.isWritable)
                try {
                    src.readFullyAt(16300, ByteArray(100), 0, 100)
                    throw AssertionError("越界读取应当失败")
                } catch (expected: java.io.IOException) {
                    // 明确抛出，不许静默返回零
                }
                try {
                    src.writeFullyAt(0, ByteArray(4), 0, 4)
                    throw AssertionError("sparse 不允许原位写")
                } catch (expected: UnsupportedOperationException) {
                    // ok
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `raw file is not sparse`() {
        val dir = tempDir()
        try {
            val file = File(dir, "raw.img")
            file.writeBytes(ByteArray(2048) { 0x5A })
            assertFalse(SparseImageSource.isSparse(file))
        } finally {
            dir.deleteRecursively()
        }
    }
}