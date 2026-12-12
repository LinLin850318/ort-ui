package com.ortui.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.ortui.model.DeviceProfile
import com.ortui.model.ImageKind
import com.ortui.model.PackageType
import com.ortui.model.RomImportException
import com.ortui.model.SystemImage
import com.ortui.qemu.IsoInspector
import com.ortui.qemu.PcDiskFormat
import com.ortui.qemu.PcGuestKind
import com.ortui.qemu.QemuConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.coroutineContext

/**
 * 导入流程：拷贝到临时区 → 体检（包类型 / 厂商 / 内含镜像 / 配置匹配）→ 解包为可启动镜像
 * → 计算 SHA-256 → 登记到系统库。解包失败会给出明确原因并清理半成品。
 */
class RomImporter(
    private val context: Context,
    private val repo: RomRepository
) {

    suspend fun import(
        uri: Uri,
        profiles: List<DeviceProfile> = emptyList(),
        onProgress: (Int, String) -> Unit,
        onPackage: (PackageInspector.InspectedPackage, ProfileMatch?) -> Unit = { _, _ -> }
    ): SystemImage = withContext(Dispatchers.IO) {
        val display = displayName(uri)
        val ext = display.substringAfterLast('.', "").lowercase(Locale.US)
        val name = display.substringBeforeLast('.').ifBlank { "system-image" }
        val id = System.currentTimeMillis().toString(36) + "-" + UUID.randomUUID().toString().take(6)
        val targetDir = File(repo.libraryDir(), id)
        val temp = File(context.cacheDir, "ort-import-$id.${ext.ifBlank { "bin" }}")
        var decrypted: File? = null

        onProgress(2, "读取 $display")
        copyToTemp(uri, temp) { pct -> onProgress(2 + pct * 8 / 100, "复制到临时区 ${pct}%") }

        try {
            coroutineContext.ensureActive()
            val inspector = PackageInspector(context)
            onProgress(11, "体检安装包")
            var working = temp
            var inspectName = display
            var pkg = inspector.inspect(working, inspectName, working.length())
            if (pkg.type == PackageType.OZIP) {
                onProgress(13, "OPPO 加密包，尝试公开 OZIP 解密")
                val decryptedFile = File(temp.parentFile, "ort-import-$id-ozip.dec")
                try {
                    val result = OzipDecryptor.decrypt(temp, decryptedFile)
                    decrypted = decryptedFile
                    working = decryptedFile
                    inspectName = display.substringBeforeLast('.') +
                        if (result.zip) ".zip" else ".img"
                    pkg = inspector.inspect(working, inspectName, working.length())
                    onProgress(
                        14,
                        "OZIP 已解密（${result.format.label}" +
                            (if (result.sha1Verified) "，SHA-1 校验通过" else "") + "）"
                    )
                } catch (e: OzipDecryptor.OzipException) {
                    throw RomImportException("无法解密 OPPO .ozip：${e.message}")
                }
            }
            when {
                pkg.type == PackageType.OZIP -> throw RomImportException(
                    "OPPO 的 .ozip 仍无法解密；请使用 OPPO 官方工具，或导入已解包的 fastboot/卡刷包。"
                )
                pkg.type == PackageType.IPSW -> throw RomImportException(
                    "Apple 固件 .ipsw 不在这里解包：iOS 请到 Apple 页用内置 iDroid 下载安装；iPadOS 请选择已解包的固件目录（System/cryptex/DeviceTree）安装；设备树只带 iPhone14,7 与 iPad17,1，Mac 固件不再支持。"
                )
            }
            val match = inspector.match(pkg, profiles)
            onPackage(pkg, match)

            if (pkg.estimatedUnpacked > 0) {
                val need = pkg.estimatedUnpacked + 256L * 1024 * 1024
                val free = repo.libraryDir().usableSpace
                if (need > free) throw RomImportException(
                    "空间不足：预计需要 ${com.ortui.model.human(need)}，当前可用 ${com.ortui.model.human(free)}"
                )
            }

            onProgress(14, "开始解包 ${pkg.type.label}")
            val result = RomUnpacker(context).unpack(pkg, working, targetDir) { pct, message ->
                onProgress(14 + pct * 72 / 100, message)
            }
            // A pure Google GSI has only system.img and no boot.img. It is still a real
            // image and must appear in the library, with its missing launch condition shown
            // on BootActivity; it must not be deleted as a failed import.
            val bootFile = result.bootDisk.takeIf { it.isNotBlank() }?.let { File(targetDir, it) }
                ?: result.images.firstOrNull()?.path?.let { File(targetDir, it) }
            if (bootFile == null || !bootFile.isFile) {
                targetDir.deleteRecursively()
                throw RomImportException(
                    "解包完成但没有可登记的分区镜像。" + result.notes.joinToString("；").ifBlank {
                        "请确认包内包含 boot.img + system/vendor 分区、完整磁盘镜像或 ISO。"
                    }
                )
            }
            onProgress(88, "计算 SHA-256")
            val sha = sha256(bootFile) { pct -> onProgress(88 + pct * 8 / 100, "校验 SHA-256 $pct%") }

            val files = targetDir.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(targetDir).path }.toList()
            val totalSize = targetDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            // 读镜像内部：build.prop 决定它是 Android 还是 OHOS，也决定 vendor 里有没有 HDF。
            val inside = ImageContents.inspect(
                system = result.images.firstOrNull { it.name.startsWith("system", true) }
                    ?.let { File(targetDir, it.path) },
                vendor = result.images.firstOrNull { it.name.startsWith("vendor", true) }
                    ?.let { File(targetDir, it.path) }
            )
            val kind = kindFor(pkg, result, bootFile, inside)
            val matchLine = match?.summary ?: "未匹配到机型"
            val note = buildString {
                append(pkg.type.label)
                append(" · 启动镜像 ").append(result.bootDisk.ifBlank { "缺失 boot.img（可在启动条件页提取）" })
                append("\n").append(matchLine)
                if (result.notes.isNotEmpty()) append("\n").append(result.notes.joinToString("；"))
                if (inside.note.isNotBlank()) append("\n").append(inside.note)
                if (kind == ImageKind.WINDOWS) append("\n").append(QemuConfig.WINDOWS_EXPERIMENTAL_NOTE)
            }

            val image = SystemImage(
                id = id,
                name = name,
                kind = kind,
                arch = archFor(pkg, bootFile),
                format = ext.ifBlank { "bin" },
                sizeBytes = totalSize,
                sha256 = sha,
                importedAt = System.currentTimeMillis(),
                dir = targetDir.absolutePath,
                bootDisk = result.bootDisk,
                files = files,
                bootable = result.bootDisk.isNotBlank(),
                note = note,
                packageType = pkg.type.name,
                matchedDevice = match?.profile?.title.orEmpty(),
                verifySummary = matchLine,
                unpacked = true
            )
            onProgress(100, "完成 · ${com.ortui.model.human(totalSize)} · ${pkg.type.label}")
            repo.upsert(image)
            image
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) {
                targetDir.deleteRecursively()
                throw e
            }
            if (targetDir.exists() && targetDir.listFiles().isNullOrEmpty()) targetDir.delete()
            throw e
        } finally {
            temp.delete()
            decrypted?.delete()
        }
    }

    private fun kindFor(
        pkg: PackageInspector.InspectedPackage,
        result: RomUnpacker.Result,
        bootFile: File,
        inside: ImageContents.Facts
    ): ImageKind {
        val iso = runCatching { IsoInspector.inspect(bootFile) }.getOrNull()
        if (iso?.guest == PcGuestKind.WINDOWS) return ImageKind.WINDOWS
        if (iso != null) return ImageKind.PC
        val facts = pkg.facts()
        val os = facts["os"].orEmpty()
        val names = result.images.map { it.name.lowercase(Locale.US) }
        val hasSystem = names.any { it == "system.img" || it.startsWith("system_") || it == "system.raw.img" }
        val hasVendor = names.any { it == "vendor.img" || it.startsWith("vendor_") }
        val hasBoot = names.any { it == "boot.img" || it == "init_boot.img" }
        // OpenHarmony must prove itself with files only OpenHarmony ships. Matching "ohos"
        // against file names labelled every self-built image whose file happened to contain
        // those letters as OpenHarmony — and the platform check then refused to boot it.
        val allNames = pkg.entries.map { it.name } + result.images.map { it.name }
        val ohosMarkers = listOf("ohos.build", "libohos", "ohos.para", "ohos.boot", "system/ohos", "/ohos/")
        val ohosFiles = allNames.any { name -> ohosMarkers.any { name.contains(it, true) } }
        val ohosProps = pkg.properties.keys.any { it.startsWith("ro.ohos") || it.startsWith("ro.openharmony") }
        // 镜像内部才是判据：system.img 的 build.prop 里有 ro.ohos.* 就是 OHOS。
        val ohos = ohosFiles || ohosProps || inside.ohos
        return when {
            ohos -> ImageKind.OPENHARMONY
            pkg.displayName.lowercase().endsWith(".apk") -> ImageKind.UNKNOWN
            pkg.type == PackageType.VENDOR_ROM -> ImageKind.VENDOR
            hasSystem && !hasVendor && (pkg.displayName.contains("gsi", true) || hasBoot || pkg.type == PackageType.RAW_IMAGE) -> ImageKind.ANDROID_GSI
            result.images.any { it.format == "ext4" || it.format == "f2fs" || it.format == "Android boot" } -> ImageKind.ANDROID
            else -> ImageKind.ANDROID
        }
    }

    private fun archFor(
        pkg: PackageInspector.InspectedPackage,
        bootFile: File
    ): String {
        // The ISO knows its own architecture (/EFI/BOOT/bootaa64.efi); trust it before names.
        val iso = runCatching { IsoInspector.inspect(bootFile) }.getOrNull()
        if (!iso?.arch.isNullOrEmpty()) return iso.arch
        val pcFormat = PcDiskFormat.sniff(bootFile)
        val pc = pcFormat == "iso" || pcFormat == "vpc" || pcFormat == "vhdx" ||
            pcFormat == "vmdk" || pcFormat == "vdi"
        val hay = (pkg.entries.map { it.name } + pkg.displayName).joinToString(" ").lowercase(Locale.US)
        // Windows on ARM and the arm64 Linux builds are real: they run natively on an arm64
        // phone instead of under TCG. Everything PC that does not say arm64 is x86_64.
        val arm64 = hay.contains("arm64") || hay.contains("aarch64") ||
            hay.contains("windows on arm") || hay.contains("woa")
        return when {
            arm64 -> if (pc) "arm64" else "arm64-v8a"
            pc -> "x86_64"
            hay.contains("x86_64") || hay.contains("amd64") -> "x86_64"
            hay.contains("armeabi") || hay.contains("armv7") || hay.contains("arm32") -> "arm"
            else -> "arm64-v8a"
        }
    }

    fun displayName(uri: Uri): String {
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "image.zip"
        return runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else fallback
            } ?: fallback
        }.getOrDefault(fallback)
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
