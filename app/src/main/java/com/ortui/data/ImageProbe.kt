// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.RandomAccessFile

/**
 * What a single image file really is, read from its own bytes instead of its name.
 *
 * The importer used to decide a package was OpenHarmony because a file inside it was called
 * something with "ohos" in it, and then refused to boot it. A self-built image — or a ROM a
 * user renamed — fell into that hole. Everything here comes from the image header: the
 * filesystem magic, the volume label, the sparse header, the super geometry.
 */
object ImageProbe {

    data class Probe(
        val fs: String = "",
        val volume: String = "",
        /** An Android partition image: ext4/erofs/f2fs whose label is a partition we know. */
        val android: Boolean = false,
        val note: String = ""
    ) {
        val label: String
            get() = when {
                fs.isEmpty() -> ""
                volume.isEmpty() -> fs
                else -> "$fs（卷标 $volume）"
            }
    }

    /** Partition labels used by Android and by the images people actually flash. */
    private val partitions = setOf(
        "system", "vendor", "product", "system_ext", "odm", "my_product", "super",
        "userdata", "metadata", "cache", "oem", "cust", "mi_ext", "preload"
    )

    fun of(file: File): Probe {
        if (!file.isFile || file.length() < 4096) return Probe()
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(8)
                raf.readFully(head)
                val magic = String(head, Charsets.ISO_8859_1)
                if (magic.startsWith("ANDROID!")) return Probe("Android boot", "", true, "Android boot 镜像")

                if (UnpackFormats.leInt(head, 0) == UnpackFormats.SPARSE_MAGIC) {
                    // Magic 3aff26ed, then major/minor and a 12-byte file header.
                    val header = ByteArray(20)
                    raf.seek(0L)
                    raf.readFully(header)
                    val major = (header[4].toInt() and 0xFF) or ((header[5].toInt() and 0xFF) shl 8)
                    val blocks = UnpackFormats.leInt(header, 16).toLong() and 0xffffffffL
                    return Probe("sparse", "", true, "Android sparse v$major，$blocks 个块")
                }

                if (file.length() >= 4100L) {
                    raf.seek(4096L)
                    val lp = ByteArray(4)
                    raf.readFully(lp)
                    if (UnpackFormats.leInt(lp, 0) == 0x616C4467) {
                        return Probe("super", "", true, "动态分区 super（lpmetadata）")
                    }
                }

                if (file.length() >= 1024 + 1024) {
                    raf.seek(1024L)
                    val sb = ByteArray(1024)
                    raf.readFully(sb)
                    if (UnpackFormats.leInt(sb, 0) == 0xF2F52010.toInt()) {
                        return Probe("f2fs", "", true, "f2fs 分区镜像")
                    }
                    // ext4: magic 0xEF53 at 0x38 of the superblock, volume name at 0x78.
                    if ((sb[0x38].toInt() and 0xFF) == 0x53 && (sb[0x39].toInt() and 0xFF) == 0xEF) {
                        val volume = cString(sb, 0x78, 16)
                        val lower = volume.lowercase()
                        return Probe("ext4", volume, lower.isEmpty() || partitions.any { lower.contains(it) },
                            if (lower.isEmpty()) "ext4 分区镜像" else "ext4，卷标 $volume")
                    }
                    // erofs: magic at 1024, volume name 16 bytes at 0x40 of the superblock.
                    if (UnpackFormats.leInt(sb, 0) == 0xE0F5E1E2.toInt()) {
                        val volume = cString(sb, 0x40, 16)
                        val lower = volume.lowercase()
                        return Probe("erofs", volume, lower.isEmpty() || partitions.any { lower.contains(it) },
                            if (lower.isEmpty()) "erofs 分区镜像" else "erofs，卷标 $volume")
                    }
                }
                Probe()
            }
        }.getOrDefault(Probe())
    }

    /** C string inside a buffer, stopping at NUL and dropping control bytes. */
    private fun cString(buffer: ByteArray, offset: Int, length: Int): String {
        if (offset >= buffer.size) return ""
        val end = minOf(offset + length, buffer.size)
        var n = offset
        while (n < end && buffer[n].toInt() != 0) n++
        return String(buffer, offset, n - offset, Charsets.ISO_8859_1)
            .filter { it.code in 32..126 }
            .trim()
    }
}