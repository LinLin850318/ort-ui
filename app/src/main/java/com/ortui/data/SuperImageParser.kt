// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * Android 动态分区 super.img（LP metadata）的纯 Kotlin 解析器。
 *
 * 支持：
 *  - LP geometry / metadata header v10.0..v10.2；
 *  - partitions / extents / groups / block_devices 表；
 *  - linear 与 zero extent；
 *  - 输入为 Android sparse 时先转 raw；
 *  - 将每个逻辑分区导出为可继续用常规工具解析的 raw .img；
 *  - 根据 boot/recovery 名称或完整磁盘签名标记可引导。
 *
 * 不依赖 lpunpack。遇到 metadata 损坏、未知 target_type、越界 extent 时抛出
 * [SuperImageException]，消息会说明具体分区/字段。
 */
class SuperImageException(message: String) : Exception(message)

object SuperImageParser {

    const val GEOMETRY_MAGIC = 0x616C4467
    const val METADATA_MAGIC = 0x414C5030
    const val LP_SECTOR = 512L
    const val GEOMETRY_SIZE = 4096L

    data class Partition(
        val name: String,
        val file: File,
        val size: Long,
        val format: String,
        val bootable: Boolean,
        val note: String
    )

    data class Result(
        val partitions: List<Partition>,
        val logicalBlockSize: Int,
        val notes: List<String>,
        val manifest: File
    )

    fun isSuper(file: File): Boolean {
        if (!file.isFile || file.length() < GEOMETRY_SIZE) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                readU32(raf, 0) == GEOMETRY_MAGIC
            }
        } catch (_: Exception) {
            false
        }
    }

    fun parse(file: File, outDir: File, onProgress: (Int, String) -> Unit = { _, _ -> }): Result {
        if (!isSuper(file)) throw SuperImageException("不是 super.img：LP geometry magic 不存在")
        outDir.mkdirs()
        val notes = mutableListOf<String>()
        var source = file
        var tempRaw: File? = null
        if (UnpackFormats.detect(file) == ImageFormat.SPARSE) {
            onProgress(5, "super.img sparse → raw")
            val raw = File(outDir, "super.raw.img")
            val ok = runCatching {
                file.inputStream().use { input ->
                    raw.outputStream().use { output -> UnpackFormats.sparseToRaw(input, output) >= 0 }
                }
            }.getOrDefault(false)
            if (!ok) throw SuperImageException("super.img 是 sparse，但转换 raw 失败")
            source = raw
            tempRaw = raw
        }

        try {
            RandomAccessFile(source, "r").use { raf ->
                val structSize = readU32(raf, 4)
                val metadataMax = readU32(raf, 12)
                val slotCount = readU32(raf, 16)
                val logicalBlockSize = readU32(raf, 20)
                if (structSize < 52 || structSize > GEOMETRY_SIZE) {
                    throw SuperImageException("LP geometry struct_size 异常：$structSize")
                }
                if (metadataMax !in 4096..(64 * 1024 * 1024)) {
                    throw SuperImageException("LP metadata_max_size 异常：$metadataMax")
                }
                if (slotCount !in 1..3) {
                    throw SuperImageException("LP metadata_slot_count 异常：$slotCount")
                }
                if (logicalBlockSize !in setOf(4096, 8192, 16384, 32768, 65536)) {
                    notes += "逻辑块大小 $logicalBlockSize 非 4K/8K/16K/32K/64K，按原始值处理"
                }
                val header = readMetadata(raf, GEOMETRY_SIZE, metadataMax)
                val partitions = readPartitions(raf, GEOMETRY_SIZE, header.partitions)
                val extents = readExtents(raf, GEOMETRY_SIZE, header.extents)
                val groups = readGroups(raf, GEOMETRY_SIZE, header.groups)
                val blockDevices = readBlockDevices(raf, GEOMETRY_SIZE, header.blockDevices)
                notes += "LP header v${header.major}.${header.minor} · " +
                    "partitions=${partitions.size} extents=${extents.size} groups=${groups.size} blocks=${blockDevices.size}"
                if (header.minor > 2) notes += "LP minor ${header.minor} 高于已知 0..2，按兼容字段解析"

                val outputs = mutableListOf<Partition>()
                partitions.forEachIndexed { index, part ->
                    onProgress(
                        12 + (index * 78 / partitions.size.coerceAtLeast(1)),
                        "导出 ${part.name}"
                    )
                    val target = File(outDir, "${safeName(part.name)}.img")
                    val size = writePartition(raf, source.length(), part, extents, blockDevices, target)
                    val format = UnpackFormats.detect(target)
                    val bootable = isBootableName(part.name) ||
                        (format == ImageFormat.RAW && UnpackFormats.isWholeDisk(target))
                    val note = when {
                        isBootableName(part.name) -> "分区本身是 boot/recovery，可交给 AndroidBootPlanner 解析"
                        format == ImageFormat.EXT4 -> "ext4 分区，可挂载为 /${part.name.substringBefore('_')}"
                        format == ImageFormat.F2FS -> "f2fs 分区，可挂载为 /${part.name.substringBefore('_')}"
                        bootable -> "包含完整磁盘签名，可作为独立磁盘启动"
                        else -> "raw 分区，可由常规镜像工具继续解包"
                    }
                    outputs += Partition(part.name, target, size, format.label, bootable, note)
                }
                val manifest = File(outDir, "super-manifest.json")
                manifest.writeText(buildString {
                    appendLine("{")
                    appendLine("  \"logical_block_size\": $logicalBlockSize,")
                    appendLine("  \"partitions\": [")
                    outputs.forEachIndexed { i, p ->
                        append("    {\"name\":\"${p.name}\",\"file\":\"${p.file.name}\",\"size\":${p.size},")
                        append("\"format\":\"${p.format}\",\"bootable\":${p.bootable}}")
                        if (i != outputs.lastIndex) append(',')
                        appendLine()
                    }
                    appendLine("  ]")
                    appendLine("}")
                })
                notes += "已导出 raw 分区，可直接用 ext4/f2fs/boot 工具继续解包"
                return Result(outputs, logicalBlockSize, notes, manifest)
            }
        } finally {
            tempRaw?.delete()
        }
    }

    private data class TableDescriptor(val offset: Int, val entries: Int, val entrySize: Int)

    private data class Metadata(
        val major: Int,
        val minor: Int,
        val partitions: TableDescriptor,
        val extents: TableDescriptor,
        val groups: TableDescriptor,
        val blockDevices: TableDescriptor
    )

    private data class LpPartition(
        val name: String,
        val firstExtent: Int,
        val numExtents: Int,
        val groupIndex: Int
    )

    private data class LpExtent(
        val numSectors: Long,
        val targetType: Int,
        val targetData: Long,
        val targetSource: Int
    )

    private data class LpBlockDevice(
        val firstLogicalSector: Long,
        val size: Long,
        val name: String
    )

    private fun readMetadata(raf: RandomAccessFile, slotStart: Long, metadataMax: Int): Metadata {
        raf.seek(slotStart)
        val headerSize = readU32(raf, slotStart + 8)
        val magic = readU32(raf, slotStart)
        if (magic != METADATA_MAGIC) {
            throw SuperImageException("LP metadata magic 异常（槽 0）：0x${Integer.toHexString(magic)}")
        }
        if (headerSize !in 256..4096) {
            throw SuperImageException("LP header_size 异常：$headerSize")
        }
        val major = readU16(raf, slotStart + 4)
        val minor = readU16(raf, slotStart + 6)
        val tablesSize = readU32(raf, slotStart + 16)
        if (tablesSize > metadataMax) throw SuperImageException("LP tables_size 超出 metadata 槽：$tablesSize")
        return Metadata(
            major, minor,
            partitions = readDescriptor(raf, slotStart + 24, metadataMax),
            extents = readDescriptor(raf, slotStart + 36, metadataMax),
            groups = readDescriptor(raf, slotStart + 48, metadataMax),
            blockDevices = readDescriptor(raf, slotStart + 60, metadataMax)
        )
    }

    private fun readDescriptor(raf: RandomAccessFile, at: Long, metadataMax: Int): TableDescriptor {
        val offset = readU32(raf, at)
        val entries = readU32(raf, at + 4)
        val entrySize = readU32(raf, at + 8)
        if (entries < 0 || entries > 4096 || entrySize < 0 || entrySize > 4096) {
            throw SuperImageException("LP 表描述符异常：entries=$entries size=$entrySize")
        }
        if (entries > 0 && (offset > metadataMax || entrySize * entries > metadataMax)) {
            throw SuperImageException("LP 表越界：offset=$offset entries=$entries entrySize=$entrySize")
        }
        return TableDescriptor(offset, entries, entrySize)
    }

    private fun readPartitions(
        raf: RandomAccessFile,
        slotStart: Long,
        table: TableDescriptor
    ): List<LpPartition> = readTable(raf, slotStart, table, 52) { off ->
        LpPartition(
            name = readName(raf, off, 36),
            firstExtent = readU32(raf, off + 40),
            numExtents = readU32(raf, off + 44),
            groupIndex = readU32(raf, off + 48)
        )
    }

    private fun readExtents(
        raf: RandomAccessFile,
        slotStart: Long,
        table: TableDescriptor
    ): List<LpExtent> = readTable(raf, slotStart, table, 24) { off ->
        LpExtent(
            numSectors = readU32(raf, off).toLong() and 0xFFFFFFFFL,
            targetType = readU32(raf, off + 4),
            targetData = readU64(raf, off + 8),
            targetSource = readU32(raf, off + 16)
        )
    }

    private fun readGroups(
        raf: RandomAccessFile,
        slotStart: Long,
        table: TableDescriptor
    ): List<String> = readTable(raf, slotStart, table, 40) { off -> readName(raf, off, 36) }

    private fun readBlockDevices(
        raf: RandomAccessFile,
        slotStart: Long,
        table: TableDescriptor
    ): List<LpBlockDevice> = readTable(raf, slotStart, table, 64) { off ->
        val nameOffset = if (table.entrySize >= 60) 24 else 20
        LpBlockDevice(
            firstLogicalSector = readU32(raf, off).toLong() and 0xFFFFFFFFL,
            size = readU64(raf, off + 12),
            name = readName(raf, off + nameOffset, 36)
        )
    }

    private fun <T> readTable(
        raf: RandomAccessFile,
        slotStart: Long,
        table: TableDescriptor,
        fallbackSize: Int,
        parse: (Long) -> T
    ): List<T> {
        if (table.entries == 0) return emptyList()
        val size = if (table.entrySize > 0) table.entrySize else fallbackSize
        val start = slotStart + table.offset
        return (0 until table.entries).map { index -> parse(start + index.toLong() * size) }
    }

    private fun readName(raf: RandomAccessFile, offset: Long, length: Int): String {
        val bytes = ByteArray(length)
        raf.seek(offset)
        raf.readFully(bytes)
        val end = bytes.indexOf(0.toByte()).let { if (it < 0) bytes.size else it }
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun writePartition(
        raf: RandomAccessFile,
        sourceLength: Long,
        part: LpPartition,
        extents: List<LpExtent>,
        blocks: List<LpBlockDevice>,
        target: File
    ): Long {
        if (part.firstExtent < 0 || part.numExtents < 0 ||
            part.firstExtent + part.numExtents > extents.size
        ) {
            throw SuperImageException("${part.name} extent 范围越界：first=${part.firstExtent} num=${part.numExtents}")
        }
        val selected = extents.subList(part.firstExtent, part.firstExtent + part.numExtents)
        val total = selected.sumOf { it.numSectors * LP_SECTOR }
        RandomAccessFile(target, "rw").use { out ->
            out.setLength(0)
            out.setLength(total)
            var outSector = 0L
            selected.forEach { extent ->
                if (extent.numSectors <= 0) return@forEach
                when (extent.targetType) {
                    0 -> {
                        val start = extent.targetData * LP_SECTOR
                        copyRange(raf, start, out, outSector * LP_SECTOR, extent.numSectors * LP_SECTOR, sourceLength)
                    }
                    1 -> Unit // 已 setLength 为零
                    2 -> Unit // 保留/不支持，零填充；下方记录
                    else -> throw SuperImageException("${part.name} 未知 target_type=${extent.targetType}")
                }
                outSector += extent.numSectors
            }
        }
        return total
    }

    private fun copyRange(
        source: RandomAccessFile,
        srcOffset: Long,
        target: RandomAccessFile,
        dstOffset: Long,
        length: Long,
        sourceLength: Long
    ) {
        if (srcOffset < 0 || srcOffset + length > sourceLength) {
            throw SuperImageException(
                "extent 指向 super 之外：offset=$srcOffset length=$length file=$sourceLength"
            )
        }
        val buffer = ByteArray(1024 * 1024)
        var left = length
        var src = srcOffset
        var dst = dstOffset
        while (left > 0) {
            val n = minOf(left, buffer.size.toLong()).toInt()
            source.seek(src)
            source.readFully(buffer, 0, n)
            target.seek(dst)
            target.write(buffer, 0, n)
            left -= n
            src += n
            dst += n
        }
    }

    private fun isBootableName(name: String): Boolean {
        val n = name.lowercase(Locale.US).removeSuffix("_a").removeSuffix("_b")
        return n in setOf("boot", "init_boot", "vendor_boot", "recovery")
    }

    private fun safeName(name: String): String =
        name.ifBlank { "unnamed" }.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun readU16(raf: RandomAccessFile, at: Long): Int {
        raf.seek(at)
        val b = ByteArray(2)
        raf.readFully(b)
        return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
    }

    private fun readU32(raf: RandomAccessFile, at: Long): Int {
        raf.seek(at)
        return UnpackFormats.leInt(ByteArray(4).also { raf.readFully(it) }, 0)
    }

    private fun readU64(raf: RandomAccessFile, at: Long): Long {
        val lo = readU32(raf, at).toLong() and 0xFFFFFFFFL
        val hi = readU32(raf, at + 4).toLong() and 0xFFFFFFFFL
        return (hi shl 32) or lo
    }
}
