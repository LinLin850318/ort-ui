// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.RandomAccessFile

/** boot.img 格式不受支持，或头部/大小字段损坏。消息直接面向用户。 */
class BootImageException(message: String) : Exception(message)

/**
 * Android boot image (v0..v4) 的公开格式解析。
 *
 * 只做文件布局解析和内核/ramdisk 提取，不加载、不执行内核。
 * v0/v1/v2 使用页对齐的 kernel/ramdisk；v3/v4 固定 4096 字节头页，
 * 并在 header 中给出 kernel_size / ramdisk_size。
 */
object BootImage {

    private const val MAGIC = "ANDROID!"
    private const val MAX_HEADER_SIZE = 64 * 1024
    private const val MAX_IMAGE_BYTES = 512L * 1024 * 1024

    data class Info(
        val version: Int,
        val pageSize: Int,
        val headerSize: Int,
        val kernelOffset: Long,
        val kernelSize: Long,
        val ramdiskOffset: Long,
        val ramdiskSize: Long,
        val cmdline: String,
        val osVersion: Int,
        val board: String,
        val ramdiskCompression: String
    ) {
        val is16KPage: Boolean get() = pageSize >= 16 * 1024
    }

    fun isBootImage(file: File): Boolean {
        if (!file.isFile || file.length() < 16) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(8)
                raf.readFully(head)
                String(head, Charsets.US_ASCII) == MAGIC
            }
        } catch (_: Exception) {
            false
        }
    }

    fun parse(file: File): Info {
        if (!isBootImage(file)) {
            throw BootImageException("不是 Android boot.img：缺少 ANDROID! 魔数")
        }
        RandomAccessFile(file, "r").use { raf ->
            val kernelSize = readU32(raf, 8)
            val headerVersion = readU32(raf, 40)
            // v3/v4 的 ramdisk_size 紧跟在 kernel_size 后（offset 12）；
            // v0..v2 中间隔了 kernel_addr（offset 16），不能统一按 12 读。
            val ramdiskSize = readU32(raf, if (headerVersion >= 3) 12 else 16)
            if (headerVersion !in 0..4) {
                throw BootImageException(
                    "不支持的 boot.img 头部版本 v$headerVersion（支持 v0..v4）"
                )
            }
            val pageSize = if (headerVersion >= 3) 4096 else readU32(raf, 36)
            if (pageSize !in setOf(2048, 4096, 8192, 16384, 32768, 65536)) {
                throw BootImageException("boot.img 页大小异常：$pageSize（支持 2K..64K）")
            }
            if (kernelSize <= 0 || kernelSize > MAX_IMAGE_BYTES) {
                throw BootImageException("boot.img kernel 大小异常：$kernelSize")
            }
            val headerSize = if (headerVersion >= 3) readU32(raf, 20) else pageSize
            if (headerSize <= 0 || headerSize > MAX_HEADER_SIZE) {
                throw BootImageException("boot.img 头部大小异常：$headerSize")
            }
            val kernelOffset = if (headerVersion >= 3) 4096L else pageSize.toLong()
            val ramdiskOffset = align(kernelOffset + kernelSize.toLong(), pageSize.toLong())
            if (kernelOffset + kernelSize > file.length()) {
                throw BootImageException("boot.img 在 kernel 结束前被截断")
            }
            // 有些打包工具会把 ramdisk 长度写成解压后的大小，或尾巴被裁掉；
            // 这里按实际剩余字节截断，能跑的先跑，别因为一个字段就整包判死
            var ramdiskLen = ramdiskSize.toLong()
            if (ramdiskLen > 0 && ramdiskOffset + ramdiskLen > file.length()) {
                ramdiskLen = (file.length() - ramdiskOffset).coerceAtLeast(0)
            }
            val cmdline = when {
                headerVersion >= 3 -> readString(raf, 44, 1536)
                else -> (readString(raf, 64, 512) + " " + readString(raf, 608, 1024)).trim()
            }
            val board = if (headerVersion >= 3) "" else readString(raf, 48, 16)
            val compression = if (ramdiskLen > 0) detectRamdiskCompression(raf, ramdiskOffset) else "none"
            return Info(
                version = headerVersion,
                pageSize = pageSize,
                headerSize = headerSize,
                kernelOffset = kernelOffset,
                kernelSize = kernelSize.toLong(),
                ramdiskOffset = ramdiskOffset,
                ramdiskSize = ramdiskLen,
                cmdline = cmdline.replace('\u0000', ' ').trim(),
                osVersion = readU32(raf, if (headerVersion >= 3) 16 else 44),
                board = board,
                ramdiskCompression = compression
            )
        }
    }

    data class Extracted(val kernel: File, val ramdisk: File?, val info: Info)

    /** 提取 kernel 与 ramdisk；ramdisk 保持原压缩格式，交给 guest 内核解压。 */
    fun extract(file: File, outDir: File): Extracted {
        val info = parse(file)
        outDir.mkdirs()
        val kernel = File(outDir, "kernel.img")
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(info.kernelOffset)
            writeRange(raf, kernel, info.kernelSize)
        }
        val ramdisk = if (info.ramdiskSize > 0) {
            File(outDir, "ramdisk.img").also { out ->
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(info.ramdiskOffset)
                    writeRange(raf, out, info.ramdiskSize)
                }
            }
        } else null
        return Extracted(kernel, ramdisk, info)
    }

    private fun writeRange(raf: RandomAccessFile, out: File, size: Long) {
        val buffer = ByteArray(1024 * 1024)
        out.outputStream().use { output ->
            var left = size
            while (left > 0) {
                val n = minOf(left, buffer.size.toLong()).toInt()
                raf.readFully(buffer, 0, n)
                output.write(buffer, 0, n)
                left -= n
            }
        }
    }

    private fun detectRamdiskCompression(raf: RandomAccessFile, offset: Long): String {
        if (offset >= raf.length()) return "none"
        val old = raf.filePointer
        return try {
            raf.seek(offset)
            val head = ByteArray(6)
            raf.readFully(head)
            when {
                head[0].toInt() == 0x1F && head[1].toInt() == 0x8B -> "gzip"
                head[0].toInt() == 0xFD && head[1].toInt() == 0x37 &&
                    head[2].toInt() == 0x7A && head[3].toInt() == 0x58 -> "xz"
                head[0].toInt() == 0x04 && head[1].toInt() == 0x22 &&
                    head[2].toInt() == 0x4D && head[3].toInt() == 0x18 -> "lz4"
                head[0].toInt() == 0x28 && head[1].toInt() == 0xB5 &&
                    head[2].toInt() == 0x2F && head[3].toInt() == 0xFD -> "zstd"
                head[0].toInt() == 0x5D && head[1].toInt() == 0x00 -> "lzma"
                else -> "raw/cpio"
            }
        } catch (_: Exception) {
            "unknown"
        } finally {
            raf.seek(old)
        }
    }

    private fun readU32(raf: RandomAccessFile, offset: Long): Int {
        raf.seek(offset)
        return leInt(readBytes(raf, 4))
    }

    private fun readString(raf: RandomAccessFile, offset: Long, length: Int): String {
        raf.seek(offset)
        return String(readBytes(raf, length), Charsets.US_ASCII)
    }

    private fun readBytes(raf: RandomAccessFile, length: Int): ByteArray =
        ByteArray(length).also { raf.readFully(it) }

    private fun leInt(bytes: ByteArray) =
        (bytes[0].toInt() and 0xFF) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 24)

    private fun align(value: Long, page: Long): Long =
        if (page <= 0) value else ((value + page - 1) / page) * page

    fun describe(info: Info): String = buildString {
        append("boot v").append(info.version)
        append(" · ").append(info.pageSize / 1024).append("K 页")
        append(" · kernel ").append(info.kernelSize)
        if (info.ramdiskSize > 0) append(" · ramdisk ").append(info.ramdiskCompression)
        if (info.cmdline.isNotBlank()) append(" · ").append(info.cmdline.take(120))
        if (info.is16KPage) append(" · 16 KB page size")
    }
}
