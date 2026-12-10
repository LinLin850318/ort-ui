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
 * 把卡刷 / 线刷 / OTA 包解成可启动镜像（unpacked/），并做 sparse→raw、格式识别。
 * 不支持的格式（super.img、加密包、依赖旧分区的 payload 操作）会明确记录原因。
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
        onProgress: (Int, String) -> Unit
    ): Result {
        val workDir = File(targetDir, "unpacked").apply { mkdirs() }
        val notes = mutableListOf<String>()
        val lowerName = pkg.displayName.lowercase(Locale.US)

        when {
            lowerName.endsWith(".ozip") -> throw RomImportException(
                "OPPO .ozip 是加密包，无法直接解包。请使用 OPPO 官方工具，或导入已解包的 fastboot/卡刷包。"
            )
            lowerName.endsWith(".ipsw") -> throw RomImportException(
                "iOS 固件 .ipsw 不能在本应用运行：本应用不做 iOS 虚拟化。可用爱思助手（i4Tools）查看/导出固件，但无法启动。"
            )
            PackageInspector.isZip(packageFile) -> unpackZip(pkg, packageFile, workDir, notes, onProgress)
            PackageInspector.isTarLike(packageFile) -> unpackTar(packageFile, workDir, notes, onProgress)
            else -> {
                onProgress(30, "写入单文件镜像")
                val out = File(workDir, "disk.img")
                packageFile.inputStream().use { input -> out.outputStream().use { input.copyTo(it, 1024 * 1024) } }
            }
        }

        onProgress(82, "转换镜像格式")
        val converted = mutableListOf<File>()
        workDir.listFiles()?.sortedBy { it.name }?.forEach { file ->
            coroutineContext.ensureActive()
            if (file.isFile) converted += normalize(file, notes, onProgress)
        }

        // super.img / dynamic partitions：用内置 Kotlin LP 解析器导出 raw 分区，
        // 不再依赖 lpunpack；导出文件仍可被常规 ext4/f2fs/boot 工具继续解包。
        val beforeSuper = converted.toList()
        beforeSuper.forEach { file ->
            if (SuperImageParser.isSuper(file)) {
                coroutineContext.ensureActive()
                onProgress(86, "解析 super.img · ${file.name}")
                val outDir = File(workDir, "${file.nameWithoutExtension}-parts")
                try {
                    val result = SuperImageParser.parse(file, outDir) { pct, message ->
                        onProgress(86 + pct.coerceIn(0, 10), message)
                    }
                    converted += result.partitions.map { it.file }
                    notes += "super.img：LP v${result.logicalBlockSize / 1024}K 逻辑块，已导出 " +
                        result.partitions.size + " 个分区（替代 lpunpack）"
                    notes += result.notes
                } catch (e: SuperImageException) {
                    notes += "super.img：${e.message}；原文件保留，可用其他工具继续处理"
                }
            }
        }

        val images = converted.map { file ->
            val format = UnpackFormats.detect(file)
            UnpackedImage(
                name = file.name,
                path = "unpacked/" + file.relativeTo(workDir).path,
                size = file.length(),
                format = format.label,
                bootable = format.bootable || isAndroidBootCandidate(file, converted),
                note = when (format) {
                    ImageFormat.EXT4, ImageFormat.F2FS -> "文件系统分区镜像，可挂载为数据盘，不能单独作为启动盘"
                    ImageFormat.BOOT -> "Android boot 镜像（内核 + ramdisk），与 system/vendor 分区配对后可实验性直启"
                    ImageFormat.QCOW2 -> "qcow2 完整磁盘镜像"
                    ImageFormat.ISO -> "ISO 光盘镜像"
                    ImageFormat.SPARSE -> "仍是 sparse 格式（转换失败）"
                    ImageFormat.RAW -> if (UnpackFormats.isWholeDisk(file)) "raw 完整磁盘镜像" else "raw 分区镜像，可继续解包"
                    ImageFormat.UNKNOWN -> "未知格式"
                }
            )
        }

        val boot = pickBootDisk(converted)
        if (boot == null) notes += "没有找到可启动镜像：可以尝试导入完整磁盘镜像，或先用官方工具解包。"
        else onProgress(96, "选择可启动镜像 ${boot.name}")

        return Result(images, boot?.let { "unpacked/${it.name}" }.orEmpty(), notes.distinct())
    }

    private suspend fun unpackZip(
        pkg: PackageInspector.InspectedPackage,
        file: File,
        workDir: File,
        notes: MutableList<String>,
        onProgress: (Int, String) -> Unit
    ) {
        ZipFile(file).use { zip ->
            val entries = zip.entries().toList().filterNot { it.isDirectory }
            val lower = entries.map { it.name.lowercase(Locale.US) to it }

            val payload = lower.firstOrNull { it.first.endsWith("payload.bin") }?.second
            if (payload != null) {
                onProgress(12, "解出 payload.bin")
                val payloadFile = File(workDir, "payload.bin")
                zip.getInputStream(payload).use { input ->
                    payloadFile.outputStream().use { input.copyTo(it, 1024 * 1024) }
                }
                val ctx = coroutineContext
                val extractor = PayloadExtractor(payloadFile, workDir)
                try {
                    val extracted = extractor.extract(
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
                    payloadFile.delete()
                }
            }

            // system.new.dat(.br) + transfer.list（也覆盖 vendor/product 等同构分区）
            val transferLists = lower.filter { it.first.endsWith(".transfer.list") }
            transferLists.forEach { (transferName, transferEntry) ->
                val base = transferName.substringBeforeLast(".transfer.list")
                val dat = lower.firstOrNull { (name, _) ->
                    name == "$base.new.dat" || name == "$base.new.dat.br"
                }?.second ?: return@forEach
                onProgress(70, "重建 $base.img")
                val datStream: InputStream = zip.getInputStream(dat).let { raw ->
                    if (dat.name.lowercase().endsWith(".br")) BrotliInputStream(raw) else raw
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
                notes += "super.img 将在解包后由内置 LP 解析器导出 raw 分区（替代 lpunpack）。"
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
        // super.img 由上层统一用 SuperImageParser 拆分，这里不提前拒绝。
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
