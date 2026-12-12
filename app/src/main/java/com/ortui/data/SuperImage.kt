package com.ortui.data

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Android 动态分区超级镜像（super.img）解析与逻辑分区导出。
 *
 * 直接按 AOSP liblp 的格式解析（fs_mgr/liblp/metadata_format.h），不调用 lpunpack：
 * - geometry 在 4096 / 8192，metadata 槽位在 12288 + metadata_max_size * slot，
 *   备份 metadata 在 12288 + metadata_max_size * slot_count + metadata_max_size * slot；
 * - 校验 geometry / header / tables 的 SHA-256；
 * - 每个逻辑分区按 extent 表导出：linear extent 从物理扇区读取，zero extent 填零；
 * - 支持 metadata 版本 10.0 / 10.1 / 10.2、slot 选择与 `_a` / `_b` 后缀。
 *
 * 纯 JVM 实现（只依赖 java.io / java.security），单元测试不依赖 Android 运行时。
 * sparse super 会先转成临时 raw 文件再解析，[close] 时删除临时文件。
 */
class SuperImage private constructor(
    val file: File,
    val slot: Int,
    val geometry: Geometry,
    val metadata: Metadata,
    private val raf: RandomAccessFile,
    private val temporaryRaw: File?
) : Closeable {

    data class Geometry(
        val metadataMaxSize: Long,
        val metadataSlotCount: Int,
        val logicalBlockSize: Int
    ) {
        /** liblp 的 GetTotalMetadataSize：保留区 + 两份 geometry + 两份 metadata 区。 */
        val metadataRegionSize: Long
            get() = LP_PARTITION_RESERVED_BYTES +
                (LP_METADATA_GEOMETRY_SIZE + metadataMaxSize * metadataSlotCount) * 2
    }

    data class Extent(
        val numSectors: Long,
        val targetType: Int,
        val targetData: Long,
        val targetSource: Int
    ) {
        val sizeBytes: Long get() = numSectors * LP_SECTOR_SIZE
        val isZero: Boolean get() = targetType == LP_TARGET_TYPE_ZERO
    }

    data class Partition(
        val name: String,
        val attributes: Int,
        val extents: List<Extent>,
        val group: String
    ) {
        val sizeBytes: Long get() = extents.fold(0L) { total, extent -> total + extent.sizeBytes }
        val disabled: Boolean get() = attributes and LP_PARTITION_ATTR_DISABLED != 0
    }

    data class BlockDevice(
        val name: String,
        val sizeBytes: Long,
        val firstLogicalSector: Long
    )

    data class Metadata(
        val majorVersion: Int,
        val minorVersion: Int,
        val headerFlags: Int,
        val partitions: List<Partition>,
        val blockDevices: List<BlockDevice>
    )

    data class Exported(
        val partition: Partition,
        val file: File,
        val sizeBytes: Long,
        val format: ImageFormat
    ) {
        /** 与 RomUnpacker 一致：文件系统可挂载或 boot 镜像都算可启动候选。 */
        val bootable: Boolean get() = format.mountable || format.bootable
    }

    class SuperImageException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /**
     * 把一个逻辑分区按 extent 顺序导出为 raw 镜像（zero extent 写零）。
     * 只支持单文件 super（extent 的 target_source 必须是 0）；分卷 super 会明确报错。
     */
    fun export(partition: Partition, output: File, onProgress: ((Long, Long) -> Unit)? = null): Long {
        if (partition.extents.isEmpty()) throw SuperImageException("分区 ${partition.name} 没有 extent，无法导出")
        output.parentFile?.mkdirs()
        val total = partition.sizeBytes
        var written = 0L
        try {
            RandomAccessFile(output, "rw").use { out ->
                out.setLength(0)
                val buffer = ByteArray(1024 * 1024)
                partition.extents.forEachIndexed { index, extent ->
                    if (extent.targetType == LP_TARGET_TYPE_ZERO) {
                        var left = extent.sizeBytes
                        while (left > 0) {
                            val n = minOf(left, buffer.size.toLong()).toInt()
                            buffer.fill(0, 0, n)
                            out.write(buffer, 0, n)
                            left -= n
                            written += n
                        }
                    } else if (extent.targetType == LP_TARGET_TYPE_LINEAR) {
                        if (extent.targetSource != 0) {
                            throw SuperImageException(
                                "分区 ${partition.name} 的 extent $index 指向第 ${extent.targetSource} 个块设备；" +
                                    "单文件 super.img 只包含块设备 0，分卷 super 需要同时提供其它镜像"
                            )
                        }
                        if (extent.targetData > Long.MAX_VALUE / LP_SECTOR_SIZE) {
                            throw SuperImageException("分区 ${partition.name} 的 extent $index 偏移溢出")
                        }
                        val offset = extent.targetData * LP_SECTOR_SIZE
                        if (extent.sizeBytes < 0 || offset + extent.sizeBytes < offset) {
                            throw SuperImageException("分区 ${partition.name} 的 extent $index 大小溢出")
                        }
                        if (offset + extent.sizeBytes > raf.length()) {
                            throw SuperImageException(
                                "分区 ${partition.name} 的 extent $index 超出文件：需要读取 " +
                                    "$offset..${offset + extent.sizeBytes}，文件只有 ${raf.length()} 字节"
                            )
                        }
                        raf.seek(offset)
                        var left = extent.sizeBytes
                        while (left > 0) {
                            val n = minOf(left, buffer.size.toLong()).toInt()
                            raf.readFully(buffer, 0, n)
                            out.write(buffer, 0, n)
                            left -= n
                            written += n
                        }
                    } else {
                        throw SuperImageException(
                            "分区 ${partition.name} 的 extent $index 使用了不支持的 target_type=${extent.targetType}" +
                                "（只支持 0=linear、1=zero）"
                        )
                    }
                    onProgress?.invoke(written, total)
                }
                out.setLength(written)
            }
        } catch (e: Exception) {
            output.delete()
            if (e is SuperImageException) throw e
            throw SuperImageException("导出分区 ${partition.name} 失败：${e.message ?: e.javaClass.simpleName}", e)
        }
        return written
    }

    /**
     * 把一张新镜像原位写回 super 里的逻辑分区（不动 metadata）。
     *
     * 约束写死在代码里：新镜像不能大于分区已分配的 extent 总量；写完后剩余部分清零，
     * 避免旧数据尾巴被当成文件系统内容。分卷 super 或 zero extent 一律拒绝，不做猜测。
     */
    fun writeBack(partition: Partition, source: File, onProgress: ((Long, Long) -> Unit)? = null): Long {
        if (partition.extents.isEmpty()) throw SuperImageException("分区 ${partition.name} 没有 extent，无法写回")
        if (!source.isFile) throw SuperImageException("找不到要写回的镜像：${source.name}")
        val capacity = partition.sizeBytes
        val length = source.length()
        if (length > capacity) {
            throw SuperImageException(
                "新镜像 ${length} 字节，超过分区 ${partition.name} 的 ${capacity} 字节；" +
                    "super 的 metadata 不能原地扩大分区，请用同尺寸或更小的镜像"
            )
        }
        partition.extents.forEachIndexed { index, extent ->
            if (extent.targetType == LP_TARGET_TYPE_ZERO) {
                throw SuperImageException("分区 ${partition.name} 的 extent $index 是 zero extent，不能写入")
            }
            if (extent.targetType != LP_TARGET_TYPE_LINEAR) {
                throw SuperImageException("分区 ${partition.name} 的 extent $index 类型不支持写回")
            }
            if (extent.targetSource != 0) {
                throw SuperImageException(
                    "分区 ${partition.name} 的 extent $index 在块设备 ${extent.targetSource}；分卷 super 不能原地写回"
                )
            }
        }
        // 一遍走完：先放新镜像的字节，剩下的按分区剩余空间清零，避免旧文件系统头被当成另一套系统。
        var remaining = length
        var done = 0L
        val buffer = ByteArray(1024 * 1024)
        RandomAccessFile(source, "r").use { input ->
            partition.extents.forEach { extent ->
                raf.seek(extent.targetData * LP_SECTOR_SIZE)
                var left = extent.sizeBytes
                while (left > 0) {
                    val n = minOf(left, buffer.size.toLong()).toInt()
                    if (remaining > 0) {
                        val take = minOf(n.toLong(), remaining).toInt()
                        input.readFully(buffer, 0, take)
                        if (take < n) buffer.fill(0, take, n)
                        remaining -= take
                    } else {
                        buffer.fill(0, 0, n)
                    }
                    raf.write(buffer, 0, n)
                    left -= n
                    done += n
                    onProgress?.invoke(done, capacity)
                }
            }
        }
        raf.fd.sync()
        return length
    }

    /** 导出 metadata 里所有非空分区到 [outputDir]，返回每个文件的格式识别结果。 */
    fun exportAll(outputDir: File, onProgress: ((Partition) -> Unit)? = null): List<Exported> {
        outputDir.mkdirs()
        val used = mutableSetOf<String>()
        val result = mutableListOf<Exported>()
        for (partition in metadata.partitions) {
            if (partition.sizeBytes <= 0) continue
            onProgress?.invoke(partition)
            val base = sanitizeName(partition.name)
            var name = "$base.img"
            var suffix = 2
            while (name in used || File(outputDir, name).exists()) {
                name = "${base}_$suffix.img"
                suffix++
            }
            used += name
            val out = File(outputDir, name)
            export(partition, out)
            result += Exported(partition, out, out.length(), UnpackFormats.detect(out))
        }
        return result
    }

    override fun close() {
        runCatching { raf.close() }
        temporaryRaw?.delete()
    }

    companion object {
        private val SPARSE_MAGIC: Int = 0xED26FF3A.toInt()

        /** 是否含 raw super 的 LP geometry magic（在保留区 4096 之后）；sparse super 由 [open] 自行转换。 */
        fun isSuper(file: File): Boolean {
            if (!file.isFile || file.length() < LP_PARTITION_RESERVED_BYTES + 4) return false
            return file.inputStream().use { input ->
                val head = ByteArray(4)
                var skipped = 0L
                while (skipped < LP_PARTITION_RESERVED_BYTES) {
                    val n = input.skip(LP_PARTITION_RESERVED_BYTES - skipped)
                    if (n <= 0) return false
                    skipped += n
                }
                input.read(head) == 4 && leInt(head, 0) == LP_METADATA_GEOMETRY_MAGIC
            }
        }

        /**
         * 打开 super 镜像。[slot] 为 null 时自动选择第一个 metadata 有效的槽位
         * （通常是 0，损坏时回退到 1 或更多），显式指定时只读该槽位。
         * [writable] 为 true 才允许 [writeBack] 写入。
         */
        fun open(file: File, slot: Int? = null, writable: Boolean = false): SuperImage {
            if (!file.isFile) throw SuperImageException("super 镜像不存在：${file.absolutePath}")
            var temporaryRaw: File? = null
            var raf: RandomAccessFile? = null
            try {
                val head = ByteArray(4)
                file.inputStream().use { input -> input.read(head) }
                val source = if (leInt(head, 0) == SPARSE_MAGIC) {
                    val raw = File(file.parentFile ?: File("."), "${file.name}.super-raw.tmp")
                    raw.delete()
                    temporaryRaw = raw
                    file.inputStream().use { input ->
                        raw.outputStream().use { output ->
                            if (UnpackFormats.sparseToRaw(input, output) < 0) {
                                throw SuperImageException("${file.name} 的 sparse 头无效")
                            }
                        }
                    }
                    raw
                } else {
                    file
                }
                // 写回分区需要可写的句柄；sparse super 会先展开成临时 raw，同样要能写。
                raf = RandomAccessFile(source, if (writable) "rw" else "r")
                val geometry = readGeometry(raf, file)
                val (chosenSlot, metadata) = if (slot != null) {
                    if (slot !in 0 until geometry.metadataSlotCount) {
                        throw SuperImageException(
                            "slot=$slot 超出范围：geometry 声明 ${geometry.metadataSlotCount} 个 metadata 槽位"
                        )
                    }
                    slot to readMetadata(raf, geometry, slot, file)
                } else {
                    readAnyMetadata(raf, geometry, file)
                }
                return SuperImage(file, chosenSlot, geometry, metadata, raf, temporaryRaw)
            } catch (e: Exception) {
                runCatching { raf?.close() }
                temporaryRaw?.delete()
                if (e is SuperImageException) throw e
                throw SuperImageException("解析 super 镜像 ${file.name} 失败：${e.message ?: e.javaClass.simpleName}", e)
            }
        }

        private fun readAnyMetadata(raf: RandomAccessFile, geometry: Geometry, file: File): Pair<Int, Metadata> {
            val reasons = mutableListOf<String>()
            for (candidate in 0 until geometry.metadataSlotCount) {
                try {
                    return candidate to readMetadata(raf, geometry, candidate, file)
                } catch (e: SuperImageException) {
                    reasons += "槽位 $candidate：${e.message}"
                }
            }
            throw SuperImageException("${file.name} 没有有效的 super metadata（${reasons.joinToString("；")}）")
        }

        private fun readGeometry(raf: RandomAccessFile, file: File): Geometry {
            val reasons = mutableListOf<String>()
            val offsets = longArrayOf(
                LP_PARTITION_RESERVED_BYTES,
                LP_PARTITION_RESERVED_BYTES + LP_METADATA_GEOMETRY_SIZE
            )
            for (offset in offsets) {
                if (offset + LP_METADATA_GEOMETRY_SIZE > raf.length()) {
                    reasons += "偏移 $offset 超出文件长度 ${raf.length()}"
                    continue
                }
                val buffer = ByteArray(LP_METADATA_GEOMETRY_SIZE.toInt())
                raf.seek(offset)
                raf.readFully(buffer)
                try {
                    return parseGeometry(buffer)
                } catch (e: SuperImageException) {
                    reasons += "偏移 $offset：${e.message}"
                }
            }
            throw SuperImageException("${file.name} 不是有效的 super 镜像：${reasons.joinToString("；")}")
        }

        private fun parseGeometry(buffer: ByteArray): Geometry {
            if (leInt(buffer, 0) != LP_METADATA_GEOMETRY_MAGIC) {
                throw SuperImageException("geometry magic 不匹配（不是 LP metadata）")
            }
            val structSize = uInt(buffer, 4).toInt()
            if (structSize < 52 || structSize > LP_METADATA_GEOMETRY_SIZE) {
                throw SuperImageException("geometry struct_size=$structSize 无效")
            }
            val expected = buffer.copyOfRange(8, 40)
            val temp = buffer.copyOfRange(0, structSize)
            temp.fill(0, 8, 40)
            val actual = MessageDigest.getInstance("SHA-256").digest(temp)
            if (!actual.contentEquals(expected)) {
                throw SuperImageException("geometry SHA-256 校验失败（struct_size=$structSize）")
            }
            val maxSize = uInt(buffer, 40)
            val slots = uInt(buffer, 44).toInt()
            val blockSize = uInt(buffer, 48).toInt()
            if (maxSize <= 0 || maxSize % LP_SECTOR_SIZE != 0L) {
                throw SuperImageException("geometry metadata_max_size=$maxSize 不是 512 的倍数")
            }
            if (slots !in 1..8) throw SuperImageException("geometry metadata_slot_count=$slots 无效")
            if (blockSize <= 0 || blockSize.toLong() % LP_SECTOR_SIZE != 0L) {
                throw SuperImageException("geometry logical_block_size=$blockSize 无效")
            }
            return Geometry(maxSize, slots, blockSize)
        }

        private fun readMetadata(raf: RandomAccessFile, geometry: Geometry, slot: Int, file: File): Metadata {
            val primary = LP_PARTITION_RESERVED_BYTES + LP_METADATA_GEOMETRY_SIZE * 2 +
                geometry.metadataMaxSize * slot
            val backup = LP_PARTITION_RESERVED_BYTES + LP_METADATA_GEOMETRY_SIZE * 2 +
                geometry.metadataMaxSize * geometry.metadataSlotCount +
                geometry.metadataMaxSize * slot
            val reasons = mutableListOf<String>()
            for (offset in longArrayOf(primary, backup)) {
                try {
                    return parseMetadata(raf, geometry, slot, offset)
                } catch (e: SuperImageException) {
                    reasons += "偏移 $offset：${e.message}"
                }
            }
            throw SuperImageException("metadata 槽位 $slot 的主/备副本都无效（${reasons.joinToString("；")}）")
        }

        private fun parseMetadata(
            raf: RandomAccessFile,
            geometry: Geometry,
            slot: Int,
            offset: Long
        ): Metadata {
            if (offset + 128 > raf.length()) {
                throw SuperImageException("metadata 偏移 $offset 超出文件长度 ${raf.length()}")
            }
            raf.seek(offset)
            val header = ByteArray(256)
            raf.readFully(header, 0, 128)
            if (leInt(header, 0) != LP_METADATA_HEADER_MAGIC) {
                throw SuperImageException("metadata header magic 不匹配")
            }
            val major = leShort(header, 4)
            val minor = leShort(header, 6)
            if (major != LP_METADATA_MAJOR_VERSION || minor > LP_METADATA_MINOR_VERSION_MAX) {
                throw SuperImageException("不支持的 metadata 版本 $major.$minor（支持 10.0–10.2）")
            }
            val headerSize = uInt(header, 8).toInt()
            val expectedHeaderSize = if (minor >= 2) 256 else 128
            if (headerSize != expectedHeaderSize) {
                throw SuperImageException("metadata header_size=$headerSize 与版本 $major.$minor 不符（期望 $expectedHeaderSize）")
            }
            if (headerSize > 128) raf.readFully(header, 128, headerSize - 128)

            val storedHeaderChecksum = header.copyOfRange(12, 44)
            val headerForChecksum = header.copyOf(headerSize)
            headerForChecksum.fill(0, 12, 44)
            val actualHeaderChecksum = MessageDigest.getInstance("SHA-256").digest(headerForChecksum)
            if (!actualHeaderChecksum.contentEquals(storedHeaderChecksum)) {
                throw SuperImageException("metadata header SHA-256 校验失败")
            }

            val tablesSize = uInt(header, 44)
            if (tablesSize > Int.MAX_VALUE.toLong() || headerSize + tablesSize > geometry.metadataMaxSize) {
                throw SuperImageException("metadata tables_size=$tablesSize 超出 metadata 区大小 ${geometry.metadataMaxSize}")
            }
            if (offset + headerSize + tablesSize > raf.length()) {
                throw SuperImageException("metadata 表超出文件长度（偏移 $offset）")
            }
            val tables = ByteArray(tablesSize.toInt())
            raf.readFully(tables)

            val storedTablesChecksum = header.copyOfRange(48, 80)
            val actualTablesChecksum = MessageDigest.getInstance("SHA-256").digest(tables)
            if (!actualTablesChecksum.contentEquals(storedTablesChecksum)) {
                throw SuperImageException("metadata tables SHA-256 校验失败")
            }

            val partitionTable = tableRange(header, 80, tablesSize, 52, "partition")
            val extentTable = tableRange(header, 92, tablesSize, 24, "extent")
            val groupTable = tableRange(header, 104, tablesSize, 48, "group")
            val blockDeviceTable = tableRange(header, 116, tablesSize, 64, "block device")

            val slotSuffix = if (slot == 0) "_a" else "_b"

            val groups = (0 until groupTable.count).map { i ->
                val base = groupTable.offset + i * groupTable.entrySize
                var name = cString(tables, base, 36)
                val flags = leInt(tables, base + 36)
                if (flags and LP_GROUP_SLOT_SUFFIXED != 0) name += slotSuffix
                name
            }

            val blockDevices = (0 until blockDeviceTable.count).map { i ->
                val base = blockDeviceTable.offset + i * blockDeviceTable.entrySize
                var name = cString(tables, base + 24, 36)
                val flags = leInt(tables, base + 60)
                if (flags and LP_BLOCK_DEVICE_SLOT_SUFFIXED != 0) name += slotSuffix
                BlockDevice(
                    name = name,
                    firstLogicalSector = leLong(tables, base),
                    sizeBytes = leLong(tables, base + 16)
                )
            }
            if (blockDevices.isEmpty()) throw SuperImageException("metadata 没有 block device 表项")
            if (geometry.metadataRegionSize > blockDevices[0].firstLogicalSector * LP_SECTOR_SIZE) {
                throw SuperImageException(
                    "metadata 区（${geometry.metadataRegionSize} 字节）与数据区重叠：" +
                        "first_logical_sector=${blockDevices[0].firstLogicalSector}"
                )
            }

            val extents = (0 until extentTable.count).map { i ->
                val base = extentTable.offset + i * extentTable.entrySize
                Extent(
                    numSectors = leLong(tables, base),
                    targetType = leInt(tables, base + 8),
                    targetData = leLong(tables, base + 12),
                    targetSource = leInt(tables, base + 20)
                )
            }
            extents.forEachIndexed { i, extent ->
                if (extent.numSectors < 0 || extent.targetData < 0) {
                    throw SuperImageException("extent $i 含负数/溢出的扇区值")
                }
                if (extent.targetType == LP_TARGET_TYPE_LINEAR && extent.targetSource !in blockDevices.indices) {
                    throw SuperImageException("extent $i 的 target_source=${extent.targetSource} 超出 block device 表")
                }
            }

            val partitions = (0 until partitionTable.count).map { i ->
                val base = partitionTable.offset + i * partitionTable.entrySize
                val rawName = cString(tables, base, 36)
                if (rawName.isBlank()) throw SuperImageException("分区 $i 的名称为空")
                var name = rawName
                var attributes = leInt(tables, base + 36)
                if (attributes and LP_PARTITION_ATTR_SLOT_SUFFIXED != 0) {
                    name += slotSuffix
                    attributes = attributes and LP_PARTITION_ATTR_SLOT_SUFFIXED.inv()
                }
                val firstExtent = uInt(tables, base + 40)
                val numExtents = uInt(tables, base + 44)
                val groupIndex = uInt(tables, base + 48).toInt()
                if (firstExtent + numExtents > extents.size.toLong()) {
                    throw SuperImageException("分区 $name 的 extent 范围 ${firstExtent}+${numExtents} 超出 extent 表")
                }
                if (groupIndex !in groups.indices) {
                    throw SuperImageException("分区 $name 的 group_index=$groupIndex 超出 group 表")
                }
                Partition(
                    name = name,
                    attributes = attributes,
                    extents = extents.subList(firstExtent.toInt(), (firstExtent + numExtents).toInt()),
                    group = groups[groupIndex]
                )
            }

            val flags = if (headerSize >= 132) leInt(header, 128) else 0
            return Metadata(major, minor, flags, partitions, blockDevices)
        }

        private data class TableRange(val offset: Int, val count: Int, val entrySize: Int)

        private fun tableRange(
            header: ByteArray,
            descriptorOffset: Int,
            tablesSize: Long,
            expectedEntrySize: Int,
            label: String
        ): TableRange {
            val offset = uInt(header, descriptorOffset)
            val count = uInt(header, descriptorOffset + 4)
            val entrySize = uInt(header, descriptorOffset + 8)
            if (entrySize != expectedEntrySize.toLong()) {
                throw SuperImageException("$label 表的 entry_size=$entrySize，期望 $expectedEntrySize")
            }
            if (offset + count * entrySize > tablesSize) {
                throw SuperImageException("$label 表越界：offset=$offset count=$count entry_size=$entrySize tables_size=$tablesSize")
            }
            return TableRange(offset.toInt(), count.toInt(), entrySize.toInt())
        }

        private fun sanitizeName(name: String): String {
            val cleaned = name.map { ch ->
                val safe = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
                    ch == '.' || ch == '_' || ch == '-'
                if (safe) ch else '_'
            }.joinToString("")
            return cleaned.trim('.', '_', '-').ifBlank { "partition" }
        }
    }
}

// ---- LP metadata 常量与小端读取 ----

private const val LP_PARTITION_RESERVED_BYTES = 4096L
private const val LP_METADATA_GEOMETRY_SIZE = 4096L
private const val LP_SECTOR_SIZE = 512L
private const val LP_METADATA_GEOMETRY_MAGIC = 0x616c4467
private const val LP_METADATA_HEADER_MAGIC = 0x414C5030
private const val LP_METADATA_MAJOR_VERSION = 10
private const val LP_METADATA_MINOR_VERSION_MAX = 2
private const val LP_TARGET_TYPE_LINEAR = 0
private const val LP_TARGET_TYPE_ZERO = 1
private const val LP_PARTITION_ATTR_SLOT_SUFFIXED = 1 shl 1
private const val LP_PARTITION_ATTR_DISABLED = 1 shl 3
private const val LP_BLOCK_DEVICE_SLOT_SUFFIXED = 1 shl 0
private const val LP_GROUP_SLOT_SUFFIXED = 1 shl 0

private fun leShort(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun leInt(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

private fun uInt(bytes: ByteArray, offset: Int): Long = leInt(bytes, offset).toLong() and 0xFFFFFFFFL

private fun leLong(bytes: ByteArray, offset: Int): Long {
    var value = 0L
    for (i in 0 until 8) value = value or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
    return value
}

private fun cString(bytes: ByteArray, offset: Int, length: Int): String {
    var end = offset
    val limit = offset + length
    while (end < limit && bytes[end] != 0.toByte()) end++
    return String(bytes, offset, end - offset, Charsets.UTF_8)
}
