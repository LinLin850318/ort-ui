// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import com.ortui.model.PackageType
import com.ortui.model.SystemImage
import java.io.File
import java.util.Locale

/**
 * Android 分区镜像启动计划。
 *
 * 这里只做“能不能用公开格式拼出 QEMU 启动参数”的判断：
 * boot.img 的 kernel + ramdisk 通过 -kernel/-initrd 启动；
 * system/vendor/product 等分区按 virtio-blk 顺序挂载，并生成一份
 * partition-map.json / android-fstab 说明，供内核与 init 使用。
 *
 * 这不是 Android 模拟器级兼容层：厂商私有 bootloader、加密 vbmeta、
 * 私有 fstab 或 GKI 版本不匹配时，会在启动前给出明确错误。
 */
object AndroidBootPlanner {

    data class Partition(
        val name: String,
        val file: File,
        val format: String = "raw",
        val mountPoint: String
    )

    data class Plan(
        val bootImage: File,
        val boot: BootImage.Info,
        val kernel: File,
        val ramdisk: File?,
        val append: String,
        val partitions: List<Partition>,
        val fstab: File,
        val gsi: Boolean,
        val vendorPackage: Boolean,
        val notes: List<String>
    ) {
        val experimental: Boolean get() = true
    }

    fun plan(
        files: List<File>,
        workDir: File,
        arm: Boolean,
        packageType: PackageType? = null
    ): Plan? {
        val bootFile = files
            .filter { BootImage.isBootImage(it) }
            .sortedWith(compareBy<File> { bootPriority(it.name) }.thenByDescending { it.length() })
            .firstOrNull()
            ?: return null

        val boot = try {
            BootImage.parse(bootFile)
        } catch (e: BootImageException) {
            throw BootImageException(
                "无法启动：${bootFile.name} 的 boot 头不受支持。${e.message}"
            )
        }

        val partitions = collectPartitions(files)
        val hasAndroidPartitions = partitions.any {
            it.mountPoint == "/system" || it.mountPoint == "/vendor"
        }
        val gsi = partitions.any { it.mountPoint == "/system" } &&
            partitions.none { it.mountPoint == "/vendor" } &&
            (packageType == PackageType.RAW_IMAGE || bootFile.name.contains("gsi", true))
        val vendorPackage = packageType == PackageType.VENDOR_ROM ||
            files.any {
                val n = it.name.lowercase(Locale.US)
                n.contains("hyperos") || n.contains("coloros") || n.contains("miui") ||
                    n.contains("realme") || n.contains("oplus") || n.contains("vendor_boot")
            }

        if (!hasAndroidPartitions && boot.ramdiskSize <= 0) {
            throw BootImageException(
                "无法启动：${bootFile.name} 只有 kernel，没有 ramdisk，" +
                    "也没有 system/vendor 分区。请导入厂商全量包或带 ramdisk 的 boot.img。"
            )
        }

        val extractDir = File(workDir, "android-boot").apply { mkdirs() }
        val extracted = BootImage.extract(bootFile, extractDir)
        val fstab = File(workDir, "android-fstab.txt")
        writeFstab(fstab, partitions)

        val cmdline = buildString {
            val base = boot.cmdline
            if (base.isNotBlank()) append(base).append(' ')
            append("console=")
            append(if (arm) "ttyAMA0" else "ttyS0")
            append(" androidboot.hardware=ranchu")
            append(" androidboot.selinux=permissive")
            append(" androidboot.verifiedbootstate=orange")
            append(" androidboot.force_normal_boot=1")
            append(" androidboot.boot_devices=")
            append(if (partitions.isNotEmpty()) "vda" else "ram0")
            append(" qemu=1")
            if (gsi) {
                // Google GSI 的 system 侧含 Cuttlefish/Emulator 的 ranchu HWC 与
                // minigbm gralloc；显式指定 DRM display finder，virtio-vga 才能
                // 被 SurfaceFlinger 找到，而不是停在 QEMU 的占位 surface。
                append(" androidboot.hardware.gralloc=minigbm")
                append(" androidboot.hardware.hwcomposer=ranchu")
                append(" androidboot.hardware.hwcomposer.display_finder_mode=drm")
            }
            if (boot.is16KPage) append(" androidboot.page_size=16384")
        }.trim()

        val notes = buildList {
            add("Android 分区启动（实验性）：boot v${boot.version}，kernel + ramdisk 直启")
            if (partitions.isEmpty()) {
                add("没有 system/vendor 分区，只能进入 ramdisk/recovery；GSI 需要匹配的内核")
            } else {
                add("分区挂载顺序：" + partitions.joinToString(", ") { "${it.name}→${it.mountPoint}" })
            }
            if (gsi) add("通用 GSI：仅 system 分区，必须搭配能识别 virtio-blk 的内核")
            if (vendorPackage) add("厂商全量包：私有 HAL / vbmeta 可能不兼容，失败会回退到原因显示")
            if (boot.is16KPage) add("boot 头为 16 KB page size；guest 内核必须支持 16K 页")
            if (boot.ramdiskCompression !in setOf("gzip", "raw/cpio", "none", "lz4", "xz", "zstd")) {
                add("ramdisk 压缩格式 ${boot.ramdiskCompression} 未知，可能导致内核无法解压")
            }
        }

        return Plan(
            bootImage = bootFile,
            boot = boot,
            kernel = extracted.kernel,
            ramdisk = extracted.ramdisk,
            append = cmdline,
            partitions = partitions,
            fstab = fstab,
            gsi = gsi,
            vendorPackage = vendorPackage,
            notes = notes
        )
    }

    private fun collectPartitions(files: List<File>): List<Partition> {
        val candidates = files.filter { file ->
            !BootImage.isBootImage(file) &&
                !UnpackFormats.isIso(file) &&
                UnpackFormats.detect(file) != ImageFormat.QCOW2 &&
                UnpackFormats.detect(file) != ImageFormat.SPARSE
        }
        val wanted = listOf(
            "system" to "/system",
            "vendor" to "/vendor",
            "product" to "/product",
            "odm" to "/odm",
            "odm_dlkm" to "/vendor/odm_dlkm",
            "vendor_dlkm" to "/vendor/lib/modules",
            "userdata" to "/data"
        )
        return wanted.mapNotNull { (base, mount) ->
            val found = candidates.firstOrNull { file ->
                val name = normalizeName(file.name)
                name == base || name == "${base}_a" || name == "${base}_b"
            } ?: return@mapNotNull null
            val fmt = when (UnpackFormats.detect(found)) {
                ImageFormat.EXT4 -> "raw"
                ImageFormat.F2FS -> "raw"
                else -> "raw"
            }
            Partition(found.name, found, fmt, mount)
        }
    }

    private fun normalizeName(name: String): String =
        name.lowercase(Locale.US)
            .substringBeforeLast('.')
            .removeSuffix("_a")
            .removeSuffix("_b")

    private fun bootPriority(name: String): Int {
        val lower = name.lowercase(Locale.US)
        return when {
            lower == "boot.img" -> 0
            lower.startsWith("boot") -> 1
            lower == "init_boot.img" -> 2
            else -> 3
        }
    }

    private fun writeFstab(target: File, partitions: List<Partition>) {
        target.parentFile?.mkdirs()
        target.bufferedWriter(Charsets.UTF_8).use { out ->
            out.write("# ORT-UI Android partition map (experimental)\n")
            out.write("# generated from imported partition images; guest init still uses its own fstab\n")
            partitions.forEachIndexed { index, part ->
                val dev = "/dev/vd${('a'.code + index).toChar()}"
                out.write("${part.mountPoint} $dev ${part.format} ro wait,check\n")
            }
        }
    }

    /** 给 UI 的简短描述；不把内核命令行全部塞进列表。 */
    fun summary(plan: Plan): String = buildString {
        append("boot v").append(plan.boot.version)
        append(" · ").append(plan.partitions.size).append(" 个分区")
        if (plan.gsi) append(" · GSI")
        if (plan.vendorPackage) append(" · 厂商全量包")
        if (plan.boot.is16KPage) append(" · 16K")
        append(" · 实验性")
    }

    /** 根据镜像目录快速判断是否值得尝试分区启动。 */
    fun canAttempt(files: List<File>): Boolean =
        files.any { BootImage.isBootImage(it) } && files.any {
            val n = normalizeName(it.name)
            n == "system" || n == "vendor" || n == "product"
        }

    /** UI/诊断用：列出可导出的分区名。 */
    fun partitionNames(files: List<File>): List<String> =
        collectPartitions(files).map { it.name }

    /** 仅用于测试/诊断的 SystemImage 扩展。 */
    fun describeFor(image: SystemImage): String =
        "${image.name} · ${image.kind.label} · ${image.bootDisk.ifBlank { "无 boot" }}"
}
