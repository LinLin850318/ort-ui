package com.ortui

import com.github.luben.zstd.ZstdOutputStream
import com.ortui.data.UnpackFormats
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.random.Random

/**
 * .new.dat.zst 的整条链路：zstd 解压后按 transfer.list 写入。
 * transfer.list 的块是 4096 字节，命令里 count 的单位是块数。
 */
class ZstdDatTest {

    private val block = 4096

    private fun zstd(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZstdOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    @Test
    fun plainDatReadsAsIs() {
        val payload = Random(9).nextBytes(block)
        val transfer = "4\n1\n0\nnew\n1 1\n"
        val target = Files.createTempFile("dat-plain", ".img").toFile()
        RandomAccessFile(target, "rw").use { out ->
            UnpackFormats.rebuildSystem(
                ByteArrayInputStream(transfer.toByteArray()),
                UnpackFormats.openDat("system.new.dat", ByteArrayInputStream(payload)),
                out,
                block
            )
        }
        assertArrayEquals(payload, target.readBytes())
        target.delete()
    }

    @Test
    fun zstdDatRebuildsSameBytes() {
        val payload = Random(7).nextBytes(block * 4)
        val transfer = """
            4
            3
            0
            new
            1 2
            0 1
        """.trimIndent()
        // 命令 1 写 2 块数据，命令 0 补 1 块零 -> 实际只用到 payload 的前 2 块。
        val compressed = zstd(payload)

        val target = Files.createTempFile("dat-zst", ".img").toFile()
        RandomAccessFile(target, "rw").use { out ->
            val transferStream = ByteArrayInputStream(transfer.toByteArray())
            val datStream = UnpackFormats.openDat("system.new.dat.zst", ByteArrayInputStream(compressed))
            UnpackFormats.rebuildSystem(transferStream, datStream, out, block)
        }
        val written = target.readBytes()
        assertEquals(block * 3, written.size)
        assertArrayEquals(payload.copyOfRange(0, block * 2), written.copyOfRange(0, block * 2))
        assertArrayEquals(ByteArray(block), written.copyOfRange(block * 2, block * 3))
        target.delete()
    }
}
