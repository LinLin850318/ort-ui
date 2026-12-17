// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * 不挂载地读 ext4。
 *
 * Android 应用没有 mount 权限，rootfs 也不该被改写，所以想知道 system.img 里到底是什么，
 * 只能自己读文件系统结构：超级块 → 块组描述符 → inode 表 → extent 树 → 目录项。
 * 只读、不信任损坏数据：任何一个字段越界都直接返回 null，不猜。
 *
 * 参考包里做同一件事的是一个链接了 libext2fs 的独立可执行文件；这里不搬它的二进制，
 * 只按同样的思路用 Kotlin 读同样几个结构，好处是能跑在单测里。
 */
class Ext4Reader(private val file: File) : Closeable {

    data class Entry(val name: String, val inode: Long, val isDir: Boolean)

    private val raf = RandomAccessFile(file, "r")

    val blockSize: Int
    val inodeSize: Int
    private val inodesPerGroup: Int
    private val inodeCount: Long
    private val groupCount: Int
    private val descSize: Int
    private val hasExtents: Boolean
    private val has64Bit: Boolean
    private val firstDataBlock: Long
    private val descTableBlock: Long

    init {
        if (file.length() < 2048) error("不是 ext4：文件太小")
        val sb = ByteArray(1024)
        raf.seek(1024)
        raf.readFully(sb)
        require(u16(sb, 56) == 0xEF53) { "不是 ext4：超级块魔数不对" }
        val logBlock = u32(sb, 24)
        blockSize = 1024 shl logBlock
        inodeCount = u32(sb, 0).toLong() and 0xffffffffL
        inodesPerGroup = u32(sb, 40)
        val rev = u32(sb, 76)
        inodeSize = if (rev >= 1) u16(sb, 88).coerceAtLeast(128) else 128
        val incompat = u32(sb, 96)
        hasExtents = incompat and 0x40 != 0
        has64Bit = incompat and 0x80 != 0
        descSize = if (has64Bit) u16(sb, 254).coerceAtLeast(32) else 32
        firstDataBlock = u32(sb, 20).toLong()
        descTableBlock = if (blockSize == 1024) 2L else 1L
        groupCount = ((inodeCount + inodesPerGroup - 1) / inodesPerGroup).toInt().coerceAtLeast(1)
    }

    /** 根目录的 inode 永远是 2。 */
    val root: Long get() = 2L

    fun lookup(path: String): Long? {
        var inode = root
        for (part in path.split('/').filter { it.isNotEmpty() && it != "." }) {
            val entry = list(inode).firstOrNull { it.name == part } ?: return null
            inode = entry.inode
        }
        return inode
    }

    fun isDirectory(inode: Long): Boolean = (mode(inode) and 0xF000) == 0x4000

    fun size(inode: Long): Long {
        val bytes = readInode(inode) ?: return 0
        val lo = u32(bytes, 4).toLong() and 0xffffffffL
        val high = u32(bytes, 108).toLong() and 0xffffffffL
        return if (isDirectory(inode)) lo else lo or (high shl 32)
    }

    fun list(inode: Long): List<Entry> {
        if (!isDirectory(inode)) return emptyList()
        val data = read(inode, 16 * 1024 * 1024) ?: return emptyList()
        val out = mutableListOf<Entry>()
        var offset = 0
        while (offset + 8 <= data.size) {
            val child = u32(data, offset).toLong() and 0xffffffffL
            val recLen = u16(data, offset + 4)
            val nameLen = data[offset + 6].toInt() and 0xFF
            if (recLen < 8 || offset + recLen > data.size) break
            if (child != 0L && nameLen in 1..255 && offset + 8 + nameLen <= data.size) {
                val name = String(data, offset + 8, nameLen, Charsets.UTF_8)
                if (name != "." && name != "..") {
                    val type = data[offset + 7].toInt() and 0xFF
                    out += Entry(name, child, type == 2 || isDirectory(child))
                }
            }
            offset += recLen
        }
        return out
    }

    /** 读整个文件（有上限，防止把 8 GB 的 system.img 里的大文件一次读进来）。 */
    fun read(inode: Long, max: Int = 4 * 1024 * 1024): ByteArray? {
        val bytes = readInode(inode) ?: return null
        val length = size(inode).coerceAtMost(max.toLong()).toInt()
        if (length <= 0) return ByteArray(0)
        val out = ByteArray(length)
        var written = 0
        forEachDataBlock(bytes) { _, physical ->
            if (written < length) {
                val n = minOf(blockSize, length - written)
                runCatching {
                    raf.seek(physical * blockSize)
                    raf.readFully(out, written, n)
                    written += n
                }
            }
        }
        return out.copyOf(written)
    }

    fun readText(path: String, max: Int = 1024 * 1024): String? {
        val inode = lookup(path) ?: return null
        val data = read(inode, max) ?: return null
        return String(data, Charsets.UTF_8)
    }

    // ---- 结构解析 ----

    private fun readInode(inode: Long): ByteArray? {
        if (inode <= 0 || inode > inodeCount) return null
        val group = ((inode - 1) / inodesPerGroup).toInt()
        val index = (inode - 1) % inodesPerGroup
        if (group >= groupCount) return null
        val table = inodeTableBlock(group) ?: return null
        val offset = table * blockSize + index * inodeSize
        if (offset + inodeSize > file.length()) return null
        val bytes = ByteArray(inodeSize)
        raf.seek(offset)
        raf.readFully(bytes)
        return bytes
    }

    private fun inodeTableBlock(group: Int): Long? {
        val descOffset = descTableBlock * blockSize + group.toLong() * descSize
        if (descOffset + descSize > file.length()) return null
        val desc = ByteArray(descSize)
        raf.seek(descOffset)
        raf.readFully(desc)
        val lo = u32(desc, 8).toLong() and 0xffffffffL
        val hi = if (has64Bit && descSize >= 44) (u32(desc, 40).toLong() and 0xffffffffL) else 0L
        val table = lo or (hi shl 32)
        return if (table == 0L) null else table
    }

    private fun mode(inode: Long): Int {
        val bytes = readInode(inode) ?: return 0
        return u16(bytes, 0)
    }

    /** 逐个数据块回调 (逻辑块号, 物理块号)；extent 树与经典间接块都走这里。 */
    private fun forEachDataBlock(inode: ByteArray, sink: (Int, Long) -> Unit) {
        val iBlock = ByteArray(60)
        System.arraycopy(inode, 40, iBlock, 0, 60)
        if (hasExtents && u16(iBlock, 0) == 0xF30A) {
            walkExtents(iBlock, 0, sink, IntArray(1))
            return
        }
        // 老式 direct 块（12 个）；ext4 几乎总是 extent，这里只是不放弃。
        var logical = 0
        for (i in 0 until 12) {
            val block = u32(iBlock, i * 4).toLong() and 0xffffffffL
            if (block == 0L) continue
            sink(logical++, block)
        }
    }

    private fun walkExtents(node: ByteArray, offset: Int, sink: (Int, Long) -> Unit, logical: IntArray) {
        if (u16(node, offset) != 0xF30A) return
        val entries = u16(node, offset + 2)
        val depth = u16(node, offset + 6)
        for (i in 0 until entries) {
            val at = offset + 12 + i * 12
            if (at + 12 > node.size) return
            if (depth == 0) {
                val len = u16(node, at + 4) and 0x7FFF
                val startHi = u16(node, at + 6).toLong()
                val startLo = u32(node, at + 8).toLong() and 0xffffffffL
                val start = startLo or (startHi shl 32)
                for (k in 0 until len) sink(logical[0]++, start + k)
            } else {
                val leaf = (u32(node, at + 4).toLong() and 0xffffffffL) or
                    ((u16(node, at + 8).toLong()) shl 32)
                if (leaf == 0L || leaf * blockSize >= file.length()) continue
                val child = ByteArray(blockSize)
                raf.seek(leaf * blockSize)
                raf.readFully(child)
                walkExtents(child, 0, sink, logical)
            }
        }
    }

    override fun close() {
        runCatching { raf.close() }
    }

    private fun u16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
}