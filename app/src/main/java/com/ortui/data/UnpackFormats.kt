// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

enum class ImageFormat(val label: String, val mountable: Boolean, val bootable: Boolean) {
    EXT4("ext4", true, false),
    F2FS("f2fs", true, false),
    BOOT("Android boot", false, false),
    SPARSE("Android sparse", false, false),
    QCOW2("qcow2", false, true),
    ISO("ISO 光盘镜像", false, true),
    VHD("VHD 虚拟磁盘", false, true),
    VHDX("VHDX 虚拟磁盘", false, true),
    VMDK("VMDK 虚拟磁盘", false, true),
    VDI("VDI 虚拟磁盘", false, true),
    RAW("raw", false, false),
    UNKNOWN("未知", false, false)
}

/**
 * 与 Android 无关的纯 JVM 镜像格式处理，单元测试直接覆盖。
 */
object UnpackFormats {

    val SPARSE_MAGIC: Int = 0xED26FF3A.toInt()
    const val BLOCK = 4096

    fun isSparse(bytes: ByteArray): Boolean =
        bytes.size >= 4 && leInt(bytes, 0) == SPARSE_MAGIC

    fun isIso(file: File): Boolean {
        if (!file.isFile || file.length() < 32774L) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(32769L)
                val magic = ByteArray(5)
                raf.readFully(magic)
                String(magic, Charsets.ISO_8859_1) == "CD001"
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 只有带 MBR（0x55AA）或 GPT（EFI PART）签名的 raw 文件才可能是完整磁盘。
     * ext4/f2fs 分区镜像即使能挂载，也不能直接被 BIOS/UEFI 当成启动盘。
     */
    fun isWholeDisk(file: File): Boolean {
        if (!file.isFile || file.length() < 520L) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(510L)
                val mbr = ByteArray(2)
                raf.readFully(mbr)
                if (mbr[0].toInt() == 0x55 && (mbr[1].toInt() and 0xFF) == 0xAA) return true
                if (file.length() >= 520L) {
                    raf.seek(512L)
                    val gpt = ByteArray(8)
                    raf.readFully(gpt)
                    if (String(gpt, Charsets.ISO_8859_1) == "EFI PART") return true
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun detect(file: File): ImageFormat {
        if (!file.isFile || file.length() < 8) return ImageFormat.UNKNOWN
        if (isIso(file)) return ImageFormat.ISO
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(8)
            raf.readFully(head)
            if (String(head, Charsets.ISO_8859_1).startsWith("ANDROID!")) return ImageFormat.BOOT
            if (String(head, Charsets.ISO_8859_1).startsWith("QFI\u00fb")) return ImageFormat.QCOW2
            if (leInt(head, 0) == SPARSE_MAGIC) return ImageFormat.SPARSE
            if (String(head, 0, 8, Charsets.ISO_8859_1) == "vhdxfile") return ImageFormat.VHDX
            if (String(head, 0, 4, Charsets.ISO_8859_1) == "KDMV") return ImageFormat.VMDK
            if ((head[0].toInt() and 0xFF) == 0x7F && (head[1].toInt() and 0xFF) == 0x10 &&
                (head[2].toInt() and 0xFF) == 0xDA && (head[3].toInt() and 0xFF) == 0xBE
            ) return ImageFormat.VDI
            if (file.length() >= 512) {
                raf.seek(file.length() - 512)
                val tail = ByteArray(8)
                raf.readFully(tail)
                if (String(tail, Charsets.ISO_8859_1) == "conectix") return ImageFormat.VHD
            }
            if (file.length() >= 0x8006L) {
                raf.seek(0x8001L)
                val isoMagic = ByteArray(5)
                raf.readFully(isoMagic)
                if (String(isoMagic, Charsets.ISO_8859_1) == "CD001") return ImageFormat.ISO
            }
            if (file.length() >= 1024 + 4) {
                raf.seek(1024)
                val fsHead = ByteArray(4)
                raf.readFully(fsHead)
                if (leInt(fsHead, 0) == 0xF2F52010.toInt()) return ImageFormat.F2FS
            }
            if (file.length() >= 1080 + 2) {
                raf.seek(1080)
                val ext = ByteArray(2)
                raf.readFully(ext)
                if ((ext[0].toInt() and 0xFF) == 0x53 && (ext[1].toInt() and 0xFF) == 0xEF) return ImageFormat.EXT4
            }
        }
        return ImageFormat.RAW
    }

    /** Android sparse -> raw，流式处理。返回写出的字节数；不是 sparse 时返回 -1。 */
    fun sparseToRaw(input: InputStream, output: OutputStream): Long {
        val magic = readLeInt(input)
        if (magic != SPARSE_MAGIC) return -1
        readLeShort(input) // major
        readLeShort(input) // minor
        val fileHeaderSize = readLeShort(input)
        val chunkHeaderSize = readLeShort(input)
        val blockSize = readLeInt(input)
        readLeInt(input) // total blocks
        val totalChunks = readLeInt(input)
        readLeInt(input) // checksum
        skipFully(input, (fileHeaderSize - 28).coerceAtLeast(0).toLong())

        var written = 0L
        val buffer = ByteArray(256 * 1024)
        for (chunkIndex in 0 until totalChunks) {
            try {
                val type = readLeShort(input)
                readLeShort(input) // reserved
                val chunkBlocks = readLeInt(input).toLong() and 0xFFFFFFFFL
                val totalSize = readLeInt(input).toLong() and 0xFFFFFFFFL
                var payload = totalSize - chunkHeaderSize
                skipFully(input, (chunkHeaderSize - 12).coerceAtLeast(0).toLong())
                val outBytes = chunkBlocks * blockSize
                when (type) {
                    0xCAC1 -> { // raw
                        var left = outBytes
                        while (left > 0) {
                            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (n <= 0) throw java.io.EOFException("sparse 数据提前结束")
                            output.write(buffer, 0, n)
                            left -= n
                            written += n
                            payload -= n
                        }
                    }
                    0xCAC2 -> { // fill
                        val fill = ByteArray(4)
                        readFully(input, fill, 0, 4)
                        payload -= 4
                        var left = outBytes
                        while (left > 0) {
                            val n = minOf(left, buffer.size.toLong()).toInt()
                            for (i in 0 until n step 4) {
                                buffer[i] = fill[0]; buffer[i + 1] = fill[1]
                                buffer[i + 2] = fill[2]; buffer[i + 3] = fill[3]
                            }
                            output.write(buffer, 0, n)
                            left -= n
                            written += n
                        }
                    }
                    0xCAC3 -> { // don't care
                        var left = outBytes
                        while (left > 0) {
                            val n = minOf(left, buffer.size.toLong()).toInt()
                            java.util.Arrays.fill(buffer, 0, n, 0)
                            output.write(buffer, 0, n)
                            left -= n
                            written += n
                        }
                    }
                    else -> Unit // CRC32 等，直接跳过
                }
                skipFully(input, payload.coerceAtLeast(0))
            } catch (e: java.io.EOFException) {
                throw java.io.IOException(
                    "sparse 头: 第 ${chunkIndex + 1}/$totalChunks 个 chunk 数据截断" +
                        "（已写出 ${written / blockSize} 块 / $written 字节）", e
                )
            }
        }
        output.flush()
        return written
    }

    /**
     * 用 system.transfer.list 把 system.new.dat(.br) 重建为 raw 镜像。
     * 支持命令 0（填充零）、1（来自 new.dat）、2（从已写出的区域复制）、3/4（擦除/跳过）。
     */
    /**
     * new.dat 的压缩解码入口。卡刷包实际用三种：brotli（.br）、zstd（.zst）、xz（.xz）。
     * 单独抽出来，是因为"能不能读"必须在单测里能直接验证，不能只靠真包。
     */
    fun openDat(name: String, raw: java.io.InputStream): java.io.InputStream = when {
        name.endsWith(".br", true) -> org.brotli.dec.BrotliInputStream(raw)
        name.endsWith(".zst", true) -> com.github.luben.zstd.ZstdInputStream(raw)
        name.endsWith(".xz", true) -> org.tukaani.xz.XZInputStream(raw)
        else -> raw
    }

    fun rebuildSystem(
        transferList: InputStream,
        newDat: InputStream,
        output: RandomAccessFile,
        blockSize: Int = BLOCK
    ): Long {
        val reader = transferList.bufferedReader(Charsets.US_ASCII)
        val buffer = ByteArray(1024 * 1024)
        var maxBlock = 0L
        reader.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            val parts = trimmed.split(Regex("\\s+"))
            if (parts.size == 1) return@forEach // 版本号行
            val cmd = parts[0].toIntOrNull() ?: return@forEach
            val count = parts[1].toLongOrNull() ?: return@forEach
            when (cmd) {
                0, 3, 4 -> { // 零填充 / 擦除 / 跳过
                    var left = count * blockSize
                    val pos = output.filePointer
                    output.seek(pos)
                    while (left > 0) {
                        val n = minOf(left, buffer.size.toLong()).toInt()
                        java.util.Arrays.fill(buffer, 0, n, 0)
                        output.write(buffer, 0, n)
                        left -= n
                    }
                }
                1 -> { // 来自 new.dat
                    var left = count * blockSize
                    while (left > 0) {
                        val n = newDat.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        if (n <= 0) throw java.io.EOFException("new.dat 数据提前结束")
                        output.write(buffer, 0, n)
                        left -= n
                    }
                }
                2 -> { // 从已写出的块复制
                    val srcBlock = parts[2].toLongOrNull() ?: 0L
                    var destPos = output.filePointer
                    var left = count * blockSize
                    var src = srcBlock * blockSize
                    while (left > 0) {
                        val n = minOf(left, buffer.size.toLong()).toInt()
                        output.seek(src)
                        output.readFully(buffer, 0, n)
                        output.seek(destPos)
                        output.write(buffer, 0, n)
                        destPos += n
                        src += n
                        left -= n
                        output.seek(destPos)
                    }
                }
            }
            maxBlock = maxOf(maxBlock, output.filePointer / blockSize)
        }
        return maxBlock * blockSize
    }

    // ---- little-endian helpers ----

    fun leInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun readLeInt(input: InputStream): Int {
        val b = ByteArray(4)
        readFully(input, b, 0, 4)
        return leInt(b, 0)
    }

    private fun readLeShort(input: InputStream): Int {
        val b = ByteArray(2)
        readFully(input, b, 0, 2)
        return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
    }

    fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int) {
        var done = 0
        while (done < length) {
            val n = input.read(buffer, offset + done, length - done)
            if (n <= 0) throw java.io.EOFException("数据提前结束")
            done += n
        }
    }

    fun skipFully(input: InputStream, count: Long) {
        var left = count
        val buffer = ByteArray(64 * 1024)
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n <= 0) throw java.io.EOFException("流已结束：还需跳过 $left 字节（计划跳过 $count）")
            left -= n
        }
    }
}
