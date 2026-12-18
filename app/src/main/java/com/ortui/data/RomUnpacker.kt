// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import com.ortui.model.PackageType
import com.ortui.model.RomImportException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.brotli.dec.BrotliInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext

/**
 * 把卡刷 / 线刷 / OTA 包解成可启动镜像（unpacked/），并做 sparse→raw、super.img 拆分、格式识别。
 * 不支持的格式（依赖旧分区的 payload 操作、外层 zip 的 OPPO 打包）会明确记录原因。
 */
class RomUnpacker(private val context: Context) {

    data class UnpackedImage(
        val name: String,
        val path: String,
        val size: Long,
        val format: String,
        val bootable: Boolean,
        val note: String
    )

    data class Result(
        val images: List<UnpackedImage>,
        val bootDisk: String,
        val notes: List<String>
    )

    suspend fun unpack(
        pkg: PackageInspector.InspectedPackage,
        packageFile: File,
        targetDir: File,
        only: Set<String>? = null,
        onProgress: (Int, String) -> Unit
    ): Result {
        val workDir = File(targetDir, "unpacked").apply { mkdirs() }
        val notes = mutableListOf<String>()
        val lowerName = pkg.displayName.lowercase(Locale.US)

        when {
            lowerName.endsWith(".ozip") -> unpackOzip(packageFile, workDir, notes, only, onProgress)
            lowerName.endsWith(".ipsw") -> throw RomImportException(
                "iOS 固件 .ipsw 不能在本应用运行：本应用不做 iOS 虚拟化。可用爱思助手（i4Tools）查看/导出固件，但无法启动。"
            )
            PackageInspector.isZip(packageFile) -> unpackZip(packageFile, workDir, notes, only, onProgress)
            PackageInspector.isTarLike(packageFile) -> unpackTar(packageFile, workDir, notes, onProgress)
            else -> {
                onProgress(30, "写入单文件镜像")
                // 保留原扩展名：.iso/.vhd/.vhdx/.qcow2 决定后面按光盘还是磁盘处理。
                val ext = packageFile.extension.lowercase(Locale.US)
                val out = File(workDir, if (ext.isBlank()) "disk.img" else "disk.$ext")
                packageFile.inputStream().use { input -> out.outputStream().use { input.copyTo(it, 1024 * 1024) } }
            }
        }

        onProgress(82, "转换镜像格式")
        val converted = mutableListOf<File>()
        workDir.listFiles()?.sortedBy { it.name }?.forEach { file ->
            coroutineContext.ensureActive()
            if (file.isFile) converted += normalize(file, notes, onProgress)
        }

        val split = splitSuperImages(converted, notes, onProgress)
        val images = split.files.map { file ->
            val format = UnpackFormats.detect(file)
            UnpackedImage(
                name = file.name,
                path = "unpacked/" + file.relativeTo(workDir).path,
                size = file.length(),
                format = format.label,
                bootable = format.bootable || isAndroidBootCandidate(file, split.files),
                note = when (format) {
                    ImageFormat.EXT4, ImageFormat.F2FS -> "文件系统分区镜像，可挂载为数据盘，不能单独作为启动盘"
                    ImageFormat.BOOT -> "Android boot 镜像（内核 + ramdisk），与 system/vendor 分区配对后可实验性直启"
                    ImageFormat.QCOW2 -> "qcow2 完整磁盘镜像"
                    ImageFormat.ISO -> "ISO 光盘镜像"
                    ImageFormat.VHD, ImageFormat.VHDX, ImageFormat.VMDK, ImageFormat.VDI ->
                        "虚拟磁盘镜像，QEMU 启动前会转换为 qcow2"
                    ImageFormat.SPARSE -> "仍是 sparse 格式（转换失败）"
                    ImageFormat.RAW -> if (UnpackFormats.isWholeDisk(file)) "raw 完整磁盘镜像" else "raw 分区镜像，可继续解包"
                    ImageFormat.UNKNOWN -> "未知格式"
                }
            )
        }

        val boot = pickBootDisk(split.files.filterNot { it in split.failed })
        if (boot == null) notes += "没有找到可启动镜像：可以尝试导入完整磁盘镜像，或先用官方工具解包。"
        else onProgress(96, "选择可启动镜像 ${boot.name}")

        return Result(images, boot?.let { "unpacked/${it.name}" }.orEmpty(), notes.distinct())
    }

    private suspend fun unpackZip(
        file: File,
        workDir: File,
        notes: MutableList<String>,
        only: Set<String>?,
        onProgress: (Int, String) -> Unit
    ) {
        ZipOpen.open(file).use { zip ->
            val entries = zip.entries().toList().filterNot { it.isDirectory }
            val lower = entries.map { it.name.lowercase(Locale.US) to it }

            val payload = lower.firstOrNull { it.first.endsWith("payload.bin") }?.second
            // The payload is copied out before it is parsed, so the package and its images
            // exist at once. Saying so up front beats "No space left on device" halfway.
            val free = workDir.usableSpace
            val enough = payload == null || payload.size <= 0 || free <= 0 ||
                free > payload.size + (512L shl 20)
            if (payload != null && !enough) {
                notes += "存储空间不足：" + StorageGuard.gb(payload.size + (512L shl 20)) +
                    " 需要，" + StorageGuard.gb(free) + " 可用，已跳过 payload.bin"
            } else if (payload != null) {
                // OPPO/小米的全量包把 payload.bin 以 stored 方式放在 zip 里：这时它是一段
                // 连续字节，可以直接按偏移读，省掉「先复制 11 GB 再解」这一步——手机上也
                // 少占十几 GB 空间。压缩存储的包仍走复制。
                val stored = ZipPayload.storedOffset(file, payload.name)
                val payloadFile = if (stored == null) File(workDir, "payload.bin") else null
                if (stored != null) {
                    onProgress(12, "就地读取 payload.bin（不复制）")
                } else {
                    onProgress(12, "解出 payload.bin")
                    payloadFile!!.let { out ->
                        zip.getInputStream(payload).use { input ->
                            out.outputStream().use { input.copyTo(it, 1024 * 1024) }
                        }
                    }
                }
                val ctx = coroutineContext
                val extractor = if (stored != null) {
                    PayloadExtractor(file, workDir, stored.first, stored.second)
                } else {
                    PayloadExtractor(payloadFile!!, workDir)
                }
                extractor.onDiag = { f -> notes += "解包停滞诊断已保存：${f.absolutePath}" }
                try {
                    val extracted = extractor.extract(
                        // 分区清单现在从 payload 的 manifest 里读得出来，向导勾了什么就解什么。
                        // 没有清单（老包 / manifest 读不出）时 only 为 null，整包全解。
                        only = only,
                        includeOptional = true,
                        onProgress = { message, pct -> onProgress(12 + pct * 55 / 100, message) },
                        isActive = { ctx.isActive }
                    )
                    extracted.forEach {
                        if (!it.supported) notes += "${it.name}：${it.note}"
                    }
                } catch (e: PayloadExtractor.ManifestException) {
                    // A vendor payload whose metadata is not the public layout is reported
                    // partition-level, and the other entries of the package still unpack.
                    notes += "payload.bin 元数据无法解析：${e.message}"
                } catch (e: java.io.IOException) {
                    notes += "payload.bin 解包中断：${e.message}"
                } finally {
                    payloadFile?.delete()
                }
            }

            // system.new.dat(.br/.zst/.xz) + transfer.list（也覆盖 vendor/product 等同构分区）
            val transferLists = lower.filter { it.first.endsWith(".transfer.list") }
            transferLists.forEach { (transferName, transferEntry) ->
                val base = transferName.substringBeforeLast(".transfer.list")
                val dat = lower.firstOrNull { (name, _) ->
                    name == "$base.new.dat" || name == "$base.new.dat.br" ||
                        name == "$base.new.dat.zst" || name == "$base.new.dat.xz"
                }?.second ?: return@forEach
                onProgress(70, "重建 $base.img")
                // 卡刷包的 new.dat 有三种常见压缩：brotli（.br）、zstd（.zst，新一些的 TWRP 包）、xz。
                val datStream: InputStream = zip.getInputStream(dat).let { raw ->
                    UnpackFormats.openDat(dat.name, raw)
                }
                val target = File(workDir, "$base.img")
                RandomAccessFile(target, "rw").use { out ->
                    datStream.use { data ->
                        zip.getInputStream(transferEntry).use { list ->
                            UnpackFormats.rebuildSystem(list, data, out)
                        }
                    }
                }
            }

            var index = 0
            entries.forEach { entry ->
                coroutineContext.ensureActive()
                val name = entry.name
                val lowerName = name.lowercase(Locale.US)
                if (!PackageInspector.isImageEntry(name)) return@forEach
                // 用户勾掉的分区不解，省一次 GB 级写入与一次卡死可能。
                // 但启动链上的小镜像（boot / init_boot / vbmeta / dtbo…）始终解出来：
                // 它们的清单常常来自 payload，而文件本身又在 zip 里，只按勾选过滤会连带
                // 把 boot.img 丢掉，导入「成功」却起不来。
                val bootChain = ImportPartitions.key(name) in
                    setOf("boot", "init_boot", "vendor_boot", "vbmeta", "dtbo", "vbmeta_system")
                if (!bootChain && only != null && ImportPartitions.key(name) !in only &&
                    name.substringAfterLast('/').substringBeforeLast('.').lowercase(Locale.US) !in only
                ) return@forEach
                if (lowerName.endsWith("payload.bin") || lowerName.endsWith(".transfer.list") ||
                    lowerName.contains(".new.dat")
                ) return@forEach
                val base = name.substringAfterLast('/')
                var out = File(workDir, base)
                while (out.exists()) out = File(workDir, "${base.substringBeforeLast('.')}-${index++}.${base.substringAfterLast('.', "img")}")
                onProgress(70 + index.coerceAtMost(10), "解出 $name")
                zip.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it, 1024 * 1024) } }
            }

            if (lower.any { it.first.endsWith("super.img") }) {
                notes += "含 super.img（动态分区超级镜像）：转换后会解析 LP metadata 并拆分为逻辑分区。"
            }
        }
    }

    private suspend fun unpackTar(
        file: File,
        workDir: File,
        notes: MutableList<String>,
        onProgress: (Int, String) -> Unit
    ) {
        openTar(file).use { tar ->
            var entry = tar.nextEntry
            var index = 0
            while (entry != null) {
                coroutineContext.ensureActive()
                if (!entry.isDirectory) {
                    val name = entry.name
                    if (PackageInspector.isImageEntry(name)) {
                        val base = name.substringAfterLast('/')
                        var out = File(workDir, base)
                        while (out.exists()) out = File(workDir, "${base.substringBeforeLast('.')}-${index++}.${base.substringAfterLast('.', "img")}")
                        onProgress(30 + (index * 3).coerceAtMost(45), "解出 $name")
                        out.outputStream().use { output -> tar.copyTo(output, 1024 * 1024) }
                    }
                }
                entry = tar.nextEntry
            }
        }
        if (workDir.listFiles()?.any { it.name == "super.img" } == true) {
            notes += "含 super.img（动态分区超级镜像）：转换后会解析 LP metadata 并拆分为逻辑分区。"
        }
    }

    /** OPPO .ozip：先解密成 zip / 镜像，再走普通解包流程。 */
    private suspend fun unpackOzip(
        file: File,
        workDir: File,
        notes: MutableList<String>,
        only: Set<String>?,
        onProgress: (Int, String) -> Unit
    ) {
        onProgress(10, "解密 OPPO .ozip")
        val decrypted = try {
            OzipDecryptor.decrypt(file, File(workDir, "ozip-decrypted.bin"))
        } catch (e: OzipDecryptor.OzipException) {
            throw RomImportException("OPPO .ozip 解密失败：${e.message}")
        }
        notes += "OPPO .ozip 已解密（${com.ortui.model.human(decrypted.decryptedSize)}" +
            (if (decrypted.sha1Verified) "，SHA-1 校验通过" else "，头部无 SHA-1，未做哈希校验") + "）"
        if (decrypted.zip) {
            onProgress(40, "解包解密后的 zip")
            unpackZip(decrypted.output, workDir, notes, only, onProgress)
            decrypted.output.delete()
        } else {
            val target = File(workDir, "ozip-decrypted.img")
            if (decrypted.output.renameTo(target)) {
                notes += "解密结果不是 zip，已保存为 ${target.name}（${decrypted.format.label}）"
            } else {
                notes += "解密结果已保存为 ${decrypted.output.name}（${decrypted.format.label}）"
            }
        }
    }

    /**
     * Android sparse → raw。空间不足时保持 sparse 并写明原因，绝不写半张镜像。
     */
    private fun expandSparse(
        file: File,
        notes: MutableList<String>,
        onProgress: (Int, String) -> Unit
    ): File? {
        if (!SparseImageSource.isSparse(file)) return file
        val logical = runCatching { SparseImageSource(file).use { it.length } }.getOrNull() ?: return file
        val free = file.parentFile?.usableSpace ?: 0
        if (free in 1 until logical + (256L shl 20)) {
            notes += "${file.name} 是 sparse 镜像（展开后 ${com.ortui.model.human(logical)}），" +
                "可用空间 ${com.ortui.model.human(free)} 不足，已保持 sparse；QEMU 启动前需要先转 raw。"
            return file
        }
        onProgress(85, "展开 ${file.name} sparse 镜像")
        val raw = File(file.parentFile, file.nameWithoutExtension + ".raw")
        raw.delete()
        return try {
            file.inputStream().use { input ->
                raw.outputStream().use { output -> UnpackFormats.sparseToRaw(input, output) }
            }
            if (raw.length() != logical) {
                raw.delete()
                notes += "${file.name} sparse 展开长度不符（${raw.length()} ≠ $logical），已保留原文件。"
                return file
            }
            file.delete()
            val target = File(file.parentFile, file.name)
            if (raw.renameTo(target)) {
                notes += "${file.name} 已从 sparse 展开为 raw（${com.ortui.model.human(logical)}）。"
                target
            } else {
                notes += "${file.name} 已展开为 ${raw.name}（sparse 原文件保留失败，未删除）。"
                raw
            }
        } catch (e: Exception) {
            raw.delete()
            notes += "${file.name} sparse 展开失败：${e.message ?: e.javaClass.simpleName}"
            file
        }
    }

    private data class SuperSplit(val files: List<File>, val failed: Set<File>)

    /**
     * 把 super.img 拆成逻辑分区。失败时保留原文件并记录原因，
     * 且不把失败的 super 当作可启动镜像。
     */
    private fun splitSuperImages(
        files: List<File>,
        notes: MutableList<String>,
        onProgress: (Int, String) -> Unit
    ): SuperSplit {
        val result = mutableListOf<File>()
        val failed = mutableSetOf<File>()
        var exported = 0
        files.forEach { file ->
            if (!SuperImage.isSuper(file)) {
                // 小米 / OPPO 线刷包里的 product.img 常是 sparse：QEMU 只认 raw，空间够就展开。
                val expanded = expandSparse(file, notes, onProgress)
                result += (expanded ?: file)
                return@forEach
            }
            onProgress(86, "解析 ${file.name} 动态分区")
            val tempDir = File(file.parentFile, ".super-parts")
            tempDir.deleteRecursively()
            var slot = 0
            var logicalBlockSize = 4096
            try {
                val parts = SuperImage.open(file).use { superImage ->
                    slot = superImage.slot
                    logicalBlockSize = superImage.geometry.logicalBlockSize
                    superImage.exportAll(tempDir) { partition ->
                        onProgress(87, "导出逻辑分区 ${partition.name}")
                    }
                }
                if (parts.isEmpty()) {
                    notes += "${file.name}：metadata 中没有可导出的逻辑分区，已保留原文件。"
                    tempDir.deleteRecursively()
                    result += file
                    return@forEach
                }
                val exportedParts = mutableListOf<Pair<SuperImage.Exported, File>>()
                parts.forEach { part ->
                    var target = File(file.parentFile, part.file.name)
                    var index = 2
                    while (target.exists()) {
                        target = File(file.parentFile, "${part.file.nameWithoutExtension}_$index.img")
                        index++
                    }
                    if (!part.file.renameTo(target)) {
                        part.file.copyTo(target)
                        part.file.delete()
                    }
                    exportedParts += part to target
                    result += target
                }
                writeSuperManifest(file, slot, logicalBlockSize, exportedParts, notes)
                tempDir.deleteRecursively()
                exported += parts.size
                val bootable = parts.filter { it.bootable }.map { it.partition.name }
                notes += "${file.name} 已拆分为 ${parts.size} 个逻辑分区" +
                    (if (bootable.isNotEmpty()) "（可引导：${bootable.joinToString("、")}）" else "")
                if (!file.delete()) notes += "原 ${file.name} 删除失败，已保留。"
            } catch (e: Exception) {
                tempDir.deleteRecursively()
                failed += file
                result += file
                notes += "${file.name} 拆分失败：${e.message ?: e.javaClass.simpleName}；已保留原文件。"
            }
        }
        if (exported > 0) onProgress(90, "动态分区拆分完成（$exported 个逻辑分区）")
        return SuperSplit(result, failed)
    }

    /** 记录 super.img 的槽位、逻辑块大小与导出分区，方便外部工具继续处理。 */
    private fun writeSuperManifest(
        source: File,
        slot: Int,
        logicalBlockSize: Int,
        parts: List<Pair<SuperImage.Exported, File>>,
        notes: MutableList<String>
    ) {
        val array = org.json.JSONArray()
        parts.forEach { (part, target) ->
            array.put(org.json.JSONObject().apply {
                put("name", part.partition.name)
                put("file", target.name)
                put("group", part.partition.group)
                put("size", target.length())
                put("format", part.format.label)
                put("bootable", part.bootable)
            })
        }
        val json = org.json.JSONObject().apply {
            put("source", source.name)
            put("slot", slot)
            put("logicalBlockSize", logicalBlockSize)
            put("partitions", array)
        }
        val manifest = File(source.parentFile, "${source.nameWithoutExtension}-manifest.json")
        runCatching { manifest.writeText(json.toString(2)) }
            .onFailure { notes += "super-manifest 写入失败：${it.message ?: it.javaClass.simpleName}" }
    }

    private fun normalize(file: File, notes: MutableList<String>, onProgress: (Int, String) -> Unit): File {
        if (!file.isFile) return file
        val format = UnpackFormats.detect(file)
        if (format == ImageFormat.SPARSE) {
            onProgress(84, "sparse → raw：${file.name}")
            val temp = File(file.parentFile, "${file.name}.raw")
            val ok = runCatching {
                file.inputStream().use { input ->
                    temp.outputStream().use { output ->
                        UnpackFormats.sparseToRaw(input, output) >= 0
                    }
                }
            }.getOrDefault(false)
            if (ok) {
                if (file.delete()) {
                    if (temp.renameTo(file)) return file
                }
                notes += "${file.name}：sparse 已转 raw（${temp.name}）"
                return temp
            }
            temp.delete()
            notes += "${file.name}：sparse 转换失败，保留原文件"
            return file
        }
        if (format == ImageFormat.QCOW2) {
            val qemuImg = findQemuImg()
            if (qemuImg == null) {
                notes += "${file.name}：qcow2 保留原样（未找到 qemu-img，QEMU 本身支持 qcow2）"
            } else {
                val raw = File(file.parentFile, "${file.nameWithoutExtension}.raw.img")
                val ok = runCatching {
                    ProcessBuilder(qemuImg, "convert", "-O", "raw", file.absolutePath, raw.absolutePath)
                        .redirectErrorStream(true).start().waitFor() == 0
                }.getOrDefault(false)
                if (ok) {
                    file.delete()
                    notes += "${file.name}：已用 qemu-img 转为 raw"
                    return raw
                }
                notes += "${file.name}：qemu-img 转换失败，保留 qcow2"
            }
        }
        return file
    }

    private fun findQemuImg(): String? {
        val candidates = listOf("/system/bin/qemu-img", "/vendor/bin/qemu-img", "/data/local/tmp/qemu-img")
        candidates.firstOrNull { File(it).canExecute() }?.let { return it }
        return runCatching {
            val proc = ProcessBuilder("sh", "-c", "command -v qemu-img").start()
            val value = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            value.ifBlank { null }
        }.getOrNull()
    }

    private fun pickBootDisk(files: List<File>): File? {
        // ISO 优先作为光驱启动；其次才是完整磁盘 / qcow2。
        files.firstOrNull { UnpackFormats.detect(it) == ImageFormat.ISO }?.let { return it }
        files.firstOrNull { UnpackFormats.detect(it) == ImageFormat.QCOW2 }?.let { return it }
        files.firstOrNull {
            UnpackFormats.detect(it) == ImageFormat.RAW && UnpackFormats.isWholeDisk(it)
        }?.let { return it }
        // Android 分区包：boot.img + system/vendor 分区可走 kernel/ramdisk 直启。
        if (AndroidBootPlanner.canAttempt(files)) {
            return files.firstOrNull { BootImage.isBootImage(it) }
        }
        // 只有 system.img/boot.img 而没有配对时，明确失败，不把分区当磁盘挂。
        return null
    }

    private fun isAndroidBootCandidate(file: File, files: List<File>): Boolean =
        BootImage.isBootImage(file) && AndroidBootPlanner.canAttempt(files)

    private fun openTar(file: File): TarArchiveInputStream {
        val buffered = BufferedInputStream(file.inputStream())
        val decompressed: InputStream = when {
            PackageInspector.isGzip(file) -> GzipCompressorInputStream(buffered)
            PackageInspector.isBzip2(file) -> BZip2CompressorInputStream(buffered)
            PackageInspector.isXz(file) -> XZCompressorInputStream(buffered)
            else -> buffered
        }
        return TarArchiveInputStream(decompressed)
    }
}
