// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import java.io.File
import java.io.RandomAccessFile

/**
 * ELF PT_LOAD 对齐检查，用于 16 KB page size 设备。
 *
 * Android 15+ 的 16 KB 页设备要求 APK 里的每个 native ELF 的 LOAD 段
 * `p_align >= 16384`，且 `p_offset` 与 `p_vaddr` 对 16 KB 同余，否则
 * 动态链接器无法映射。这里只读文件头，不修改任何二进制。
 */
data class ElfAlignment(
    val isElf: Boolean,
    val is64Bit: Boolean,
    val loadAlignments: List<Long>,
    val offsetsCongruent: Boolean
) {
    val minimumAlignment: Long get() = loadAlignments.minOrNull() ?: 0L

    fun compatibleWith(pageSize: Long): Boolean =
        isElf && pageSize > 0 && minimumAlignment >= pageSize && offsetsCongruent

    fun describe(): String = when {
        !isElf -> "不是 ELF"
        loadAlignments.isEmpty() -> "没有 PT_LOAD 段"
        else -> "LOAD 对齐 " + loadAlignments.distinct().sorted().joinToString("/") {
            if (it % 1024 == 0L) "${it / 1024} KB" else "0x${it.toString(16)}"
        } + if (offsetsCongruent) " · 偏移与地址同余" else " · 偏移与地址不同余"
    }
}

object ElfAlignmentChecker {

    const val PAGE_4K = 4096L
    const val PAGE_16K = 16384L
    private const val PT_LOAD = 1

    fun check(file: File): ElfAlignment {
        val notElf = ElfAlignment(false, false, emptyList(), false)
        if (!file.isFile || file.length() < 52) return notElf
        RandomAccessFile(file, "r").use { raf ->
            val ident = ByteArray(16)
            raf.readFully(ident)
            if (ident[0].toInt() and 0xFF != 0x7F || ident[1] != 'E'.code.toByte() ||
                ident[2] != 'L'.code.toByte() || ident[3] != 'F'.code.toByte()
            ) return notElf
            val is64 = ident[4].toInt() == 2
            val littleEndian = ident[5].toInt() == 1
            val header = ByteArray(if (is64) 64 else 52)
            raf.seek(0)
            raf.readFully(header)
            val readInt = { offset: Int, size: Int ->
                var value = 0L
                for (i in 0 until size) {
                    val index = if (littleEndian) offset + i else offset + (size - 1 - i)
                    value = value or ((header[index].toLong() and 0xFF) shl (8 * i))
                }
                value
            }
            val phoff = readInt(if (is64) 32 else 28, if (is64) 8 else 4)
            val phentsize = readInt(if (is64) 54 else 42, 2)
            val phnum = readInt(if (is64) 56 else 44, 2)
            if (phoff <= 0 || phentsize <= 0 || phnum <= 0) {
                return ElfAlignment(true, is64, emptyList(), true)
            }
            val alignments = mutableListOf<Long>()
            var congruent = true
            val ph = ByteArray(phentsize.toInt())
            for (index in 0 until phnum.toInt()) {
                raf.seek(phoff + index * phentsize)
                raf.readFully(ph)
                fun field(offset: Int, size: Int): Long {
                    var value = 0L
                    for (i in 0 until size) {
                        val at = if (littleEndian) offset + i else offset + (size - 1 - i)
                        value = value or ((ph[at].toLong() and 0xFF) shl (8 * i))
                    }
                    return value
                }
                val type = field(0, 4)
                if (type != PT_LOAD.toLong()) continue
                val offset = field(if (is64) 8 else 4, if (is64) 8 else 4)
                val vaddr = field(if (is64) 16 else 8, if (is64) 8 else 4)
                val align = field(if (is64) 48 else 28, if (is64) 8 else 4)
                alignments += align
                if (align > 0 && (vaddr - offset).mod(PAGE_16K) != 0L) congruent = false
            }
            return ElfAlignment(true, is64, alignments, congruent)
        }
    }
}
