package com.ortui.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.ortui.model.ImageKind
import com.ortui.model.RomImportException
import com.ortui.model.SystemImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile

/**
 * 把用户选中的 zip / img 变成系统库里的记录。
 *
 * 流程：拷贝到缓存 -> 扫描条目 -> 识别系统类型 / 架构 -> 校验空间 -> 解压（防 Zip Slip）
 * -> 计算 SHA-256 -> 登记。iOS / HarmonyOS 等无法运行的镜像会被识别并拒绝，不做无意义的解压。
 */
class RomImporter(
    private val context: Context,
    private val repo: RomRepository
) {

    private data class Detection(
        val kind: ImageKind,
        val arch: String,
        val bootDisk: String?,
        val bootable: Boolean,
        val note: String,
        val reason: String
    )

    fun displayName(uri: Uri): String {
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "image.zip"
        return runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else fallback
            } ?: fallback
        }.getOrDefault(fallback)
    }

    suspend fun import(uri: Uri, onProgress: (Int, String) -> Unit): SystemImage =
        withContext(Dispatchers.IO) {
            val display = displayName(uri)
            val name = display.substringBeforeLast('.').ifBlank { "system-image" }
            val ext = display.substringAfterLast('.', "").lowercase(Locale.US)
            val id = System.currentTimeMillis().toString(36) + "-" + UUID.randomUUID().toString().take(6)
            val targetDir = File(repo.libraryDir(), id)
            val temp = File(context.cacheDir, "ort-import-$id.${ext.ifBlank { "bin" }}")

            onProgress(2, "读取 $display")
            copyToTemp(uri, temp) { pct ->
                onProgress(2 + pct * 8 / 100, "复制到临时区 ${pct}%")
            }

            try {
                when (ext) {
                    "zip" -> importZip(temp, display, name, id, targetDir, onProgress)
                    "img", "qcow2", "iso", "raw", "vmdk", "vhd" -> importRaw(
                        temp, display, name, ext, id, targetDir, onProgress
                    )
                    else -> {
                        onProgress(20, "未知扩展名 .$ext，按压缩包尝试解析")
                        importZip(temp, display, name, id, targetDir, onProgress)
                    }
                }
            } finally {
                temp.delete()
            }
        }

    private fun importZip(
        zipFile: File,
        display: String,
        name: String,
        id: String,
        targetDir: File,
        onProgress: (Int, String) -> Unit
    ): SystemImage {
        val zip = try {
            ZipFile(zipFile)
        } catch (e: Exception) {
            throw RomImportException("不是有效的 ZIP 压缩包，或文件已损坏")
        }

        zip.use { zf ->
            val entries = zf.entries().toList()
                .filterNot { it.isDirectory }
                .filterNot { it.name.startsWith("__MACOSX/") }
            if (entries.isEmpty()) throw RomImportException("压缩包是空的")

            val names = entries.map { it.name }
            onProgress(14, "扫描 ${names.size} 个条目")
            val detection = detect(names, display)

            onProgress(20, "识别为 ${detection.kind.label} · ${detection.arch}")
            if (!detection.kind.runnable) {
                throw RomImportException(detection.reason)
            }

            val uncompressed = entries.sumOf { if (it.size > 0) it.size else 0L }
            val need = uncompressed + uncompressed / 8 + 128L * 1024 * 1024
            val free = repo.libraryDir().usableSpace
            if (uncompressed > 0 && need > free) {
                throw RomImportException(
                    "空间不足：解压需要约 ${human(need)}，当前可用 ${human(free)}"
                )
            }

            val staging = File(repo.libraryDir(), "$id.tmp")
            staging.mkdirs()
            var written = 0L
            var index = 0
            entries.forEach { entry ->
                val out = safeChild(staging, entry.name)
                out.parentFile?.mkdirs()
                zf.getInputStream(entry).use { input ->
                    FileOutputStream(out).use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                }
                written += out.length()
                index++
                val pct = 20 + (index * 62 / entries.size)
                onProgress(pct, "解压 ${index}/${entries.size} · ${human(written)}")
            }

            val bootRel = detection.bootDisk
            val bootFile = bootRel?.let { File(staging, it) }?.takeIf { it.exists() }
                ?: staging.walkTopDown().filter { it.isFile }.maxByOrNull { it.length() }
            val sha = bootFile?.let { sha256(it) { pct -> onProgress(82 + pct * 12 / 100, "校验 SHA-256 $pct%") } }
                ?: ""

            if (targetDir.exists()) targetDir.deleteRecursively()
            staging.renameTo(targetDir)

            val files = targetDir.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(targetDir).path }.toList()

            val image = SystemImage(
                id = id,
                name = name,
                kind = detection.kind,
                arch = detection.arch,
                format = "zip",
                sizeBytes = written,
                sha256 = sha,
                importedAt = System.currentTimeMillis(),
                dir = targetDir.absolutePath,
                bootDisk = bootFile?.relativeTo(staging)?.path ?: bootFile?.name ?: "",
                files = files,
                bootable = detection.bootable,
                note = detection.note
            )
            onProgress(100, "完成 · ${human(written)} · ${detection.kind.label}")
            repo.upsert(image)
            return image
        }
    }

    private fun importRaw(
        file: File,
        display: String,
        name: String,
        ext: String,
        id: String,
        targetDir: File,
        onProgress: (Int, String) -> Unit
    ): SystemImage {
        val size = file.length()
        val free = repo.libraryDir().usableSpace
        if (size + 128L * 1024 * 1024 > free) {
            throw RomImportException("空间不足：需要 ${human(size)}，当前可用 ${human(free)}")
        }
        targetDir.mkdirs()
        val out = File(targetDir, "disk.${if (ext == "img") "img" else ext}")
        onProgress(30, "写入磁盘镜像 ${human(size)}")
        file.inputStream().use { input -> FileOutputStream(out).use { it -> input.copyTo(it, 256 * 1024) } }
        val sha = sha256(out) { pct -> onProgress(50 + pct * 40 / 100, "校验 SHA-256 $pct%") }

        val lower = out.name.lowercase(Locale.US)
        val kind = if (ext == "iso") ImageKind.LINUX else ImageKind.ANDROID
        val image = SystemImage(
            id = id,
            name = name,
            kind = kind,
            arch = guessArchFromName(lower),
            format = ext,
            sizeBytes = size,
            sha256 = sha,
            importedAt = System.currentTimeMillis(),
            dir = targetDir.absolutePath,
            bootDisk = out.name,
            files = listOf(out.name),
            bootable = ext == "qcow2" || ext == "raw" || ext == "vmdk" || ext == "img" || ext == "vhd",
            note = "单文件磁盘镜像，直接挂载为 QEMU 磁盘。"
        )
        onProgress(100, "完成 · ${human(size)}")
        repo.upsert(image)
        return image
    }

    private fun detect(names: List<String>, display: String): Detection {
        val lower = names.map { it.lowercase(Locale.US) }
        val haystack = (lower + display.lowercase(Locale.US)).joinToString("\n")

        fun has(vararg needles: String) = needles.any { n -> lower.any { it.contains(n) } }

        val arch = when {
            has("x86_64", "amd64", "x86-64") -> "x86_64"
            has("armeabi", "armv7", "arm32") -> "arm"
            else -> "arm64-v8a"
        }

        val discImage = names.firstOrNull { n ->
            val l = n.lowercase(Locale.US)
            l.endsWith(".qcow2") || l.endsWith(".vmdk") || l.endsWith(".vdi") ||
                l.endsWith("disk.img") || l.endsWith("rootfs.img") || l.endsWith("rootfs.ext4")
        }

        val systemPart = names.firstOrNull { n ->
            val l = n.lowercase(Locale.US)
            l.endsWith("system.img") || l.endsWith("super.img") || l.endsWith("system.sfs")
        }
        val bootPart = names.firstOrNull { it.lowercase(Locale.US).endsWith("boot.img") }

        return when {
            has(".ipsw", "kernelcache") -> Detection(
                ImageKind.IOS, arch, discImage ?: names.firstOrNull { n ->
                    val l = n.lowercase(Locale.US); l.endsWith(".dmg") || l.endsWith(".img") || l.endsWith(".qcow2") || l.endsWith(".raw")
                }, true,
                "iOS 相关镜像（需用户自备可虚拟化磁盘镜像）",
                "识别到 iOS 相关文件。若你导入的是可用于虚拟化的磁盘镜像（如 .qcow2/.img），本应用将尝试通过 QEMU 启动；官方 IPSW 通常不可直接作为通用虚拟机磁盘使用。"
            )

            has(".hap", "harmony", "ohos", "hmos") -> Detection(
                ImageKind.HARMONY, arch, discImage ?: systemPart ?: bootPart, discImage != null || systemPart != null,
                "HarmonyOS/Harmony 相关镜像（以导入的磁盘/分区文件为准）",
                "识别到 HarmonyOS 相关标记。若包内包含可启动磁盘镜像或可挂载分区，将尝试以 QEMU 方式加载；具体能否启动取决于镜像格式与内核。"
            )

            has("miui", "hyperos", "coloros", "originos", "flyme", "oneui", "oxygenos", "emui") -> Detection(
                ImageKind.VENDOR, arch, discImage ?: systemPart ?: bootPart, discImage != null || bootPart != null || systemPart != null,
                "厂商定制 ROM 包（虚拟机方案：按镜像/分区尝试启动）",
                "识别为厂商定制 ROM 相关文件。若包含可用磁盘镜像（.img/.qcow2）或 boot/system 等分区文件，本应用会尝试通过 QEMU 以虚拟机方式加载；刷机包的专有格式可能无法直接引导。"
            )

            has("payload.bin") || (has("system.new.dat", "system.new.dat.br") && bootPart != null) -> Detection(
                ImageKind.ANDROID_OTA, arch, discImage ?: bootPart ?: systemPart, discImage != null || (bootPart != null && systemPart != null),
                "Android OTA 包（需先转换为可引导镜像）",
                "识别为 OTA 更新包。建议先用第三方工具解包转换为可引导的 .img/.qcow2，再导入本应用以虚拟机方式运行。"
            )

            has("vmlinuz", "bzimage", "initrd", "initramfs") -> Detection(
                ImageKind.LINUX, arch, bootPart ?: systemPart ?: discImage, true,
                "Linux 内核 + 根文件系统",
                "可尝试作为 QEMU 内核与 initrd 启动（若提供）。"
            )

            discImage != null -> Detection(
                if (haystack.contains("gsi")) ImageKind.ANDROID_GSI else ImageKind.ANDROID,
                arch, discImage, true,
                "完整磁盘镜像（虚拟机）",
                "含磁盘镜像文件，将通过 QEMU 挂载启动。"
            )

            bootPart != null && systemPart != null -> Detection(
                ImageKind.ANDROID, arch, bootPart, true,
                "boot + system（尝试虚拟机引导）",
                "检测到 boot.img/system.img，将尝试生成 QEMU 启动参数（需要内核/镜像兼容）。"
            )

            systemPart != null -> Detection(
                if (haystack.contains("gsi")) ImageKind.ANDROID_GSI else ImageKind.ANDROID,
                arch, systemPart, false,
                "仅 system 分区",
                "只有 system 分区，缺少可引导内核/分区表。建议导入完整磁盘镜像（.img/.qcow2）或包含 boot.img 的包以便虚拟机启动。"
            )

            else -> Detection(
                ImageKind.UNKNOWN, arch, null, false,
                "未识别的镜像",
                "压缩包里没有找到可引导的镜像（system.img / boot.img / *.qcow2）。" +
                    "请确认这是一个系统镜像包，而不是普通文件压缩包。"
            )
        }
    }

    private fun guessArchFromName(name: String): String = when {
        name.contains("x86_64") || name.contains("amd64") -> "x86_64"
        name.contains("arm64") || name.contains("aarch64") -> "arm64-v8a"
        else -> "arm64-v8a"
    }

    private fun copyToTemp(uri: Uri, target: File, onProgress: (Int) -> Unit) {
        val input: InputStream = context.contentResolver.openInputStream(uri)
            ?: throw RomImportException("无法读取所选文件")
        val total = runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst()) c.getLong(idx) else -1L
            } ?: -1L
        }.getOrDefault(-1L)

        input.use { source ->
            FileOutputStream(target).use { out ->
                val buffer = ByteArray(256 * 1024)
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

    private fun safeChild(root: File, entryName: String): File {
        val clean = entryName.replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString(File.separator)
        val file = File(root, clean)
        val rootPath = root.canonicalPath + File.separator
        if (!file.canonicalPath.startsWith(rootPath)) {
            throw RomImportException("压缩包包含非法路径：$entryName")
        }
        return file
    }

    private fun sha256(file: File, onProgress: (Int) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val total = file.length().coerceAtLeast(1)
        var done = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            var last = -1
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
                done += read
                val pct = ((done * 100) / total).toInt()
                if (pct != last) {
                    last = pct
                    onProgress(pct)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

internal fun human(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.size - 1) {
        value /= 1024
        unit++
    }
    return if (value >= 100 || unit == 0) "%.0f %s".format(value, units[unit])
    else "%.1f %s".format(value, units[unit])
}
