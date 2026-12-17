// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * 分块镜像的随机读取抽象。
 *
 * 小米、OPPO 的 super.img / product.img 常在出厂包里以 Android sparse 格式存放：
 * liblp 的 metadata 在文件开头，extent 指向的却是「逻辑字节」，和 sparse 的块布局不一致。
 * 以前的做法是先把 sparse 整份展开成临时 raw 再解析，等于在手机存储上再放一份 8–12 GB，
 * 可用空间不够时就会在写入几 MB 之后失败（用户看到的就是「解到 8 MB 卡住」）。
 * 这里让上层按逻辑偏移读取，sparse 的分块在读取时即时展开/填零，不再产生临时整份拷贝。
 */
interface ImageSource : Closeable {
    /** 逻辑长度（sparse 展开后的字节数）。 */
    val length: Long

    /** 从逻辑偏移 [offset] 读满 [length] 字节；越界视为镜像损坏。 */
    fun readFullyAt(offset: Long, dst: ByteArray, off: Int = 0, len: Int = dst.size)

    /** 仅 raw 镜像可写；sparse 抛 [UnsupportedOperationException]。 */
    fun writeFullyAt(offset: Long, src: ByteArray, off: Int, len: Int)

    /** 落盘（仅 raw）。 */
    fun sync() {}

    val isWritable: Boolean get() = false
}

class RawImageSource(private val raf: RandomAccessFile) : ImageSource {
    override val length: Long get() = raf.length()
    override val isWritable: Boolean get() = true

    override fun readFullyAt(offset: Long, dst: ByteArray, off: Int, len: Int) {
        raf.seek(offset)
        raf.readFully(dst, off, len)
    }

    override fun writeFullyAt(offset: Long, src: ByteArray, off: Int, len: Int) {
        raf.seek(offset)
        raf.write(src, off, len)
    }

    override fun sync() = raf.fd.sync()
    override fun close() = raf.close()
}

/**
 * Android sparse（magic 0xED26FF3A）随机读取：只索引 chunk 头，不复制数据。
 * 支持 RAW / FILL / DON'T CARE / CRC32 四种 chunk。
 */
class SparseImageSource(private val file: File) : ImageSource {

    private class Chunk(val type: Int, val startBlock: Long, val blocks: Long, val dataOffset: Long)

    private val raf = RandomAccessFile(file, "r")
    private val blockSize: Int
    private var chunkHeaderSize: Int = 12
    private val chunks: List<Chunk>

    override val length: Long

    init {
        val header = ByteArray(28)
        raf.readFully(header)
        if (leInt(header, 0) != SPARSE_MAGIC) {
            raf.close()
            throw java.io.IOException("${file.name} 不是 Android sparse 镜像")
        }
        val fileHeaderSize = (header[8].toInt() and 0xFF) or ((header[9].toInt() and 0xFF) shl 8)
        chunkHeaderSize = (header[10].toInt() and 0xFF) or ((header[11].toInt() and 0xFF) shl 8)
        blockSize = leInt(header, 12)
        val totalBlocks = uInt(header, 16)
        val totalChunks = leInt(header, 20)
        if (blockSize <= 0 || blockSize > 1024 * 1024) {
            raf.close()
            throw java.io.IOException("${file.name} 的 sparse 块大小异常：$blockSize")
        }
        length = totalBlocks * blockSize
        val list = ArrayList<Chunk>(totalChunks.coerceAtMost(1 shl 20))
        var position = fileHeaderSize.toLong()
        var block = 0L
        val chunkHeader = ByteArray(chunkHeaderSize.coerceAtLeast(12))
        repeat(totalChunks) {
            raf.seek(position)
            raf.readFully(chunkHeader)
            val type = leInt(chunkHeader, 0)
            val blocks = uInt(chunkHeader, 4)
            val totalSize = leInt(chunkHeader, 8).toLong()
            val data = position + chunkHeaderSize
            list += Chunk(type, block, blocks, data)
            block += blocks
            position = data + (if (type == CHUNK_RAW) totalSize - chunkHeaderSize else 0)
        }
        chunks = list
    }

    override fun readFullyAt(offset: Long, dst: ByteArray, off: Int, len: Int) {
        if (offset < 0 || len < 0 || offset + len > length) {
            throw java.io.IOException("读取越界：$offset+$len，镜像长度 $length")
        }
        var done = 0
        var cursor = offset
        while (done < len) {
            val block = cursor / blockSize
            val inBlock = (cursor % blockSize).toInt()
            val take = minOf(len - done, blockSize - inBlock)
            fillBlock(block, dst, off + done, inBlock, take)
            done += take
            cursor += take
        }
    }

    private fun fillBlock(block: Long, dst: ByteArray, dstOff: Int, inBlock: Int, len: Int) {
        val chunk = findChunk(block) ?: run {
            java.util.Arrays.fill(dst, dstOff, dstOff + len, 0)
            return
        }
        when (chunk.type) {
            CHUNK_RAW -> {
                val base = chunk.dataOffset + (block - chunk.startBlock) * blockSize + inBlock
                raf.seek(base)
                raf.readFully(dst, dstOff, len)
            }
            CHUNK_FILL -> {
                val pattern = ByteArray(4)
                raf.seek(chunk.dataOffset)
                raf.readFully(pattern)
                val base = (block - chunk.startBlock) * blockSize + inBlock
                for (i in 0 until len) dst[dstOff + i] = pattern[((base + i) % 4).toInt()]
            }
            else -> java.util.Arrays.fill(dst, dstOff, dstOff + len, 0) // DONT_CARE / CRC32
        }
    }

    private fun findChunk(block: Long): Chunk? {
        var low = 0
        var high = chunks.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val c = chunks[mid]
            when {
                block < c.startBlock -> high = mid - 1
                block >= c.startBlock + c.blocks -> low = mid + 1
                else -> return c
            }
        }
        return null
    }

    override fun writeFullyAt(offset: Long, src: ByteArray, off: Int, len: Int) =
        throw UnsupportedOperationException("sparse 镜像不支持原位写入，请先转成 raw")

    override fun close() = raf.close()

    companion object {
        const val SPARSE_MAGIC = 0xED26FF3A.toInt()
        private const val CHUNK_RAW = 0xCAC1
        private const val CHUNK_FILL = 0xCAC2
        private const val CHUNK_DONT_CARE = 0xCAC3
        private const val CHUNK_CRC32 = 0xCAC4

        fun isSparse(file: File): Boolean {
            if (!file.isFile || file.length() < 28) return false
            return runCatching {
                RandomAccessFile(file, "r").use { f ->
                    val head = ByteArray(4)
                    f.readFully(head)
                    leInt(head, 0) == SPARSE_MAGIC
                }
            }.getOrDefault(false)
        }
    }
}

private fun leInt(b: ByteArray, at: Int): Int =
    (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
        ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

private fun uInt(b: ByteArray, at: Int): Long = leInt(b, at).toLong() and 0xFFFFFFFFL
