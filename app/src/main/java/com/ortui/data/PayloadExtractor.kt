package com.ortui.data

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * 解析 A/B OTA 的 payload.bin（update_engine 格式），把 system/vendor/boot 等分区流式解出。
 *
 * 只处理可以离线还原的操作（REPLACE / REPLACE_BZ / REPLACE_XZ / ZERO）；
 * SOURCE_COPY、BSDIFF 等依赖旧分区的操作会明确标记不支持。
 */
class PayloadExtractor(private val payload: File, private val outDir: File) {

    data class PartitionInfo(val name: String, val size: Long)

    data class Extracted(
        val name: String,
        val file: File?,
        val size: Long,
        val supported: Boolean,
        val note: String
    )

    private data class Extent(val startBlock: Long, val numBlocks: Long)
    private data class Operation(
        val type: Int,
        val dataOffset: Long,
        val dataLength: Long,
        val dst: List<Extent>
    )
    private data class Partition(val name: String, val size: Long, val ops: List<Operation>)
    private data class Manifest(val partitions: List<Partition>, val blockSize: Int, val dataStart: Long)

    fun listPartitions(): List<PartitionInfo> =
        parse().partitions.map { PartitionInfo(it.name, it.size) }

    fun extract(
        only: Set<String>? = null,
        onProgress: (String, Int) -> Unit = { _, _ -> },
        isActive: () -> Boolean = { true }
    ): List<Extracted> {
        val manifest = parse()
        outDir.mkdirs()
        val targets = manifest.partitions.filter { only == null || it.name in only }
        val results = mutableListOf<Extracted>()
        RandomAccessFile(payload, "r").use { source ->
            targets.forEachIndexed { index, part ->
                if (!isActive()) throw IOException("已取消")
                val percent = if (targets.isEmpty()) 100 else index * 100 / targets.size
                onProgress("解包 payload 分区 ${part.name}", percent)
                results += extractPartition(source, manifest, part, isActive)
            }
        }
        onProgress("payload 解包完成", 100)
        return results
    }

    private fun extractPartition(
        source: RandomAccessFile,
        manifest: Manifest,
        part: Partition,
        isActive: () -> Boolean
    ): Extracted {
        val target = File(outDir, "${part.name}.img")
        val totalBlocks = part.ops.sumOf { op -> op.dst.sumOf { it.numBlocks } }
        val expected = if (part.size > 0) part.size else totalBlocks * manifest.blockSize

        var unsupported = ""
        try {
            RandomAccessFile(target, "rw").use { out ->
                out.setLength(expected)
                for (op in part.ops) {
                    if (!isActive()) throw IOException("已取消")
                    when (op.type) {
                        0 -> slice(source, manifest.dataStart + op.dataOffset, op.dataLength).use { data ->
                            writeExtents(out, op.dst, manifest.blockSize, data, op.dataLength, expected)
                        }
                        1 -> slice(source, manifest.dataStart + op.dataOffset, op.dataLength).use { raw ->
                            BZip2CompressorInputStream(raw).use { data ->
                                writeExtents(out, op.dst, manifest.blockSize, data, Long.MAX_VALUE, expected)
                            }
                        }
                        8 -> slice(source, manifest.dataStart + op.dataOffset, op.dataLength).use { raw ->
                            XZInputStream(raw).use { data ->
                                writeExtents(out, op.dst, manifest.blockSize, data, Long.MAX_VALUE, expected)
                            }
                        }
                        6 -> writeZeros(out, op.dst, manifest.blockSize, expected)
                        else -> {
                            unsupported = "操作类型 ${op.type} 需要旧分区数据，无法离线解包"
                        }
                    }
                    if (unsupported.isNotEmpty()) break
                }
            }
        } catch (e: Exception) {
            target.delete()
            return Extracted(part.name, null, expected, false, e.message ?: "解包失败")
        }
        if (unsupported.isNotEmpty()) {
            target.delete()
            return Extracted(part.name, null, expected, false, unsupported)
        }
        return Extracted(part.name, target, target.length(), true, "已解出 raw 镜像")
    }

    private fun writeExtents(
        out: RandomAccessFile,
        dst: List<Extent>,
        blockSize: Int,
        data: InputStream,
        length: Long,
        partitionSize: Long
    ) {
        var remaining = length
        val buffer = ByteArray(1024 * 1024)
        for (extent in dst) {
            var pos = extent.startBlock * blockSize
            var capacity = extent.numBlocks * blockSize
            while (capacity > 0 && remaining > 0) {
                val room = if (partitionSize > 0) (partitionSize - pos).coerceAtMost(capacity) else capacity
                if (room <= 0) return
                val want = minOf(room, remaining, buffer.size.toLong()).toInt()
                val read = data.read(buffer, 0, want)
                if (read <= 0) throw EOFException("payload 数据不足")
                out.seek(pos)
                out.write(buffer, 0, read)
                pos += read
                capacity -= read
                remaining -= read
            }
            if (remaining <= 0) break
        }
    }

    private fun writeZeros(out: RandomAccessFile, dst: List<Extent>, blockSize: Int, partitionSize: Long) {
        val buffer = ByteArray(1024 * 1024)
        for (extent in dst) {
            var pos = extent.startBlock * blockSize
            var left = extent.numBlocks * blockSize
            while (left > 0) {
                if (partitionSize > 0 && pos >= partitionSize) break
                val n = minOf(left, buffer.size.toLong()).toInt()
                out.seek(pos)
                out.write(buffer, 0, n)
                pos += n
                left -= n
            }
        }
    }

    private fun slice(source: RandomAccessFile, start: Long, length: Long): InputStream =
        RafSlice(source, start, length)

    private class RafSlice(
        private val raf: RandomAccessFile,
        private var position: Long,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val want = minOf(len.toLong(), remaining).toInt()
            raf.seek(position)
            val n = raf.read(b, off, want)
            if (n > 0) {
                position += n
                remaining -= n
            }
            return n
        }
    }

    private fun parse(): Manifest {
        RandomAccessFile(payload, "r").use { raf ->
            if (raf.length() < 20) throw IOException("不是有效的 payload.bin（文件过短）")
            val magic = ByteArray(4)
            raf.readFully(magic)
            if (String(magic, Charsets.ISO_8859_1) != "CrAU") throw IOException("不是有效的 payload.bin")
            val version = raf.readLong()
            val manifestSize = raf.readLong()
            if (manifestSize <= 0 || manifestSize > 64L * 1024 * 1024)
                throw IOException("payload manifest 大小异常（$manifestSize 字节）")
            // update_engine 的头部顺序是：magic(4) version(8) manifest_size(8)
            // [metadata_signature_size(4, 仅 v2+)] manifest metadata-signature。
            // 签名长度在 manifest 之前，先读它才能定位 manifest 的起点。
            var headerSize = 20L
            var sigSize = 0L
            if (version >= 2) {
                if (raf.length() < 24) throw IOException("payload v$version 头部不完整")
                sigSize = raf.readInt().toLong() and 0xFFFFFFFFL
                headerSize += 4
            }
            if (headerSize + manifestSize > raf.length())
                throw IOException("payload manifest 越界：声明 $manifestSize 字节，实际不足")
            val manifestBytes = ByteArray(manifestSize.toInt())
            raf.readFully(manifestBytes)
            val dataStart = headerSize + manifestSize + sigSize
            if (dataStart > raf.length()) throw IOException("payload 数据区偏移越界（$dataStart）")
            val partitions = mutableListOf<Partition>()
            var blockSize = 4096
            val proto = Proto(manifestBytes)
            while (proto.hasMore()) {
                val at = proto.offset()
                val (field, wire) = try {
                    proto.tag()
                } catch (e: IOException) {
                    // Vendor payloads sometimes pad the metadata tail; zero bytes are not
                    // valid protobuf and only appear after the last real field.
                    if (paddingAt(manifestBytes, at)) break
                    throw ManifestException("manifest 字段解析失败（偏移 $at）：${e.message}")
                }
                try {
                    when {
                        field == 3 && wire == 0 -> blockSize = proto.varint().toInt()
                        field == 13 && wire == 2 -> partitions += parsePartition(proto.bytes())
                        else -> proto.skip(wire)
                    }
                } catch (e: IOException) {
                    val where = if (field == 13) "分区" else "字段 $field"
                    throw ManifestException("manifest $where 解析失败（偏移 $at，wire $wire）：${e.message}")
                }
            }
            if (blockSize !in 512..65536) throw ManifestException("payload 块大小异常：$blockSize")
            if (partitions.isEmpty()) throw ManifestException("payload manifest 里没有任何分区")
            return Manifest(partitions, blockSize, dataStart)
        }
    }

    private fun paddingAt(bytes: ByteArray, at: Int): Boolean {
        if (at >= bytes.size) return true
        for (i in at until bytes.size) if (bytes[i].toInt() != 0) return false
        return true
    }

    private fun parsePartition(bytes: ByteArray): Partition {
        val proto = Proto(bytes)
        var name = ""
        var size = 0L
        val ops = mutableListOf<Operation>()
        while (proto.hasMore()) {
            val (field, wire) = proto.tag()
            when {
                field == 1 && wire == 2 -> name = String(proto.bytes(), Charsets.UTF_8).trimEnd('\u0000')
                field == 5 && wire == 2 -> {
                    val info = Proto(proto.bytes())
                    while (info.hasMore()) {
                        val (f, w) = info.tag()
                        if (f == 1 && w == 0) size = info.varint() else info.skip(w)
                    }
                }
                field == 8 && wire == 2 -> ops += parseOperation(proto.bytes())
                else -> proto.skip(wire)
            }
        }
        return Partition(name, size, ops)
    }

    private fun parseOperation(bytes: ByteArray): Operation {
        val proto = Proto(bytes)
        var type = -1
        var dataOffset = 0L
        var dataLength = 0L
        val dst = mutableListOf<Extent>()
        while (proto.hasMore()) {
            val (field, wire) = proto.tag()
            when {
                field == 1 && wire == 0 -> type = proto.varint().toInt()
                field == 2 && wire == 0 -> dataOffset = proto.varint()
                field == 3 && wire == 0 -> dataLength = proto.varint()
                field == 6 && wire == 2 -> {
                    val ext = Proto(proto.bytes())
                    var start = 0L
                    var blocks = 0L
                    while (ext.hasMore()) {
                        val (f, w) = ext.tag()
                        when {
                            f == 1 && w == 0 -> start = ext.varint()
                            f == 2 && w == 0 -> blocks = ext.varint()
                            else -> ext.skip(w)
                        }
                    }
                    dst += Extent(start, blocks)
                }
                else -> proto.skip(wire)
            }
        }
        return Operation(type, dataOffset, dataLength, dst)
    }

    internal class Proto(private val bytes: ByteArray) {
        private var pos = 0
        fun hasMore(): Boolean = pos < bytes.size
        fun offset(): Int = pos

        fun varint(): Long {
            var shift = 0
            var result = 0L
            while (true) {
                if (pos >= bytes.size) throw IOException("protobuf 数据截断（偏移 $pos）")
                val byte = bytes[pos++].toInt() and 0xFF
                result = result or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw IOException("protobuf varint 过长（偏移 $pos）")
            }
        }

        fun tag(): Pair<Int, Int> {
            val at = pos
            val value = varint()
            val field = (value ushr 3).toInt()
            if (field <= 0) throw IOException("protobuf 字段号非法（偏移 $at）")
            return field to (value and 7L).toInt()
        }

        /**
         * A length-delimited field. Lengths are read as 64-bit and range-checked before
         * narrowing: an update_engine manifest may carry multi-megabyte messages, and some
         * vendor payloads pad the metadata tail with zeros. Both used to surface as a
         * misleading "protobuf 长度越界".
         */
        fun bytes(): ByteArray {
            val at = pos
            val length = varint()
            if (length < 0 || length > Int.MAX_VALUE.toLong())
                throw IOException("protobuf 长度超出 32 位范围（偏移 $at，长度 $length）")
            val len = length.toInt()
            if (len > bytes.size - pos)
                throw IOException("protobuf 长度越界（偏移 $at 需要 $len 字节，剩余 ${bytes.size - pos}）")
            val result = bytes.copyOfRange(pos, pos + len)
            pos += len
            return result
        }

        fun skip(wire: Int) {
            val at = pos
            when (wire) {
                0 -> varint()
                1 -> need(8, at)
                2 -> {
                    val length = varint()
                    if (length < 0 || length > Int.MAX_VALUE.toLong())
                        throw IOException("protobuf 长度超出 32 位范围（偏移 $at）")
                    need(length.toInt(), at)
                    pos += length.toInt()
                }
                3 -> {  // deprecated start-group: skip until matching end-group, nested groups included
                    var depth = 1
                    while (depth > 0 && hasMore()) {
                        val innerWire = tag().second
                        if (innerWire == 4) depth-- else skip(innerWire)
                    }
                }
                4 -> Unit  // end-group: the enclosing skip(3) consumes it
                5 -> need(4, at)
                else -> throw IOException("不支持的 protobuf wire type $wire（偏移 $at）")
            }
        }

        private fun need(n: Int, at: Int) {
            if (n > bytes.size - pos)
                throw IOException("protobuf 数据截断（偏移 $at 需要 $n 字节，剩余 ${bytes.size - pos}）")
        }
    }

    /** Where a payload's metadata does not follow the public update_engine layout. */
    class ManifestException(message: String) : IOException(message)
}
