// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import com.ortui.model.DeviceProfile
import com.ortui.model.PackageType
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipFile

/**
 * 安装包体检：包类型、厂商、内含镜像、build.prop / metadata / updater-script / flash-all 信息，
 * 并用 [ProfileMatcher] 与机型配置比对。
 */
class PackageInspector(private val context: Context) {

    data class EntryInfo(val name: String, val size: Long)

    data class InspectedPackage(
        val displayName: String,
        val sizeBytes: Long,
        val type: PackageType,
        val vendorGuess: String,
        val entries: List<EntryInfo>,
        val images: List<EntryInfo>,
        val bootableCandidates: List<String>,
        val estimatedUnpacked: Long,
        val properties: Map<String, String>,
        val fingerprints: List<String>,
        val asserts: List<String>,
        val flashInfo: String,
        val notes: List<String>,
        /**
         * 卡刷包 payload.bin 里真实的分区（名字 + 逻辑大小）。空表示包内没有 payload，
         * 或者 manifest 读不出来——那时向导只能退回「整包全解」。
         */
        val payloadParts: List<PayloadExtractor.PartitionInfo> = emptyList()
    ) {
        val fileNames: List<String>
            get() = (entries.map { it.name } + displayName).distinct()

        fun facts(): Map<String, String> {
            val manufacturer = listOfNotNull(
                properties["ro.product.vendor.manufacturer"],
                properties["ro.product.manufacturer"],
                properties["ro.product.brand"]
            ).firstOrNull { it.isNotBlank() }
                ?: vendorGuess.takeIf { it.isNotBlank() }
                ?: inferVendor(displayName)
            val brand = listOfNotNull(
                properties["ro.product.vendor.brand"],
                properties["ro.product.brand"],
                properties["ro.product.vendor.manufacturer"]
            ).firstOrNull { it.isNotBlank() }.orEmpty()
            val model = listOfNotNull(
                properties["ro.product.vendor.model"],
                properties["ro.product.model"],
                properties["ro.product.vendor.device"]
            ).firstOrNull { it.isNotBlank() }
                ?: inferModel(displayName)
            val codename = listOfNotNull(
                properties["ro.product.vendor.device"],
                properties["ro.product.device"],
                properties["ro.build.product"]
            ).firstOrNull { it.isNotBlank() }
                ?: inferModel(displayName).lowercase(Locale.US).replace(" ", "")
            val api = listOfNotNull(
                properties["ro.build.version.sdk"],
                properties["ro.system.build.version.sdk"],
                properties["ro.vendor.build.version.sdk"]
            ).firstOrNull { it.isNotBlank() }.orEmpty()
            val soc = listOfNotNull(
                properties["ro.soc.model"],
                properties["ro.board.platform"],
                properties["ro.hardware"],
                properties["ro.product.board"]
            ).firstOrNull { it.isNotBlank() }.orEmpty()
            val os = detectOs()
            val osVersion = detectOsVersion()
            return mapOf(
                "vendor" to aliases(manufacturer),
                "brand" to aliases(brand),
                "model" to model,
                "codename" to codename,
                "os" to os,
                "os_version" to osVersion,
                "android_api" to api,
                "soc" to soc,
                "fingerprint" to fingerprints.joinToString("\n")
            ).filterValues { it.isNotBlank() }
        }

        /** A vendor from the package name when a full dump has no readable build.prop. */
        private fun inferVendor(text: String): String {
            val hay = text.lowercase(Locale.US)
            return when {
                hay.contains("realme") || hay.contains("rmx") -> "realme"
                hay.contains("iqoo") -> "vivo"
                hay.contains("vivo") || hay.contains("pd2") -> "vivo"
                hay.contains("oneplus") || hay.contains("pjz") -> "oneplus"
                hay.contains("oppo") || hay.contains("cph") || hay.contains("pjd") -> "oppo"
                hay.contains("honor") -> "honor"
                hay.contains("huawei") -> "huawei"
                hay.contains("redmi") || hay.contains("poco") || hay.contains("xiaomi") || hay.contains("miui") -> "xiaomi"
                hay.contains("sm-") || hay.contains("samsung") || hay.contains("galaxy") -> "samsung"
                hay.contains("pixel") || hay.contains("google") -> "google"
                hay.contains("sony") -> "sony"
                hay.contains("meizu") -> "meizu"
                hay.contains("nubia") || hay.contains("redmagic") -> "nubia"
                hay.contains("zte") -> "zte"
                else -> ""
            }
        }

        /** A model from the package name (GT8 Pro, Find X7, X100 Pro, Magic6, SM-S9210...). */
        private fun inferModel(text: String): String {
            val candidate = text.substringBeforeLast('.').replace('_', ' ')
            val pattern = Regex(
                "(GT\\s?8\\s?Pro|GT\\s?8|Find\\s?X\\d+\\s?(?:Pro|Ultra|Satellite)?|" +
                    "X\\d{3}\\s?(?:Pro|Ultra|Plus|s)?|iQOO\\s?\\d+\\s?(?:Pro|Neo|Turbo)?|" +
                    "Magic\\s?\\d+\\s?(?:Pro|Ultimate|V\\d)?|Redmi\\s?[A-Za-z]*\\d+\\s?(?:Pro|Ultra)?|" +
                    "SM-[A-Z0-9]+|Pixel\\s?\\d+\\s?(?:Pro|XL|a)?)",
                setOf(RegexOption.IGNORE_CASE)
            )
            return pattern.find(candidate)?.value?.replace('_', ' ')?.trim().orEmpty()
        }

        /**
         * The OS, decided by what the package says about itself — not by what the file is called.
         *
         * A name is a label a user typed. Matching "ohos" or "harmony" against names meant every
         * self-built image with those letters in its filename was declared OpenHarmony, and then
         * refused at boot by the platform check. Only build props count now.
         */
        fun detectOs(): String {
            val hay = properties.entries.joinToString(" ") { it.key + "=" + it.value }.lowercase(Locale.US)
            val ohosKey = properties.keys.any { it.startsWith("ro.ohos") || it.startsWith("ro.openharmony") }
            return when {
                ohosKey || hay.contains("openharmony") -> "OpenHarmony"
                hay.contains("hyperos") || hay.contains("miui") -> "HyperOS"
                hay.contains("coloros") || hay.contains("heytap") -> "ColorOS"
                hay.contains("realmeui") -> "realme UI"
                hay.contains("originos") || hay.contains("funtouch") -> "OriginOS"
                hay.contains("magicos") -> "MagicOS"
                hay.contains("flyme") -> "Flyme"
                hay.contains("oneui") || hay.contains("one ui") -> "One UI"
                hay.contains("lineage") -> "LineageOS"
                hay.contains("pixelos") -> "PixelOS"
                hay.contains("crdroid") -> "crDroid"
                hay.contains("evolutionx") -> "EvolutionX"
                hay.contains("aosp") -> "AOSP"
                else -> properties["ro.build.display.id"].orEmpty()
            }
        }

        fun detectOsVersion(): String {
            val keys = listOf(
                "ro.mi.os.version.name", "ro.mi.os.version.incremental", "ro.build.version.opporom",
                "ro.oppo.version", "ro.build.version.realmeui", "ro.build.version.ohos",
                "ro.ohos.version", "ro.openharmony.version", "ro.build.version.harmony"
            )
            return keys.firstNotNullOfOrNull { properties[it]?.takeIf { v -> v.isNotBlank() } }.orEmpty()
        }

        private fun aliases(value: String): String {
            if (value.isBlank()) return value
            val extra = when {
                value.contains("xiaomi", true) -> listOf("小米")
                value.contains("redmi", true) -> listOf("红米")
                value.contains("oppo", true) -> listOf("欧珀")
                value.contains("oneplus", true) -> listOf("一加")
                value.contains("realme", true) -> listOf("真我")
                value.contains("openharmony", true) -> listOf("开源鸿蒙")
                else -> emptyList()
            }
            return (listOf(value) + extra).distinct().joinToString("\n")
        }
    }

    fun inspect(file: File, displayName: String, sizeBytes: Long = file.length()): InspectedPackage {
        val lower = displayName.lowercase(Locale.US)
        return when {
            lower.endsWith(".ozip") -> inspectOzip(file, displayName, sizeBytes)
            lower.endsWith(".ipsw") -> simple(file, displayName, sizeBytes, PackageType.IPSW,
                listOf("iOS 固件 .ipsw：本应用内置 iDroid，iOS 固件由 iDroid 向导从 Apple 服务器下载；导入的 .ipsw 只做识别。"))
            isZip(file) -> inspectZip(file, displayName, sizeBytes)
            isTarLike(file) -> inspectTar(file, displayName, sizeBytes)
            else -> inspectRaw(file, displayName, sizeBytes)
        }
    }

    fun match(pkg: InspectedPackage, profiles: List<DeviceProfile>) =
        ProfileMatcher.match(profiles, pkg.facts(), pkg.fileNames)

    private fun simple(file: File, name: String, size: Long, type: PackageType, notes: List<String>) =
        InspectedPackage(name, size, type, inferVendorStatic(name), emptyList(), emptyList(), emptyList(), 0L,
            emptyMap(), emptyList(), emptyList(), "", notes)

    private fun inspectOzip(file: File, displayName: String, size: Long): InspectedPackage {
        val notes = mutableListOf<String>()
        when {
            OzipDecryptor.isOzip(file) -> {
                runCatching { OzipDecryptor.readHeader(file) }.fold(
                    onSuccess = { header ->
                        notes += "OPPO .ozip 加密包：导入时将用内置密钥解密" +
                            "（声明明文 ${com.ortui.model.human(header.decryptedSize)}" +
                            (if (header.sha1 != null) "，含 SHA-1 校验" else "") +
                            "），再按 zip / 镜像继续解包。"
                    },
                    onFailure = { error -> notes += "OPPO .ozip 加密包：${error.message}" }
                )
            }
            isZip(file) -> notes += "外层为 zip 的 OPPO .ozip（逐文件加密的打包方式）：" +
                "当前只支持 OPPOENCRYPT! 单文件格式，导入会明确报错而不是假装成功。"
            else -> notes += "无法识别的 .ozip 头：期望 OPPOENCRYPT!。"
        }
        return simple(file, displayName, size, PackageType.OZIP, notes)
    }

    private fun inferVendorStatic(text: String): String {
        val hay = text.lowercase(Locale.US)
        return when {
            hay.contains("realme") || hay.contains("rmx") -> "realme"
            hay.contains("iqoo") -> "vivo"
            hay.contains("vivo") || hay.contains("pd2") -> "vivo"
            hay.contains("oneplus") || hay.contains("pjz") -> "oneplus"
            hay.contains("oppo") || hay.contains("cph") || hay.contains("pjd") -> "oppo"
            hay.contains("honor") -> "honor"
            hay.contains("huawei") -> "huawei"
            hay.contains("redmi") || hay.contains("poco") || hay.contains("xiaomi") -> "xiaomi"
            hay.contains("sm-") || hay.contains("samsung") -> "samsung"
            else -> ""
        }
    }

    private fun inspectRaw(file: File, displayName: String, size: Long): InspectedPackage {
        val format = UnpackFormats.detect(file)
        // The header, not the extension: sparse, ext4 with a volume label, super, boot.
        val probe = ImageProbe.of(file)
        val images = listOf(EntryInfo(displayName, size))
        val bootable = if (format.mountable || format.bootable || probe.android) listOf(displayName) else emptyList()
        val note = buildString {
            append("单文件镜像：")
            append(if (probe.label.isNotEmpty()) probe.label else format.label)
            if (probe.note.isNotEmpty()) append(" · ").append(probe.note)
            if (format == ImageFormat.RAW && probe.fs.isEmpty()) {
                append("；未检出文件系统头，按原始数据镜像处理")
            }
        }
        return InspectedPackage(
            displayName, size, PackageType.RAW_IMAGE, "",
            entries = images, images = images, bootableCandidates = bootable,
            estimatedUnpacked = size, properties = emptyMap(), fingerprints = emptyList(),
            asserts = emptyList(), flashInfo = "",
            notes = listOf(note)
        )
    }

    private fun inspectZip(file: File, displayName: String, size: Long): InspectedPackage {
        ZipOpen.open(file).use { zip ->
            val entries = zip.entries().toList().filterNot { it.isDirectory }
                .map { EntryInfo(it.name, it.size.coerceAtLeast(0)) }
            val names = entries.map { it.name }
            val lowerNames = names.map { it.lowercase(Locale.US) }
            val properties = linkedMapOf<String, String>()
            val fingerprints = linkedSetOf<String>()
            val asserts = linkedSetOf<String>()
            var flashInfo = ""
            val notes = mutableListOf<String>()

            entries.forEach { entry ->
                val name = entry.name.lowercase(Locale.US)
                if (!isInteresting(name)) return@forEach
                val text = readText(zip, entry.name) ?: return@forEach
                when {
                    name.endsWith("build.prop") -> parseProperties(text).forEach { (k, v) -> properties[k] = v }
                    name.endsWith("meta-inf/com/android/metadata") || name == "meta-inf/com/android/metadata" -> {
                        text.lineSequence().forEach { line ->
                            val key = line.substringBefore('=', "").trim()
                            val value = line.substringAfter('=', "").trim()
                            if (key == "pre-build" || key == "post-build") {
                                if (value.isNotBlank()) fingerprints += value
                            } else if (key.isNotBlank() && value.isNotBlank()) properties[key] = value
                        }
                    }
                    name.endsWith("updater-script") -> {
                        asserts += parseAsserts(text)
                        if (text.contains("abort(")) {
                            text.lineSequence().filter { it.contains("abort(") }.take(3).forEach { notes += it.trim().take(160) }
                        }
                    }
                    name.endsWith("payload_properties.txt") -> {
                        parseProperties(text).forEach { (k, v) -> if (k.startsWith("post-build") || k == "FILE_SIZE") properties["payload.$k"] = v }
                    }
                    name.endsWith("flash-all.sh") || name.endsWith("flash-all.bat") -> flashInfo = text.take(2000)
                }
            }

            val images = entries.filter { isImageEntry(it.name) }
            // payload.bin 在 zip 里是一份压缩流，它的体积不代表解出来的体积；manifest 里
            // 每个分区的 size 才是真实占用，向导的「预计解出」应该按那个算。
            val payloadEntry = entries.firstOrNull { it.name.lowercase(Locale.US).endsWith("payload.bin") }
            val payloadParts = payloadEntry?.let { entry ->
                runCatching {
                    zip.getInputStream(zip.getEntry(entry.name)).use { PayloadExtractor.peekPartitions(it) }
                }.getOrElse { e ->
                    notes += "payload 分区清单读不出来：${e.message ?: e.javaClass.simpleName}（将按整包解）"
                    emptyList()
                }
            } ?: emptyList()
            val payloadBytes = payloadParts.sumOf { it.size }
            val estimated = if (payloadBytes > 0) payloadBytes
            else images.sumOf { it.size }.takeIf { it > 0 } ?: entries.sumOf { it.size }
            val bootable = images.map { it.name }.filter { name ->
                val base = name.substringAfterLast('/').lowercase(Locale.US)
                base in BOOTABLE_NAMES || base.startsWith("system") || base.startsWith("boot")
            }
            val type = classifyZip(displayName, lowerNames)
            when (type) {
                PackageType.RECOVERY_ZIP -> notes += recoveryNote(lowerNames)
                PackageType.FASTBOOT_PACKAGE -> notes += "线刷包：包含分区镜像，可解包后选取可启动镜像。"
                else -> Unit
            }
            if (lowerNames.any { it.endsWith("super.img") }) {
                notes += "包含 super.img（动态分区超级镜像）：导入时会解析 LP metadata 并拆分为逻辑分区。"
            }
            val vendor = guessVendor(properties, names, displayName)
            // 卡刷包的分区清单在 payload.bin 的 manifest 里。只读开头几 MB，不复制整包，
            // 这样「1 选包 → 2 分区」这一步对 OPPO / 小米 / Pixel 的 payload 包也真的能勾选，
            // 而不是只显示一行「全部系统分区」。
            if (payloadParts.isNotEmpty()) {
                notes += "payload 内含 ${payloadParts.size} 个分区：" +
                    payloadParts.joinToString("、") { it.name }.take(180)
            }
            return InspectedPackage(
                displayName, size, type, vendor, entries, images, bootable.distinct(), estimated,
                properties, fingerprints.toList(), asserts.toList(), flashInfo, notes, payloadParts
            )
        }
    }

    private fun inspectTar(file: File, displayName: String, size: Long): InspectedPackage {
        val entries = mutableListOf<EntryInfo>()
        val properties = linkedMapOf<String, String>()
        var flashInfo = ""
        openTar(file).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    entries += EntryInfo(entry.name, entry.size.coerceAtLeast(0))
                    val name = entry.name.lowercase(Locale.US)
                    if (name.endsWith("flash-all.sh") || name.endsWith("flash-all.bat") || name.endsWith("build.prop")) {
                        val text = readLimited(tar, 512 * 1024)
                        if (name.endsWith("build.prop")) parseProperties(text).forEach { (k, v) -> properties[k] = v }
                        else flashInfo = text.take(2000)
                    }
                }
                entry = tar.nextEntry
            }
        }
        val names = entries.map { it.name }
        val images = entries.filter { isImageEntry(it.name) }
        val estimated = images.sumOf { it.size }.takeIf { it > 0 } ?: entries.sumOf { it.size }
        val bootable = images.map { it.name }.filter { it.substringAfterLast('/').lowercase() in BOOTABLE_NAMES }
        return InspectedPackage(
            displayName, size, PackageType.FASTBOOT_PACKAGE, guessVendor(properties, names, displayName),
            entries, images, bootable, estimated, properties, emptyList(), emptyList(), flashInfo,
            listOf("线刷包（${displayName.substringAfterLast('.').lowercase()}）：解出 images/*.img 等分区镜像。")
        )
    }

    private fun classifyZip(displayName: String, lowerNames: List<String>): PackageType {
        val has = { needle: String -> lowerNames.any { it.contains(needle) } }
        return when {
            has("meta-inf/com/google/android/updater-script") || has("update-binary") ||
                has("payload.bin") || has("system.new.dat") || has("system.transfer.list") ||
                (has("system.img") && has("boot.img")) -> PackageType.RECOVERY_ZIP
            has("flash-all.sh") || has("flash-all.bat") || lowerNames.any { it.startsWith("images/") && it.endsWith(".img") } ->
                PackageType.FASTBOOT_PACKAGE
            displayName.lowercase().endsWith(".apk") -> PackageType.APK
            has("miui") || has("hyperos") || has("coloros") || has("originos") || has("flyme") || has("oxygenos") ->
                PackageType.VENDOR_ROM
            else -> PackageType.VENDOR_ROM
        }
    }

    private fun recoveryNote(lowerNames: List<String>): String = when {
        lowerNames.any { it.endsWith("payload.bin") } ->
            "卡刷包（A/B OTA）：含 payload.bin，将解析 manifest 并解出分区镜像。"
        lowerNames.any { it.contains("system.new.dat") } ->
            "卡刷包：含 system.new.dat + transfer.list，将重建 raw system.img。"
        else -> "卡刷包：含 updater-script / system.img 等，解出可启动镜像。"
    }

    private fun guessVendor(properties: Map<String, String>, names: List<String>, displayName: String): String {
        val hay = (properties.values.joinToString(" ") + " " + names.joinToString(" ") + " " + displayName).lowercase(Locale.US)
        return when {
            hay.contains("openharmony") -> "OpenHarmony"
            hay.contains("xiaomi") || hay.contains("redmi") || hay.contains("hyperos") || hay.contains("miui") -> "Xiaomi"
            hay.contains("oneplus") || hay.contains("oxygenos") -> "OnePlus"
            hay.contains("realme") -> "realme"
            hay.contains("oppo") || hay.contains("coloros") || hay.contains("heytap") -> "OPPO"
            hay.contains("vivo") || hay.contains("originos") -> "vivo"
            hay.contains("meizu") || hay.contains("flyme") -> "Meizu"
            hay.contains("samsung") || hay.contains("oneui") -> "Samsung"
            else -> ""
        }
    }

    private fun parseAsserts(text: String): List<String> {
        val result = linkedSetOf<String>()
        text.lineSequence().forEach { line ->
            if (line.contains("getprop") || line.contains("assert(") || line.contains("abort(")) {
                Regex("\"([^\"]{2,80})\"").findAll(line).forEach { m ->
                    val value = m.groupValues[1]
                    if (value.isNotBlank()) result += value
                }
            }
        }
        return result.toList()
    }

    private fun parseProperties(text: String): Map<String, String> {
        val map = linkedMapOf<String, String>()
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            val eq = trimmed.indexOf('=')
            if (eq <= 0) return@forEach
            map[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
        }
        return map
    }

    private fun readText(zip: ZipFile, entryName: String, limit: Int = 1024 * 1024): String? =
        runCatching {
            zip.getInputStream(zip.getEntry(entryName)).use { input -> readLimited(input, limit) }
        }.getOrNull()

    private fun readLimited(input: InputStream, limit: Int): String {
        val buffer = ByteArray(64 * 1024)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (total < limit) {
            val n = input.read(buffer, 0, minOf(buffer.size, limit - total))
            if (n <= 0) break
            out.write(buffer, 0, n)
            total += n
        }
        return out.toString("UTF-8")
    }

    private fun openTar(file: File): TarArchiveInputStream {
        val buffered = BufferedInputStream(file.inputStream())
        val decompressed: InputStream = when {
            isGzip(file) -> GzipCompressorInputStream(buffered)
            isBzip2(file) -> BZip2CompressorInputStream(buffered)
            isXz(file) -> XZCompressorInputStream(buffered)
            else -> buffered
        }
        return TarArchiveInputStream(decompressed)
    }

    companion object {
        private val IMAGE_EXTENSIONS = listOf(
            ".img", ".bin", ".dat", ".dat.br", ".new.dat", ".new.dat.br", ".payload", ".mbn",
            ".iso", ".qcow2", ".qcow", ".vhd", ".vhdx", ".vmdk", ".vdi", ".raw"
        )
        private val BOOTABLE_NAMES = setOf(
            "boot.img", "init_boot.img", "vendor_boot.img", "recovery.img", "system.img",
            "super.img", "vendor.img", "product.img", "odm.img", "system_ext.img"
        )

        fun isImageEntry(name: String): Boolean {
            val lower = name.lowercase(Locale.US)
            if (lower.endsWith("payload.bin")) return true
            if (lower.endsWith("payload_properties.txt")) return false
            return IMAGE_EXTENSIONS.any { lower.endsWith(it) }
        }

        private fun isInteresting(lowerName: String): Boolean =
            lowerName.endsWith("build.prop") ||
                lowerName.endsWith("com/android/metadata") ||
                lowerName.endsWith("updater-script") ||
                lowerName.endsWith("payload_properties.txt") ||
                lowerName.endsWith("flash-all.sh") ||
                lowerName.endsWith("flash-all.bat")

        fun isZip(file: File): Boolean {
            if (!file.isFile) return false
            file.inputStream().use { input ->
                val head = ByteArray(4)
                if (input.read(head) < 4) return false
                return head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
                    (head[2].toInt() == 3 || head[2].toInt() == 5)
            }
        }

        fun isGzip(file: File): Boolean = magic(file, byteArrayOf(0x1F, 0x8B.toByte()))
        fun isBzip2(file: File): Boolean = magic(file, "BZh".toByteArray())
        fun isXz(file: File): Boolean = magic(file, byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00))

        fun isTarLike(file: File): Boolean =
            isGzip(file) || isBzip2(file) || isXz(file) || file.name.lowercase().let {
                it.endsWith(".tar") || it.endsWith(".tgz") || it.endsWith(".tar.md5")
            }

        private fun magic(file: File, expected: ByteArray): Boolean {
            if (!file.isFile) return false
            file.inputStream().use { input ->
                val head = ByteArray(expected.size)
                if (input.read(head) != expected.size) return false
                return head.contentEquals(expected)
            }
        }
    }
}
