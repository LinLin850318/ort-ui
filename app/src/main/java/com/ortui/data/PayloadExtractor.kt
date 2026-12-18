// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale

/**
 * 解析 A/B OTA 的 payload.bin（update_engine 格式），把 system/vendor/boot 等分区流式解出。
 *
 * 只处理可以离线还原的操作（REPLACE / REPLACE_BZ / REPLACE_XZ / ZERO）；
 * SOURCE_COPY、BSDIFF 等依赖旧分区的操作会明确标记不支持。
 */
/**
 * @param payload 承载 payload.bin 的文件。卡刷包里的 payload.bin 是 stored（不压缩）时，
 *   可以直接把它所在的 zip 传进来，用 [base] 指到数据起点——省掉「先把 11 GB 复制出来」
 *   这一步，手机上也少占十几 GB 空间。
 * @param base payload.bin 在 [payload] 文件里的起始偏移。
 * @param payloadBytes payload.bin 的字节数；&lt; 0 表示直到文件末尾。
 */
class PayloadExtractor(
    private val payload: File,
    private val outDir: File,
    private val base: Long = 0L,
    payloadBytes: Long = -1L
) {

    /** payload.bin 自身有多长（不含 base）。 */
    private val bytes: Long = if (payloadBytes >= 0) payloadBytes else (payload.length() - base)

    data class PartitionInfo(val name: String, val size: Long)

    data class Extracted(
        val name: String,
        val file: File?,
        val size: Long,
        val supported: Boolean,
        val note: String
    )

    private data class Extent(val startBlock: Long, val numBlocks: Long)
    companion object {
        /** 超过这么久没有新字节就当卡死，而不是慢；测试里可以调小。 */
        @Volatile internal var STALL_MS: Long = 25_000

        /** 单个分区的总时长上限：慢可以，卡死不行。 */
        /**
         * 单个分区的时间上限。一个分区现在由 4–6 个线程并行解，最大的 odm / my_stock（4 GB 级）
         * 也就几分钟；留 45 分钟是给极慢的存储兜底，真卡住由 [STALL_MS] 识别。
         */
        @Volatile internal var PARTITION_BUDGET_MS: Long = 2_700_000

        /** 解压线程数：核数、内存、上限三者的最小值。 */
        internal fun opThreads(): Int {
            val cores = Runtime.getRuntime().availableProcessors()
            // 每线程一个 XZ 解码器（字典常 8–64 MB）+ 一个 4 MB 缓冲，按 96 MB 估算。
            val byHeap = (Runtime.getRuntime().maxMemory() / (96L * 1024 * 1024)).toInt().coerceAtLeast(1)
            return minOf(cores, 6, byHeap).coerceAtLeast(1)
        }

        /** 每个解压线程一个 4 MB 缓冲：500 个 op 只分配一次，不会变成分配风暴。 */
        private val threadBuffer = ThreadLocal.withInitial { ByteArray(4 * 1024 * 1024) }

        /**
         * 虚拟机不接基带/不看 dtbo 之外的私有固件：这些分区对启动没有任何作用，
         * 但在厂商 payload 里常常是「XZ 流与声明长度不符」的常客，卡在 2–10 MB 一动不动。
         * 默认直接跳过，用户确实想要时传 includeOptional = true。
         */
        internal val OPTIONAL: Set<String> = setOf(
            "modem", "modem_ab", "modem_firmware", "modem_firmware_ab",
            "mdtp", "mdtp_ab", "mdtpsec", "mdtpsec_ab",
            "bluetooth", "bluetooth_ab", "dsp", "dsp_ab",
            "aop", "aop_ab", "tz", "tz_ab", "hyp", "hyp_ab",
            "xbl", "xbl_ab", "xbl_config", "xbl_config_ab",
            "abl", "abl_ab", "devcfg", "devcfg_ab", "keymaster", "keymaster_ab"
        )

        internal fun isOptional(name: String): Boolean {
            val n = name.lowercase(Locale.US)
            if (n in OPTIONAL) return true
            if (n.endsWith("_a") || n.endsWith("_b")) return n.dropLast(2) in OPTIONAL
            return false
        }

        /**
         * 只读 payload 头部就把分区清单拿出来，不解一个字节的数据。
         *
         * 向导原来对卡刷包只能列出一行「全部系统分区（payload 内含…）」，因为 manifest
         * 藏在 payload.bin 里面，而 payload.bin 有几个 GB，体检阶段不能整份复制出来。
         * 其实 manifest 就在文件最前面：magic(4) + version(8) + manifest_size(8)
         * [+ signature_size(4)] + manifest，几 MB，从 zip 流里读开头就够。
         */
        fun peekPartitions(stream: InputStream): List<PartitionInfo> {
            val data = java.io.DataInputStream(java.io.BufferedInputStream(stream, 1 shl 16))
            val magic = ByteArray(4)
            data.readFully(magic)
            if (String(magic, Charsets.ISO_8859_1) != "CrAU") throw IOException("不是 payload.bin")
            val version = data.readLong()
            val manifestSize = data.readLong()
            if (manifestSize <= 0 || manifestSize > 64L * 1024 * 1024)
                throw IOException("payload manifest 大小异常（$manifestSize）")
            if (version >= 2) data.readInt() // metadata signature size，manifest 之外，跳过
            val manifestBytes = ByteArray(manifestSize.toInt())
            data.readFully(manifestBytes)

            val out = mutableListOf<PartitionInfo>()
            val proto = Proto(manifestBytes)
            while (proto.hasMore()) {
                val at = proto.offset()
                val (field, wire) = try {
                    proto.tag()
                } catch (e: IOException) {
                    // 厂商会补零到对齐，零不是合法 protobuf，只出现在末尾。
                    if (isPaddingAt(manifestBytes, at)) break
                    break
                }
                if (field == 13 && wire == 2) {
                    val bytes = proto.bytes()
                    val part = Proto(bytes)
                    var name = ""
                    var size = 0L
                    while (part.hasMore()) {
                        val (f, w) = part.tag()
                        when {
                            f == 1 && w == 2 -> name = String(part.bytes(), Charsets.UTF_8).trimEnd('\u0000')
                            /* PartitionInfo 的字段号随 AOSP 版本漂移：新包把 new_partition_info
                             * 放在 7，标准包放在 5，少数厂商放 6。只看 5 会让整包大小读成 0，
                             * 向导里全是「—」，解包阶段的总量也退化成 1 字节，百分比直接卡住。 */
                            f in 5..7 && w == 2 -> size = maxOf(size, partitionInfoSize(part.bytes()))
                            else -> part.skip(w)
                        }
                    }
                    if (name.isNotBlank()) out += PartitionInfo(name, size)
                } else proto.skip(wire)
            }
            return out
        }

        /** PartitionInfo{size=1, hash=2} → size。字段号不确定，调用方按 5/6/7 都试一遍。 */
        internal fun partitionInfoSize(bytes: ByteArray): Long {
            val info = Proto(bytes)
            var size = 0L
            while (info.hasMore()) {
                val (f, w) = try { info.tag() } catch (e: IOException) { break }
                if (f == 1 && w == 0) size = size.coerceAtLeast(info.varint()) else info.skip(w)
            }
            return size
        }

        internal fun isPaddingAt(bytes: ByteArray, at: Int): Boolean {
            if (at >= bytes.size) return true
            for (i in at until bytes.size) if (bytes[i].toInt() != 0) return false
            return true
        }
    }

    /** 解包停滞时用来打断当前分区：置位后写入循环在下一个缓冲就退出。 */
    private class Abort {
        @Volatile var aborted = false
        @Volatile var reason = "解包停滞"
        /** 卡住时的定位信息：写到第几个 op、写到多少字节、目标文件偏移。 */
        @Volatile var opIndex = -1
        @Volatile var written = 0L
        @Volatile var dataOff = 0L
        @Volatile var opType = -1
    }

    private data class Operation(
        val type: Int,
        val dataOffset: Long,
        val dataLength: Long,
        val dst: List<Extent>
    )
    private data class Partition(val name: String, val size: Long, val ops: List<Operation>)
    private data class Manifest(
        val partitions: List<Partition>,
        val blockSize: Int,
        val dataStart: Long,
        val damaged: List<Pair<String, String>> = emptyList()
    )

    fun listPartitions(): List<PartitionInfo> =
        parse().partitions.map { PartitionInfo(it.name, it.size) }

    fun extract(
        only: Set<String>? = null,
        includeOptional: Boolean = false,
        onProgress: (String, Int) -> Unit = { _, _ -> },
        isActive: () -> Boolean = { true }
    ): List<Extracted> {
        val manifest = parse()
        outDir.mkdirs()
        val results = mutableListOf<Extracted>()
        val selected = manifest.partitions.filter { part ->
            // 向导勾的是去掉 _a/_b 槽位后缀的分区键，payload 里未必带同样的名字。
            only == null || part.name in only || ImportPartitions.key(part.name) in only
        }
        // 先把对启动无用的私有固件摘出去：modem 卡住不会再把整个导入拖死。
        val targets = if (includeOptional) selected else selected.filterNot { isOptional(it.name) }
        if (!includeOptional) {
            selected.filter { isOptional(it.name) }.forEach {
                results += Extracted(
                    it.name, null, it.size, true,
                    "已跳过（虚拟机不接基带/私有固件，不影响启动）"
                )
            }
        }
        /* 老包里 size 就是 0：总量退化成「extents 字节数」，也不会再让百分比饱和。 */
        val totalBytes = targets.sumOf { expectedSizeOf(it, manifest) }.coerceAtLeast(1)
        // A partition whose metadata is broken must not take the other nine with it.
        manifest.damaged.forEach { (where, why) ->
            results += Extracted("损坏分区@$where", null, 0, false, "元数据无法解析：$why")
        }
        var doneBytes = 0L

        // A vendor ROM's system_ext is 2–4 GB; failing after ten minutes of writes because the
        // disk filled is worse than saying so now.
        val needed = targets.sumOf { part ->
            val existing = File(outDir, "${part.name}.img").length()
            (expectedSizeOf(part, manifest) - existing).coerceAtLeast(0)
        }
        val free = outDir.usableSpace
        if (needed > 0 && free in 1 until needed) {
            val message = "存储空间不足：" + gb(needed) + " 需要，" + gb(free) + " 可用"
            onProgress(message, 0)
            return targets.map { Extracted(it.name, null, it.size, false, message) }
        }

        // A vendor payload is several GB of XZ data: minutes of writes, not seconds. The
        // percentage alone stops moving for long stretches inside one partition, which reads
        // as "hung at 60%". So the message carries the megabytes and the current rate, and a
        // beat repeats it every two seconds even when no new block landes.
        val beat = Beat()
        // The beat used to call the caller's onProgress directly: one exception there (a
        // cancelled collector, a StateFlow update on a torn-down scope) killed the ticker
        // thread, and the page then sat on the last message forever while bytes kept moving.
        // Progress is not worth crashing a thread over, so every emit goes through this.
        val emit: (String, Int) -> Unit = { text, pct -> runCatching { onProgress(text, pct) } }
        val ticker = Thread {
            while (beat.running) {
                try { Thread.sleep(2_000) } catch (interrupted: InterruptedException) { return@Thread }
                runCatching { beat.emit(emit, totalBytes) }
            }
        }.apply { isDaemon = true; name = "payload-beat"; start() }

        // 解压是纯 CPU 活：一个 op 一个任务丢进线程池，四到六个核一起跑。
        // 手机上单线程解 14 GB 要三四十分钟，这是把导入压进十分钟以内的关键。
        val pool = java.util.concurrent.Executors.newFixedThreadPool(opThreads()) { r ->
            Thread(r, "payload-op").apply { isDaemon = true }
        }
        try {
            RandomAccessFile(payload, "r").use { source ->
                targets.forEachIndexed { idx, part ->
                    if (!isActive()) throw IOException("已取消")
                    val base = doneBytes
                    beat.begin(part.name, base, part.size.coerceAtLeast(0), idx + 1, targets.size)
                    // One broken partition must not take the rest of the ROM with it. A vendor
                    // payload that dies at 61% is almost always a single bad extent inside
                    // product or system_ext; the other nine images are still usable, so the
                    // failure is recorded against that one partition and extraction goes on.
                    val produced = try {
                        extractGuarded(manifest, part, isActive, pool) { wrote ->
                            beat.at(base + wrote)
                            val percent = (((base + wrote) * 100) / totalBytes).toInt().coerceIn(0, 99)
                            emit(beat.label(base + wrote), percent)
                        }
                    } catch (cancel: IOException) {
                        if (!isActive()) throw cancel
                        val why = cancel.message ?: "写入失败"
                        results += Extracted(part.name, null, part.size, false, "解包中断：$why")
                        emit("跳过 ${part.name} · $why", (((base) * 100) / totalBytes).toInt().coerceIn(0, 99))
                        doneBytes += part.size.coerceAtLeast(0)
                        return@forEachIndexed
                    }
                    results += produced
                    // A guarded partition that was aborted returns without ever touching
                    // onWrote, so the last visible line stayed on the partition it had
                    // abandoned. Every partition now ends with a line of its own.
                    if (!produced.supported) {
                        emit("跳过 ${produced.name} · ${produced.note}", (((base) * 100) / totalBytes).toInt().coerceIn(0, 99))
                    }
                    doneBytes += expectedSizeOf(part, manifest)
                }
            }
        } finally {
            pool.shutdownNow()
            beat.stop()
            ticker.interrupt()
        }
        onProgress("payload 解包完成", 100)
        return results
    }

    /**
     * 一个分区在独立线程里解；主线程盯着「多久没有新字节」，超过 [STALL_MS] 就置中止标志、
     * 关掉这路 payload 句柄，让该分区干净失败，接着解下一个。以前 vendor 的 XZ 流卡住时
     * 只是界面停在 61%，现在会明确写「vendor 解包停滞 … 已跳过」，导入能走完。
     */
    private fun extractGuarded(
        manifest: Manifest,
        part: Partition,
        isActive: () -> Boolean,
        pool: java.util.concurrent.ExecutorService?,
        onWrote: (Long) -> Unit
    ): Extracted {
        val abort = Abort()
        val stamp = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val result = java.util.concurrent.atomic.AtomicReference<Extracted?>()
        val handle = java.util.concurrent.atomic.AtomicReference<RandomAccessFile?>()
        val startedAt = System.currentTimeMillis()
        val worker = Thread({
            result.set(
                extractPartition(payload, manifest, part, isActive, abort, { raf -> handle.set(raf) }, pool) { wrote ->
                    stamp.set(System.currentTimeMillis())
                    onWrote(wrote)
                }
            )
        }, "extract-${part.name}").apply { isDaemon = true; start() }
        while (worker.isAlive) {
            worker.join(1_000)
            if (!worker.isAlive) break
            val now = System.currentTimeMillis()
            val idle = now - stamp.get()
            val spent = now - startedAt
            if (idle >= STALL_MS || spent >= PARTITION_BUDGET_MS) {
                abort.reason = if (idle >= STALL_MS)
                    "${part.name} 解包停滞 ${idle / 1000}s（包不完整或解压卡住），已跳过"
                else
                    "${part.name} 解包超过 ${spent / 1000}s 仍未完成，已跳过（可重试该分区）"
                abort.aborted = true
                runCatching { handle.get()?.channel?.close() }
                worker.join(5_000)
                dumpDiagnostics(part, abort)
                break
            }
        }
        return result.get() ?: Extracted(part.name, null, part.size, false, abort.reason)
    }

    /**
     * 卡死取证：把分区元数据、卡住时的 op 序号/偏移、以及当时所有线程的栈写进文件。
     * 「卡在 2–10 MB」这种没有日志就无法定位的现象，靠这一次快照就能判定是
     * XZ 解码、channel 写盘还是别的地方停住，不用再靠猜。
     */
    private fun dumpDiagnostics(part: Partition, abort: Abort) {
        runCatching {
            val f = File(outDir, "import-diag-${part.name}.txt")
            f.bufferedWriter().use { w ->
                w.write("time=${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date())}\n")
                w.write("partition=${part.name} size=${part.size} blocks=${part.ops.sumOf { o -> o.dst.sumOf { it.numBlocks } }}\n")
                w.write("reason=${abort.reason}\n")
                w.write("stuckAtOp=${abort.opIndex}/${part.ops.size} opType=${abort.opType} dataOff=${abort.dataOff} written=${abort.written}\n")
                val byType = part.ops.groupingBy { it.type }.eachCount().entries.joinToString(", ") { "type${it.key}x${it.value}" }
                w.write("opsByType=$byType\n\n")
                Thread.getAllStackTraces().forEach { (t, st) ->
                    w.write("\"${t.name}\" state=${t.state}\n")
                    st.take(18).forEach { w.write("    at $it\n") }
                    w.write("\n")
                }
            }
            onDiag?.invoke(f)
        }
    }

    /** 诊断文件写好后回调，让 UI 能告诉用户「已保存到哪里」。 */
    var onDiag: ((File) -> Unit)? = null

    /**
     * One partition. Writes go through a channel positioned per extent instead of
     * seek+write per megabyte, progress is reported while the bytes move, and ZERO
     * operations write nothing at all: the file was extended with setLength, so those
     * blocks are already holes that read back as zeros. system_ext carries gigabytes of
     * them, and writing zeros was what made the page look hung.
     */
    private fun extractPartition(
        payloadFile: File,
        manifest: Manifest,
        part: Partition,
        isActive: () -> Boolean,
        abort: Abort,
        register: (RandomAccessFile) -> Unit = {},
        pool: java.util.concurrent.ExecutorService? = null,
        onProgress: (Long) -> Unit
    ): Extracted {
        val target = File(outDir, "${part.name}.img")
        val done = File(outDir, "${part.name}.img.done")
        if (done.isFile && target.isFile && target.length() == expectedSizeOf(part, manifest)) {
            onProgress(expectedSizeOf(part, manifest))
            return Extracted(part.name, target, target.length(), true, "已解出（跳过）")
        }
        done.delete()
        val totalBlocks = part.ops.sumOf { op -> op.dst.sumOf { it.numBlocks } }
        val expected = if (part.size > 0) part.size else totalBlocks * manifest.blockSize

        // 只认能离线还原的 op；其余的在动手写之前就判掉，别写一半再说。
        part.ops.firstOrNull { it.type !in intArrayOf(0, 1, 6, 8) }?.let { bad ->
            val kinds = part.ops.groupingBy { it.type }.eachCount()
                .entries.joinToString(", ") { "${it.key}×${it.value}" }
            return Extracted(
                part.name, null, expected, false,
                "操作类型 ${bad.type} 需要旧分区数据，无法离线解包（分区 ${gb(expected)}，操作类型 $kinds）"
            )
        }

        val source = RandomAccessFile(payloadFile, "r")
        register(source)
        // 进度：所有 worker 共用一个计数器，界面看到的是「这个分区已写多少」。
        val done3 = java.util.concurrent.atomic.AtomicLong(0)
        val reported = java.util.concurrent.atomic.AtomicLong(0)
        val firstError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val push: (Long) -> Unit = { delta ->
            val now = done3.addAndGet(delta)
            val last = reported.get()
            // 每 4 MB 报一次就够界面用了；每块都回调会把主线程刷爆。
            if (now - last >= (4L shl 20) && reported.compareAndSet(last, now)) onProgress(now)
        }

        source.use {
            try {
                RandomAccessFile(target, "rw").use { out ->
                    out.setLength(expected)
                    out.channel.use { sink ->
                        val futures = ArrayList<java.util.concurrent.Future<*>>(part.ops.size)
                        for ((opIdx, op) in part.ops.withIndex()) {
                            if (!isActive()) throw IOException("已取消")
                            if (abort.aborted) throw IOException(abort.reason)
                            if (op.dataLength > 0 && manifest.dataStart + op.dataOffset + op.dataLength > bytes)
                                throw IOException("payload 数据区不完整：" + part.name + " 的操作超出文件末尾")
                            when (op.type) {
                                6 -> push(blocksOf(op.dst, manifest.blockSize, expected))
                                else -> {
                                    val task = {
                                        if (firstError.get() == null && isActive() && !abort.aborted) {
                                            try {
                                                runOp(source, sink, manifest, op, expected, threadBuffer.get(), abort, push)
                                            } catch (t: Throwable) {
                                                abort.opIndex = opIdx
                                                abort.opType = op.type
                                                abort.dataOff = op.dataOffset
                                                abort.written = done3.get()
                                                firstError.compareAndSet(null, t)
                                                abort.reason = t.message ?: "解包失败"
                                                abort.aborted = true
                                            }
                                        }
                                    }
                                    // 厂商包把一个分区切成几百上千个 1–2 MB 的 op，它们写的是
                                    // 互不重叠的 extent：并行解才是把 13 GB 从四十分钟压到几分钟的
                                    // 唯一办法。没有线程池（单测/兜底）就走顺序执行。
                                    val executor = pool
                                    if (executor == null) task() else futures += executor.submit(java.lang.Runnable(task))
                                }
                            }
                        }
                        futures.forEach { it.get() }
                        firstError.get()?.let { throw IOException(it.message ?: "解包失败", it) }
                    }
                }
                // 全部分区的数据都落地了才算数：少一块就是坏镜像，不能标成功。
                if (done3.get() < expected)
                    throw IOException("解包不足：写入 ${gb(done3.get())}，声明 ${gb(expected)}")
            } catch (e: Exception) {
                target.delete()
                val kinds = part.ops.groupingBy { it.type }.eachCount()
                    .entries.joinToString(", ") { "${it.key}×${it.value}" }
                val why = e.message ?: e.javaClass.simpleName
                return Extracted(
                    part.name, null, expected, false,
                    "$why（分区 ${gb(expected)}，操作类型 $kinds）"
                )
            }
        }
        onProgress(expected)
        // A marker only after the whole partition is on disk: a retry then skips what is
        // already done instead of writing gigabytes again.
        done.writeText(expected.toString())
        return Extracted(part.name, target, target.length(), true, "已解出 raw 镜像")
    }

    /** 一个 op 的解压 + 落盘。op 之间没有依赖，所以可以多线程同时跑。 */
    private fun runOp(
        source: RandomAccessFile,
        sink: java.nio.channels.FileChannel,
        manifest: Manifest,
        op: Operation,
        partitionSize: Long,
        buffer: ByteArray,
        abort: Abort,
        onBytes: (Long) -> Unit
    ) {
        val start = base + manifest.dataStart + op.dataOffset
        when (op.type) {
            0 -> slice(source, start, op.dataLength).use { data ->
                copyExtents(sink, op.dst, manifest.blockSize, data, op.dataLength, partitionSize, buffer, abort, onBytes, strict = true)
            }
            1 -> slice(source, start, op.dataLength).use { raw ->
                java.io.BufferedInputStream(raw, 128 * 1024).use { buffered ->
                    BZip2CompressorInputStream(buffered).use { data ->
                        // BZ2 没有「解压后多长」这个字段，严格长度校验会在 extents 填满时
                        // 抛「容量不足」，把整个分区判死。
                        copyExtents(sink, op.dst, manifest.blockSize, data, Long.MAX_VALUE, partitionSize, buffer, abort, onBytes, strict = false)
                    }
                }
            }
            8 -> slice(source, start, op.dataLength).use { raw ->
                java.io.BufferedInputStream(raw, 128 * 1024).use { buffered ->
                    XZInputStream(buffered).use { data ->
                        copyExtents(sink, op.dst, manifest.blockSize, data, Long.MAX_VALUE, partitionSize, buffer, abort, onBytes, strict = false)
                    }
                }
            }
            else -> throw IOException("不支持的 op 类型 ${op.type}")
        }
    }

    /**
     * 把一个 op 的数据灌进它的 extents：绝对位置写、顺序读，每读完一块就把字节数报给
     * 分区级计数器。缓冲区由调用线程持有，所以 500 个 op 只有一次分配。
     */
    private fun copyExtents(
        sink: java.nio.channels.FileChannel,
        dst: List<Extent>,
        blockSize: Int,
        data: InputStream,
        length: Long,
        partitionSize: Long,
        buffer: ByteArray,
        abort: Abort,
        onBytes: (Long) -> Unit,
        strict: Boolean = true
    ): Long {
        var remaining = length
        var total = 0L
        val wrapped = java.nio.ByteBuffer.wrap(buffer)
        for (extent in dst) {
            var pos = extent.startBlock * blockSize
            var capacity = extent.numBlocks * blockSize
            while (capacity > 0 && remaining > 0) {
                if (abort.aborted) throw IOException(abort.reason)
                val room = if (partitionSize > 0) (partitionSize - pos).coerceAtMost(capacity) else capacity
                if (room <= 0) return total
                val want = minOf(room, remaining, buffer.size.toLong()).toInt()
                val read = data.read(buffer, 0, want)
                if (read <= 0) throw EOFException("payload 数据不足")
                wrapped.clear()
                wrapped.limit(read)
                var at = pos
                while (wrapped.hasRemaining()) at += sink.write(wrapped, at)
                pos += read
                capacity -= read
                remaining -= read
                total += read
                onBytes(read.toLong())
            }
            if (remaining <= 0) break
        }
        // extents 装不下声明的数据量：多半是 op 的 dst 解析与 payload 实际不符。
        if (remaining > 0 && strict) {
            throw IOException(
                "extent 容量不足：尚有 $remaining 字节无处写（op 声明 $length，extents 共 $total 字节）"
            )
        }
        return total
    }

    /**
     * Where the extraction is, in megabytes and per second, shared between the writer and the
     * two-second beat. A true stall shows up as a rate of zero instead of a stuck percentage.
     */
    private class Beat {
        @Volatile var running = true
        private var name = ""
        private var start = 0L
        private var size = 0L
        private var finished = 0L
        private var lastBytes = 0L
        private var lastAt = System.nanoTime()
        private var rate = 0.0
        private var stall = 0L
        private var index = 0
        private var count = 0

        @Synchronized fun begin(part: String, base: Long, partSize: Long, idx: Int = 0, cnt: Int = 0) {
            name = part
            start = base
            size = partSize
            index = idx
            count = cnt
            finished = base
            lastBytes = base
            lastAt = System.nanoTime()
            rate = 0.0
            stall = 0
        }

        @Synchronized fun at(bytes: Long) {
            finished = bytes
        }

        /** 第几个分区也要说出来：13 GB 的包解十分钟，只看到 system 一个名字会以为没动。 */
        @Synchronized fun label(bytes: Long): String {
            val ord = if (count > 0) " ($index/$count)" else ""
            return "解包 ${name}${ord} · ${amount(bytes)}"
        }

        @Synchronized fun amount(bytes: Long): String {
            val mb = bytes / (1024 * 1024)
            val total = if (size > 0) " / ${size / (1024 * 1024)} MB" else " MB"
            val speed = if (rate <= 0.0) "等待中" else String.format("%.1f MB/s", rate)
            return "${mb}${total} · ${speed}"
        }

        fun emit(onProgress: (String, Int) -> Unit, totalBytes: Long) {
            val part: String
            val percent: Int
            val text: String
            synchronized(this) {
                val now = System.nanoTime()
                val gained = finished - lastBytes
                val seconds = (now - lastAt) / 1e9
                // Freezing on one number is the symptom people report as "stuck at 61%".
                // Rate is honest, and once nothing has moved for a while the message says
                // how long, so a real hang is distinguishable from a slow decompression.
                if (gained == 0L) stall += seconds.toLong() else stall = 0
                if (seconds > 0 && gained > 0) rate = gained / seconds
                else if (gained == 0L) rate = 0.0
                lastBytes = finished
                lastAt = now
                part = name
                percent = ((finished * 100) / totalBytes).toInt().coerceIn(0, 99)
                val eta = if (rate > 0.05 && totalBytes > finished) {
                    val left = ((totalBytes - finished) / rate).toLong()
                    " · 剩余约 " + when {
                        left >= 3600 -> "${left / 3600}h${(left % 3600) / 60}m"
                        left >= 60 -> "${left / 60}m${left % 60}s"
                        else -> "${left}s"
                    }
                } else ""
                text = if (stall >= 5)
                    "${label(finished)} · 停滞 ${stall}s，25s 后自动跳过"
                else "${label(finished)}${eta}"
            }
            if (part.isNotEmpty()) onProgress(text, percent)
        }

        @Synchronized fun stop() { running = false }
    }

    private fun expectedSizeOf(part: Partition, manifest: Manifest): Long =
        if (part.size > 0) part.size
        else part.ops.sumOf { op -> op.dst.sumOf { it.numBlocks } } * manifest.blockSize

    /** Bytes a ZERO operation covers, clamped to the partition: never written, only counted. */
    private fun blocksOf(dst: List<Extent>, blockSize: Int, partitionSize: Long): Long {
        var total = 0L
        for (extent in dst) {
            val start = extent.startBlock * blockSize
            val length = extent.numBlocks * blockSize
            total += if (partitionSize > 0) (partitionSize - start).coerceIn(0, length) else length
        }
        return total
    }

    private fun slice(source: RandomAccessFile, start: Long, length: Long): InputStream =
        RafSlice(source.channel, start, length)

    private class RafSlice(
        private val channel: java.nio.channels.FileChannel,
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
            val buffer = java.nio.ByteBuffer.wrap(b, off, want)
            var at = position
            var n = 0
            while (buffer.hasRemaining()) {
                val read = channel.read(buffer, at)
                if (read <= 0) break
                at += read
                n += read
            }
            if (n > 0) {
                position += n
                remaining -= n
            }
            return if (n == 0) -1 else n
        }
    }

    private fun parse(): Manifest {
        RandomAccessFile(payload, "r").use { raf ->
            if (bytes < 20) throw IOException("不是有效的 payload.bin（文件过短）")
            raf.seek(base)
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
                if (bytes < 24) throw IOException("payload v$version 头部不完整")
                sigSize = raf.readInt().toLong() and 0xFFFFFFFFL
                headerSize += 4
            }
            if (headerSize + manifestSize > bytes)
                throw IOException("payload manifest 越界：声明 $manifestSize 字节，实际不足")
            val manifestBytes = ByteArray(manifestSize.toInt())
            raf.readFully(manifestBytes)
            val dataStart = headerSize + manifestSize + sigSize
            if (dataStart > bytes) throw IOException("payload 数据区偏移越界（$dataStart）")
            val partitions = mutableListOf<Partition>()
            val damaged = mutableListOf<Pair<String, String>>()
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
                        field == 13 && wire == 2 -> {
                            val where = proto.offset().toString()
                            val bytes = proto.bytes()
                            try {
                                partitions += parsePartition(bytes)
                            } catch (e: IOException) {
                                damaged += where to (e.message ?: "未知错误")
                            }
                        }
                        else -> proto.skip(wire)
                    }
                } catch (e: IOException) {
                    val where = if (field == 13) "分区" else "字段 $field"
                    throw ManifestException("manifest $where 解析失败（偏移 $at，wire $wire）：${e.message}")
                }
            }
            if (blockSize !in 512..65536) throw ManifestException("payload 块大小异常：$blockSize")
            if (partitions.isEmpty()) {
                val why = damaged.firstOrNull()?.second
                throw ManifestException(
                    if (why == null) "payload manifest 里没有任何分区"
                    else "所有分区元数据都无法解析：$why"
                )
            }
            return Manifest(partitions, blockSize, dataStart, damaged)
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
                /* 同 peekPartitions：字段号 5/6/7 都当 PartitionInfo 读，取最大值。 */
                field in 5..7 && wire == 2 -> size = maxOf(size, partitionInfoSize(proto.bytes()))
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

    private fun gb(bytes: Long): String = String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0)
}
