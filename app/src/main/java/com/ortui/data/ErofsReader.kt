// SPDX-License-Identifier: AGPL-3.0-or-later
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

    /** packed inode 的 nid：小文件被整体搬进去时，数据要从这里取。 */
    private val packedNid: Long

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
        packedNid = if (sb.size >= 104) u64(sb, 96) else 0L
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
            LAYOUT_COMPRESSED_FULL, LAYOUT_COMPRESSED_COMPACT -> return readCompressed(ino, length)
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


    // ---- 压缩簇：lcluster 索引 → 物理簇 → lz4 解块 ----
    //
    // 这一段是照着 EROFS 内核/erofs-utils 的 zmap 逻辑实现的：
    //   1. 每个逻辑簇（lcluster）在索引区有一条记录，说明它是原样数据（PLAIN）、
    //      压缩块的头部（HEAD1），还是被前面某个压缩块覆盖的后续簇（NONHEAD）。
    //   2. 索引区有两种排法：老的每簇 8 字节固定记录（layout 1），
    //      新的把多条记录压成 4 字节/2 字节的小组（layout 3）。
    //   3. HEAD 的物理簇可能含多个数据块（big pcluster），压缩块长度由紧随其后的
    //      NONHEAD 记录里的 CBLKCNT 给出，或者退回一个逻辑簇。

    private data class Record(
        val type: Int,
        val clusterOfs: Int = 0,
        val pblk: Long = 0,
        val compressedBlocks: Long = 0,
        val delta0: Int = 0,
        val delta1: Int = 0
    )

    private fun mapHeader(ino: Inode): ByteArray {
        val at = (inlineOffset(ino) + 7) / 8 * 8
        val head = ByteArray(8)
        raf.seek(at)
        raf.readFully(head)
        return head
    }

    private fun readCompressed(ino: Inode, length: Int): ByteArray {
        val head = mapHeader(ino)
        val advise = u16(head, 4)
        val types = head[6].toInt() and 0xFF
        val primary = types and 0x0F
        val secondary = (types ushr 4) and 0x0F
        if (primary != ALG_LZ4 || (secondary != 0x0F && secondary != ALG_LZ4)) {
            throw ErofsException("这条路径用的是 ${algorithmName(primary)}+${algorithmName(secondary)} 压缩，只接了 lz4")
        }
        if (head[7].toInt() and 0x80 != 0) {
            // 整文件被搬进 packed inode 的镜像（mkfs -Efragments）：数据块和索引是交织排的，
            // 目前只能给出位置，读不出来。
            throw ErofsException("这条路径被搬进了 packed inode（片段镜像），暂不支持读取")
        }
        val bits = (head[7].toInt() and 0x07) + 12
        if (bits !in 12..20) throw ErofsException("逻辑簇位数不合理：$bits")
        val lsize = 1 shl bits
        val logical = (ino.size + lsize - 1) / lsize
        val out = ByteArray(length)
        var lcn = 0L
        // 顺序读整文件时，下一个压缩块紧挨着上一个；索引里算出来的块号越界时用它兜底。
        var nextPblk = -1L
        while (lcn < logical && lcn * lsize < length) {
            val at = lcn * lsize
            val rec = record(ino, advise, bits, lcn)
            when (rec.type) {
                TYPE_PLAIN -> {
                    val take = minOf(lsize.toLong(), ino.size - at).toInt()
                    val copy = minOf(take, length - at.toInt())
                    val start = rec.pblk * blockSize + rec.clusterOfs
                    raf.seek(start)
                    val buf = ByteArray(copy)
                    raf.readFully(buf)
                    System.arraycopy(buf, 0, out, at.toInt(), copy)
                    lcn++
                }
                TYPE_HEAD1 -> {
                    val packedBlocks = compressedBlocksOf(ino, advise, bits, lcn, rec)
                    val pblk = if (rec.pblk in 0 until totalBlocks && rec.pblk + packedBlocks <= totalBlocks) {
                        rec.pblk
                    } else {
                        nextPblk
                    }
                    if (pblk < 0) throw ErofsException("簇 $lcn 的物理块号越界：${rec.pblk}")
                    nextPblk = pblk + packedBlocks
                    val packed = ByteArray((packedBlocks * blockSize).toInt())
                    raf.seek(pblk * blockSize)
                    if (pblk * blockSize + packed.size > raf.length()) {
                        throw ErofsException("簇 $lcn 的压缩块超出镜像末尾（物理块 $pblk）")
                    }
                    raf.readFully(packed)
                    // LZ4_0PADDING：压缩块靠块尾放、前面补零。老镜像没有这个特性位，
                    // 数据就是从块首开始的，硬去零会把 token 吃掉。
                    var margin = 0
                    if (featureIncompat and INCOMPAT_LZ4_0PADDING != 0) {
                        while (margin < packed.size && packed[margin].toInt() == 0) margin++
                    }
                    if (margin >= packed.size) throw ErofsException("簇 $lcn 的压缩块全是零，解不了")
                    val bound = (length - at.toInt()).coerceAtLeast(1)
                    val plain = try {
                        Lz4Block.decompressTo(packed, margin, packed.size - margin, bound)
                    } catch (e: Lz4Block.Lz4Exception) {
                        throw ErofsException(
                            "簇 $lcn 解压失败（物理块 $pblk，${packedBlocks} 块，起点 $margin）：${e.message}"
                        )
                    }
                    val from = rec.clusterOfs
                    val copy = minOf(plain.size - from, length - at.toInt())
                    if (copy > 0) System.arraycopy(plain, from, out, at.toInt(), copy)
                    // 一个 big pcluster 可以覆盖好几个逻辑簇，按实际解出的字节数往前跳。
                    val covered = (at + (plain.size - from).toLong() + lsize - 1) / lsize
                    lcn = maxOf(lcn + 1, covered)
                }
                TYPE_HEAD2 -> throw ErofsException("这条路径的第二段算法还没接：${algorithmName(secondary)}")
                else -> lcn++ // NONHEAD 落在这里说明上一段已经覆盖过了，跳过
            }
        }
        return out
    }

    private fun compressedBlocksOf(ino: Inode, advise: Int, bits: Int, lcn: Long, rec: Record): Long {
        if (advise and ADVISE_BIG_PCLUSTER_1 == 0) return 1L shl (bits - BLOCK_SHIFT)
        if (rec.compressedBlocks > 0) return rec.compressedBlocks
        val next = record(ino, advise, bits, lcn + 1)
        return when (next.type) {
            TYPE_PLAIN, TYPE_HEAD1 -> 1L shl (bits - BLOCK_SHIFT)
            TYPE_NONHEAD -> if (next.delta0 == 1 && next.compressedBlocks > 0) {
                next.compressedBlocks
            } else {
                throw ErofsException("压缩块后面没有 CBLKCNT，长度算不出来（簇 $lcn）")
            }
            else -> throw ErofsException("压缩块后面是未知类型 ${next.type}（簇 $lcn）")
        }
    }

    /** 一条 lcluster 记录。layout 3 走压缩索引，layout 1 走 8 字节固定记录。 */
    private fun record(ino: Inode, advise: Int, bits: Int, lcn: Long, lookahead: Boolean = false): Record {
        val inodeEnd = inodePos(ino.nid) + (if (ino.v1) 64 else 32) + xattrBytes(ino)
        return if (ino.layout == LAYOUT_COMPRESSED_COMPACT) {
            compactedRecord(inodeEnd, advise, bits, ino.size, lcn, lookahead)
        } else {
            legacyRecord(inodeEnd, advise, bits, ino.size, lcn)
        }
    }

    private fun legacyRecord(inodeEnd: Long, advise: Int, bits: Int, size: Long, lcn: Long): Record {
        val base = (inodeEnd + 7) / 8 * 8 + 16 // 8 字节 map header + 8 字节保留
        val pos = base + lcn * 8
        if (lcn < 0 || (size + (1L shl bits) - 1) / (1L shl bits) <= lcn) return Record(TYPE_PLAIN)
        val buf = blockAt(pos)
        val off = (pos % blockSize).toInt()
        if (off + 8 > buf.size) throw ErofsException("压缩索引越界（簇 $lcn）")
        val diAdvise = u16(buf, off)
        val type = diAdvise and 0x03
        return if (type == TYPE_NONHEAD) {
            var delta0 = u16(buf, off + 4)
            var compressed = 0L
            if (delta0 and CBLKCNT != 0) {
                if (advise and ADVISE_BIG_PCLUSTER_1 == 0) throw ErofsException("簇 $lcn 标了 CBLKCNT 但文件没开 big pcluster")
                compressed = (delta0 and CBLKCNT.inv()).toLong()
                delta0 = 1
            }
            Record(TYPE_NONHEAD, 1 shl bits, delta0 = delta0, delta1 = u16(buf, off + 6), compressedBlocks = compressed)
        } else {
            Record(type, u16(buf, off + 2), u32(buf, off + 4))
        }
    }

    /**
     * layout 3 的索引：4 字节记录按 2 条一组（8 字节组尾 4 字节是物理块号基准），
     * 打开了 compacted_2B 时中间还有 16 条一组、每条 2 字节的紧凑段。
     */
    private fun compactedRecord(
        inodeEnd: Long,
        advise: Int,
        bits: Int,
        size: Long,
        lcn: Long,
        lookahead: Boolean
    ): Record {
        val lsize = 1L shl bits
        val total = (size + lsize - 1) / lsize
        if (lcn < 0 || lcn >= total) return Record(TYPE_PLAIN)
        val ebase = (inodeEnd + 7) / 8 * 8 + 8
        var initial4b = ((32 - ebase % 32) / 4).toInt()
        if (initial4b == 8) initial4b = 0
        val compacted2b = if (advise and ADVISE_COMPACTED_2B != 0 && initial4b < total) {
            ((total - initial4b) / 16 * 16).toInt()
        } else {
            0
        }
        var shift: Int
        var pos: Long
        var index = lcn
        if (index < initial4b) {
            shift = 2
            pos = ebase + index * 4
        } else {
            index -= initial4b
            if (index < compacted2b) {
                shift = 1
                pos = ebase + initial4b * 4L + index * 2
            } else {
                index -= compacted2b
                shift = 2
                pos = ebase + initial4b * 4L + compacted2b * 2L + index * 4
            }
        }
        return unpackCompacted(advise, bits, pos, shift, lookahead)
    }

    private fun unpackCompacted(advise: Int, bits: Int, pos: Long, shift: Int, lookahead: Boolean): Record {
        val vcnt: Int
        if (shift == 2 && bits <= 14) vcnt = 2
        else if (shift == 1 && bits <= 12) vcnt = 16
        else throw ErofsException("压缩索引的组合没接：${1 shl shift} 字节记录、${1 shl bits} 字节簇")
        val big = advise and ADVISE_BIG_PCLUSTER_1 != 0
        val loBits = maxOf(bits, 12) // 至少 12 位，CBLKCNT 在第 11 位
        val encodeBits = ((vcnt shl shift) - 4) * 8 / vcnt
        val buf = blockAt(pos)
        val eofs = (pos % blockSize).toInt()
        val base = eofs / (vcnt shl shift) * (vcnt shl shift)
        var i = (eofs - base) shr shift

        var (lo, type) = decodeCompacted(buf, base, encodeBits * i, loBits)
        if (type == TYPE_NONHEAD) {
            var delta1 = 0
            if (lookahead) delta1 = compactedLaDistance(buf, base, encodeBits, vcnt, loBits, i)
            if (lo and CBLKCNT != 0) {
                if (!big) throw ErofsException("紧凑索引标了 CBLKCNT 但文件没开 big pcluster")
                return Record(TYPE_NONHEAD, 1 shl bits, delta0 = 1, delta1 = delta1, compressedBlocks = (lo and CBLKCNT.inv()).toLong())
            }
            if (i + 1 != vcnt) {
                return Record(TYPE_NONHEAD, 1 shl bits, delta0 = lo, delta1 = delta1)
            }
            // 一组里的最后一条存的是到下个 HEAD 的距离，前一条才是回看距离。
            val (prevLo, prevType) = decodeCompacted(buf, base, encodeBits * (i - 1), loBits)
            val d0 = when {
                prevType != TYPE_NONHEAD -> 0
                prevLo and CBLKCNT != 0 -> 1
                else -> prevLo
            }
            return Record(TYPE_NONHEAD, 1 shl bits, delta0 = d0 + 1, delta1 = delta1)
        }

        var nblk = 0L
        if (!big) {
            nblk = 1
            while (i > 0) {
                i--
                val (l, t) = decodeCompacted(buf, base, encodeBits * i, loBits)
                if (t == TYPE_NONHEAD) i -= l
                if (i >= 0) nblk++
            }
        } else {
            while (i > 0) {
                i--
                val (l, t) = decodeCompacted(buf, base, encodeBits * i, loBits)
                if (t == TYPE_NONHEAD) {
                    if (l and CBLKCNT != 0) {
                        i--
                        nblk += (l and CBLKCNT.inv()).toLong()
                        continue
                    }
                    if (l <= 1) throw ErofsException("紧凑索引里的回看距离不合法：$l")
                    i -= l - 2
                    continue
                }
                nblk++
            }
        }
        val tail = base + (vcnt shl shift) - 4
        val pblk = u32(buf, tail) + nblk
        return Record(type, lo, pblk)
    }

    private fun compactedLaDistance(buf: ByteArray, base: Int, encodeBits: Int, vcnt: Int, loBits: Int, start: Int): Int {
        var i = start
        var d1 = 0
        var lo: Int
        do {
            val (l, t) = decodeCompacted(buf, base, encodeBits * i, loBits)
            lo = l
            if (t != TYPE_NONHEAD) return d1
            d1++
            i++
        } while (i < vcnt)
        if (lo and CBLKCNT == 0) d1 += lo - 1
        return d1
    }

    /** 一条记录的小端位域：低位是值，接着 2 位是类型。 */
    private fun decodeCompacted(buf: ByteArray, base: Int, bitPos: Int, loBits: Int): Pair<Int, Int> {
        val at = base + bitPos / 8
        if (at + 4 > buf.size) throw ErofsException("压缩索引越过块尾")
        val v = (u32(buf, at) ushr (bitPos and 7)).toInt()
        val lo = v and ((1 shl loBits) - 1)
        val type = (v ushr loBits) and 0x03
        return lo to type
    }

    private fun xattrBytes(ino: Inode): Int =
        if (ino.xattrIcount == 0) 0 else 12 + (ino.xattrIcount - 1) * 4

    private fun blockAt(pos: Long): ByteArray {
        val start = pos / blockSize * blockSize
        val buf = ByteArray(blockSize)
        raf.seek(start)
        val want = minOf(blockSize.toLong(), raf.length() - start)
        if (want <= 0) throw ErofsException("压缩索引超出文件")
        raf.readFully(buf, 0, want.toInt())
        return buf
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

        private const val ALG_LZ4 = 0
        private const val BLOCK_SHIFT = 12
        private const val TYPE_PLAIN = 0
        private const val TYPE_HEAD1 = 1
        private const val TYPE_NONHEAD = 2
        private const val TYPE_HEAD2 = 3
        private const val CBLKCNT = 1 shl 11
        private const val ADVISE_COMPACTED_2B = 0x0001
        private const val ADVISE_BIG_PCLUSTER_1 = 0x0002

        private const val INCOMPAT_LZ4_0PADDING = 0x1
        private const val INCOMPAT_COMPR_CFGS = 0x2
        private const val INCOMPAT_CHUNKED_FILE = 0x4
        private const val INCOMPAT_ZTAILPACKING = 0x10
        private const val INCOMPAT_FRAGMENTS = 0x20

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
            // h_clusterbits：低 3 位是逻辑簇位数减 12，bit7 表示整文件搬进 packed inode。
            val bits = (header[7].toInt() and 0x07) + 12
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