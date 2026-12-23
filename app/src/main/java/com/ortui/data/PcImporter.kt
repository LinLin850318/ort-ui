// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.ortui.model.ImageKind
import com.ortui.model.MediaType
import com.ortui.model.RomImportException
import com.ortui.model.SystemImage
import com.ortui.qemu.IsoInspector
import com.ortui.qemu.PcDiskFormat
import com.ortui.qemu.PcDiskPlanner
import com.ortui.qemu.PcGuestKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * 把一个 ISO / 磁盘镜像放进库。
 *
 * 能按真实路径读到原文件时就不复制（10 GB 的 Windows ISO 拷一遍要几分钟、还多占一份
 * 空间），只登记引用；读不到路径（云盘、下载管理器给的 content://）才复制进库目录。
 */
class PcImporter(private val context: Context, private val repo: ImageRepository) {

    suspend fun import(
        uri: Uri,
        displayName: String,
        arch: String = "x86_64",
        memoryMb: Int = 0,
        cpus: Int = 0,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): SystemImage = withContext(Dispatchers.IO) {
        val name = displayName.substringBeforeLast('.').ifBlank { "PC" }
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)

        onProgress(4, "检查 $displayName")
        val direct = directFile(uri)
        val source: File
        val owned: Boolean
        if (direct != null) {
            source = direct
            owned = false
        } else {
            val dir = repo.newDir(name)
            source = File(dir, "media.${ext.ifBlank { "img" }}")
            copy(uri, source) { pct -> onProgress(4 + pct * 70 / 100, "复制到镜像库 $pct%") }
            owned = true
        }

        onProgress(80, "识别介质")
        val sniffed = PcDiskFormat.sniff(source)
        val iso = sniffed == "iso" || ext == "iso"
        val isoInfo = if (iso) runCatching { IsoInspector.inspect(source) }.getOrNull() else null
        val diskFormat = if (iso) "iso" else sniffed ?: PcDiskPlanner.formatForExtension(ext) ?: "raw"
        val media = if (iso) MediaType.ISO else MediaType.DISK

        val kind = when (isoInfo?.guest) {
            PcGuestKind.WINDOWS -> ImageKind.WINDOWS
            PcGuestKind.LINUX -> ImageKind.LINUX
            PcGuestKind.FREEDOS -> ImageKind.DOS
            PcGuestKind.OTHER -> ImageKind.PC
            null -> when {
                ext == "iso" -> ImageKind.PC
                diskFormat == "qcow2" || diskFormat == "raw" -> ImageKind.PC
                else -> ImageKind.PC
            }
        }
        val detectedArch = isoInfo?.arch?.takeIf { it.isNotBlank() }?.let {
            if (it.contains("arm")) "arm64-v8a" else "x86_64"
        } ?: arch

        onProgress(88, "登记")
        val sha256 = if (source.length() <= 512L * 1024 * 1024) sha256(source) else ""
        val image = SystemImage(
            id = java.util.UUID.randomUUID().toString().take(8),
            name = name,
            kind = kind,
            arch = detectedArch,
            format = diskFormat,
            sizeBytes = source.length(),
            sha256 = sha256,
            importedAt = System.currentTimeMillis(),
            dir = if (owned) source.parentFile.absolutePath else source.parentFile?.absolutePath.orEmpty(),
            bootDisk = if (owned) source.name else source.name,
            files = listOf(source.name),
            bootable = true,
            note = buildString {
                isoInfo?.let { append(it.summary()) } ?: append(if (iso) "ISO 介质" else "磁盘介质 · $diskFormat")
                if (!owned) append(" · 引用原文件（不复制）")
                if (iso) append(" · 首次启动会自动建一块 qcow2 目标盘")
            },
            media = media,
            memoryMb = memoryMb,
            cpus = cpus
        )
        if (image.dir.isBlank()) throw RomImportException("无法定位 $displayName 所在目录")
        repo.upsert(image)
        onProgress(100, "已加入镜像库")
        image
    }

    /** 只改显示分辨率与端口转发，不动文件。 */
    fun tuneDisplay(image: SystemImage, resolution: String, forwards: String): SystemImage =
        image.copy(resolution = resolution, forwards = forwards).also { repo.upsert(it) }

    /** 只改这台虚拟机的内存/CPU 分配，不动文件。 */
    fun retune(image: SystemImage, memoryMb: Int, cpus: Int): SystemImage =
        image.copy(memoryMb = memoryMb, cpus = cpus).also { repo.upsert(it) }

    private fun copy(uri: Uri, target: File, onProgress: (Int) -> Unit) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw RomImportException("无法读取所选文件")
        val total = runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst()) c.getLong(idx) else -1L
            } ?: -1L
        }.getOrDefault(-1L)
        input.use { source ->
            FileOutputStream(target).use { out ->
                val buffer = ByteArray(1024 * 1024)
                var copied = 0L
                var last = -1
                while (true) {
                    val read = source.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    copied += read
                    val pct = if (total > 0) ((copied * 100) / total).toInt() else 0
                    if (pct != last) {
                        last = pct
                        onProgress(pct)
                    }
                }
            }
        }
    }

    /**
     * SAF 给出的文件如果有可读的真实路径（scheme=file，或 MediaStore 的 _data 且首尾可读、
     * 大小一致），直接引用它。探测失败只影响速度，不影响功能。
     */
    private fun directFile(uri: Uri): File? {
        val candidate = runCatching {
            when (uri.scheme) {
                "file" -> uri.path?.let(::File)
                else -> context.contentResolver.query(
                    uri, arrayOf(android.provider.MediaStore.MediaColumns.DATA), null, null, null
                )?.use { c ->
                    val idx = c.getColumnIndex(android.provider.MediaStore.MediaColumns.DATA)
                    if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                }?.let(::File)
            }
        }.getOrNull() ?: return null
        val ext = candidate.extension.lowercase(Locale.US)
        if (ext !in setOf("iso", "img", "qcow2", "qcow", "raw", "vmdk", "vhd", "vhdx", "vdi")) return null
        if (!candidate.isFile) return null
        val declared = runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst()) c.getLong(idx) else -1L
            } ?: -1L
        }.getOrDefault(-1L)
        if (declared > 0 && declared != candidate.length()) return null
        val readable = runCatching {
            java.io.RandomAccessFile(candidate, "r").use { raf ->
                raf.seek(0); raf.read()
                raf.seek((raf.length() - 4).coerceAtLeast(0)); raf.read()
            }
            true
        }.getOrDefault(false)
        return if (readable) candidate else null
    }

    private fun sha256(file: File): String = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("")
}
