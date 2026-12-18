package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LZ4 块解压与 EROFS 压缩头解析。
 *
 * 断言用的是手写的合法块，覆盖三条最容易写错的路：纯字面量、带匹配、重叠匹配（RLE）。
 * 压缩簇的完整解码还没接，所以这里只保证"解压器本身是对的"。
 */
class Lz4BlockTest {

    @Test
    fun `literal only block`() {
        val block = byteArrayOf(0x40, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 'd'.code.toByte())
        assertEquals("abcd", String(Lz4Block.decompress(block, 0, block.size, 4)))
    }

    @Test
    fun `literal length extension`() {
        val text = "0123456789abcdefghij" // 20 字节
        val block = ByteArray(2 + 20)
        block[0] = 0xF0.toByte() // 15 + 扩展
        block[1] = 5            // 15 + 5 = 20
        text.toByteArray().copyInto(block, 2)
        assertEquals(text, String(Lz4Block.decompress(block, 0, block.size, 20)))
    }

    @Test
    fun `match repeats earlier bytes`() {
        // "abc" + 以距离 3 匹配 6 字节 => "abcabcabc"
        val block = byteArrayOf(
            0x32, // 字面量 3，匹配长度 6-4=2
            'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(),
            0x03, 0x00 // 距离 3（小端）
        )
        assertEquals("abcabcabc", String(Lz4Block.decompress(block, 0, block.size, 9)))
    }

    @Test
    fun `overlapping match is an rle`() {
        val block = byteArrayOf(
            0x15, // 字面量 1，匹配长度 9-4=5
            'a'.code.toByte(),
            0x01, 0x00 // 距离 1
        )
        assertEquals("aaaaaaaaaa", String(Lz4Block.decompress(block, 0, block.size, 10)))
    }

    @Test
    fun `broken blocks are refused not guessed`() {
        val truncated = byteArrayOf(0x50, 'a'.code.toByte(), 'b'.code.toByte())
        var threw = false
        try {
            Lz4Block.decompress(truncated, 0, truncated.size, 5)
        } catch (e: Lz4Block.Lz4Exception) {
            threw = true
        }
        assertTrue("字面量不够就该抛异常", threw)

        val good = byteArrayOf(0x40, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 'd'.code.toByte())
        var sizeMismatch = false
        try {
            Lz4Block.decompress(good, 0, good.size, 6)
        } catch (e: Lz4Block.Lz4Exception) {
            sizeMismatch = true
        }
        assertTrue("解压长度对不上就该抛异常", sizeMismatch)
    }

    @Test
    fun `erofs compression header names the algorithm and cluster`() {
        // 低 4 位是主算法 lz4（0），高 4 位是副算法 none（0xF），簇位数 4 => 64 KB
        val lz4 = byteArrayOf(0, 0, 0, 0, 0, 0, 0xF0.toByte(), 0x04)
        val parsed = ErofsReader.parseCompression(lz4, compressedBlocks = 12)!!
        assertEquals("lz4", parsed.algorithm)
        assertEquals(64 * 1024, parsed.clusterBytes)
        assertEquals(12L, parsed.compressedBlocks)
        assertNull(parsed.secondaryAlgorithm)

        // 主算法 lzma（1）
        val lzma = byteArrayOf(0, 0, 0, 0, 0, 0, 0xF1.toByte(), 0x00)
        assertEquals("lzma", ErofsReader.parseCompression(lzma)!!.algorithm)
        assertEquals(4096, ErofsReader.parseCompression(lzma)!!.clusterBytes)

        // h_clusterbits 只有低 3 位有效（bit7 是 packed inode 标记）：
        // 0x0F 的低 3 位是 7，对应 512 KB 簇，不是"非法值"。
        val seven = byteArrayOf(0, 0, 0, 0, 0, 0, 0xF0.toByte(), 0x0F)
        assertEquals(512 * 1024, ErofsReader.parseCompression(seven)!!.clusterBytes)
    }
}