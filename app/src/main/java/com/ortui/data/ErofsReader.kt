package com.ortui.data

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

class ErofsException(message: String) : Exception(message)

/**
 * 只读 EROFS。
 *
 * 为什么要有它：Android 12 之后 system / vendor 越来越多是 erofs，压缩率高、只读，正是
 * 动态分区要的样子。ext4 读不了它，而应用没有 mount 权限，所以只能按格式自己解。
 *
 * 覆盖：超级块、v0/v1 两种 inode、flat-plain 与 flat-inline 两种数据布局、目录项、软链接。
 * 不覆盖：压缩簇（lz4/lzma）与 chunk 文件——遇到会明确说"这是压缩镜像"，不假装读到。
 */
class ErofsReader(file: File) : Closeable {

    data class Inode(
        val nid: Long,
        val mode: Int,
        val size: Long,
        /** 0 flat-plain，2 flat-inline，1/3 压缩，4 分块。 */
        val layout: Int,
        /** flat-plain 的绝对块号，其他布局为 0。 */
        val rawBlock: Long,
        /** xattr 内联体计数，决定 inline 数据起点。 */
        val xattrIcount: Int,
        /** v1 扩展 inode：尺寸 64 位，头 64 字节。 */
        val v1: Boolean
    ) {
        val isDirectory: Boolean get() = mode and 0xF000 == 0x4000
        val isRegular: Boolean get() = mode and 0xF000 == 0x8000
        val isSymlink: Boolean get() = mode and 0xF000 == 0xA000
    }

    /** 压缩 inode 的 map header：算法、物理簇大小、压缩块数量。 */
    data class Compression(
        val algorithm: String,
        val clusterBytes: Int,
        val compressedBlocks: Long,
        val secondaryAlgorithm: String?
    )

    data class Entry(val name: String, val inode: Inode, val fileType: Int) {
        val isDirectory: Boolean get() = fileType == 2
    }

    private val raf = RandomAccessFile(file, "r")

    val blockSize: Int
    val volumeName: String
    val totalBlocks: Long
    private val metaBlkAddr: Long
    private val rootNid: Long
    private val featureIncompat: Int

    /** 压缩 / 分块特性位：有就说明镜像里存在读不了的部分，界面上要说出来。 */
    val compressed: Boolean
        get() = featureIncompat and (INCOMPAT_COMPR_CFGS or INCOMPAT_LZ4_0PADDING) != 0
    val chunked: Boolean get() = featureIncompat and INCOMPAT_CHUNKED_FILE != 0
    val fragmented: Boolean get() = featureIncompat and INCOMPAT_FRAGMENTS != 0

    init {
        if (raf.length() < 2048) {
            close()
            throw ErofsException("文件不足 2 KB，不是 erofs")
        }
        raf.seek(SUPER_OFFSET.toLong())
        val sb = ByteArray(128)
        raf.readFully(sb)
        if (le32(sb, 0) != MAGIC) {
            close()
            throw ErofsException("erofs magic 不匹配")
        }
        val bits = sb[12].toInt() and 0xFF
        if (bits !in 9..16) {
            close()
            throw ErofsException("块大小位宽 $bits 不合理")
        }
        blockSize = 1 shl bits
        rootNid = u16(sb, 14).toLong()
        totalBlocks = u32(sb, 36)
        metaBlkAddr = u32(sb, 40)
        volumeName = cstr(sb, 64, 16)
        featureIncompat = le32(sb, 80)
    }

    val root: Inode get() = inodeAt(rootNid) ?: throw ErofsException("根 inode 读不出来")

    /** 按路径取 inode；`/system/build.prop`、`build.prop` 都认。 */
    fun lookup(path: String): Inode? {
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() && it != "." }
        var current = root
        for (part in parts) {
            if (!current.isDirectory) return null
            val next = entries(current).firstOrNull { it.name == part } ?: return null
            current = next.inode
        }
        return current
    }

    fun entries(dir: Inode): List<Entry> {
        if (!dir.isDirectory) return emptyList()
        val data = runCatching { readBytes(dir, MAX_DIR_BYTES) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Entry>()
        var base = 0
        while (base + DIRENT_SIZE <= data.size) {
            val limit = minOf(base + blockSize, data.size)
            val span = limit - base
            if (span < DIRENT_SIZE) break
            val first = u16(data, base + 8)
            if (first < DIRENT_SIZE || first > span) break
            val count = first / DIRENT_SIZE
            for (i in 0 until count) {
                val at = base + i * DIRENT_SIZE
                if (at + DIRENT_SIZE > limit) break
                val nid = u64(data, at)
                val nameStart = u16(data, at + 8)
                val type = data[at + 10].toInt() and 0xFF
                val nameEnd = if (i + 1 < count) u16(data, at + DIRENT_SIZE + 8) else span
                if (nameStart < first || nameEnd > span || nameEnd <= nameStart) continue
                val name = String(data, base + nameStart, nameEnd - nameStart, Charsets.UTF_8)
                val ino = inodeAt(nid) ?: continue
                out += Entry(name, ino, type)
            }
            base = limit
        }
        return out
    }

    fun readText(path: String, maxBytes: Int = 1024 * 1024): String? {
        val ino = lookup(path) ?: return null
        if (ino.isDirectory) return null
        return readBytes(ino, maxBytes)?.toString(Charsets.UTF_8)
    }

    fun readText(ino: Inode, maxBytes: Int = 1024 * 1024): String? =
        readBytes(ino, maxBytes)?.toString(Charsets.UTF_8)

    fun readBytes(ino: Inode, maxBytes: Int = 1024 * 1024): ByteArray? {
        val length = minOf(ino.size, maxBytes.toLong()).toInt()
        if (length <= 0) return ByteArray(0)
        val start = when (ino.layout) {
            LAYOUT_PLAIN -> ino.rawBlock * blockSize
            LAYOUT_INLINE -> inlineOffset(ino)
            LAYOUT_COMPRESSED_FULL, LAYOUT_COMPRESSED_COMPACT -> {
                val info = runCatching { compressionOf(ino) }.getOrNull()
                val detail = if (info != null) {
                    "${info.algorithm}，${info.clusterBytes / 1024} KB 簇，${info.compressedBlocks} 个压缩块"
                } else {
                    "算法未知"
                }
                throw ErofsException("这条路径是压缩簇（$detail）：簇索引还没接上")
            }
            LAYOUT_CHUNK -> throw ErofsException("这条路径是分块文件，读不了：需要 chunk 索引")
            else -> throw ErofsException("未知数据布局 ${ino.layout}")
        }
        val tail = minOf(length.toLong(), raf.length() - start)
        if (tail <= 0) return null
        val out = ByteArray(tail.toInt())
        raf.seek(start)
        raf.readFully(out)
        return out
    }

    /** 压缩 inode 的 map header 在 inode 与 xattr 之后，共 8 字节。 */
    fun compressionOf(ino: Inode): Compression? {
        if (ino.layout != LAYOUT_COMPRESSED_FULL && ino.layout != LAYOUT_COMPRESSED_COMPACT) return null
        val at = inlineOffset(ino)
        if (at + 8 > raf.length()) return null
        val head = ByteArray(8)
        raf.seek(at)
        raf.readFully(head)
        return parseCompression(head, ino.rawBlock)
    }

    private fun inlineOffset(ino: Inode): Long {
        val inodeBytes = if (ino.v1) 64 else 32
        val xattr = if (ino.xattrIcount == 0) 0 else 12 + (ino.xattrIcount - 1) * 4
        return inodePos(ino.nid) + inodeBytes + xattr
    }

    fun inodeAt(nid: Long): Inode? {
        val pos = inodePos(nid)
        if (pos < 0 || pos + 32 > raf.length()) return null
        return runCatching {
            raf.seek(pos)
            val want = minOf(64L, raf.length() - pos).toInt()
            val buf = ByteArray(want)
            raf.readFully(buf)
            val format = u16(buf, 0)
            val v1 = format and 1 == 1
            val layout = (format ushr 1) and 7
            val xattrIcount = u16(buf, 2)
            val mode = u16(buf, 4)
            val size: Long
            val raw: Long
            if (v1) {
                size = u64(buf, 8)
                raw = u32(buf, 16)
            } else {
                size = u32(buf, 8)
                raw = u32(buf, 16)
            }
            Inode(nid, mode, size, layout, raw, xattrIcount, v1)
        }.getOrNull()
    }

    private fun inodePos(nid: Long): Long = metaBlkAddr * blockSize + nid * 32

    override fun close() {
        runCatching { raf.close() }
    }

    companion object {
        const val MAGIC = 0xE0F5E1E2.toInt()
        private const val SUPER_OFFSET = 1024
        private const val DIRENT_SIZE = 12
        private const val MAX_DIR_BYTES = 4 * 1024 * 1024

        const val LAYOUT_PLAIN = 0
        const val LAYOUT_COMPRESSED_FULL = 1
        const val LAYOUT_INLINE = 2
        const val LAYOUT_COMPRESSED_COMPACT = 3
        const val LAYOUT_CHUNK = 4

        private const val INCOMPAT_LZ4_0PADDING = 0x1
        private const val INCOMPAT_COMPR_CFGS = 0x2
        private const val INCOMPAT_CHUNKED_FILE = 0x8
        private const val INCOMPAT_FRAGMENTS = 0x40

        /**
         * map header（z_erofs_map_header）：
         * 0..3 保留，4..5 h_advise，6 h_algorithmtype（低 4 位主算法，高 4 位副算法），
         * 7 h_clusterbits（低 4 位，物理簇位数减 12）。
         */
        fun parseCompression(header: ByteArray, compressedBlocks: Long = 0): Compression? {
            if (header.size < 8) return null
            val advise = u16(header, 4)
            val types = header[6].toInt() and 0xFF
            val primary = types and 0x0F
            val secondary = (types ushr 4) and 0x0F
            val bits = (header[7].toInt() and 0x0F) + 12
            if (bits !in 12..20) return null
            return Compression(
                algorithm = algorithmName(primary),
                clusterBytes = 1 shl bits,
                compressedBlocks = compressedBlocks,
                secondaryAlgorithm = if (secondary == 0x0F) null else algorithmName(secondary)
            )
        }

        /** 0 = LZ4，1 = LZMA；其余是 EROFS 保留给未来编码器的编号。 */
        private fun algorithmName(code: Int): String = when (code) {
            0 -> "lz4"
            1 -> "lzma"
            else -> "算法$code"
        }

        fun isErofs(file: File): Boolean {
            if (!file.isFile || file.length() < 2048) return false
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(SUPER_OFFSET.toLong())
                    val head = ByteArray(4)
                    raf.readFully(head)
                    le32(head, 0) == MAGIC
                }
            }.getOrDefault(false)
        }

        private fun le32(b: ByteArray, at: Int): Int =
            (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

        private fun u16(b: ByteArray, at: Int): Int =
            (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

        private fun u32(b: ByteArray, at: Int): Long = le32(b, at).toLong() and 0xFFFFFFFFL

        private fun u64(b: ByteArray, at: Int): Long = u32(b, at) or (u32(b, at + 4) shl 32)

        private fun cstr(b: ByteArray, at: Int, len: Int): String {
            var end = at
            while (end < at + len && end < b.size && b[end].toInt() != 0) end++
            return String(b, at, end - at, Charsets.ISO_8859_1).filter { it.code in 32..126 }.trim()
        }
    }
}