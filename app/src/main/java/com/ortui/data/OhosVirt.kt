// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.util.Locale

/**
 * OpenHarmony 标准系统在 QEMU `virt` 上的启动计划。
 *
 * OHOS 不是 Android：没有 boot.img，也没有 `androidboot.*`。它的固件由三块组成——
 * 内核（`Image`/`kernel`）、ramdisk（rootfs，里面是 `/init`）、以及按分区挂在
 * `/system`、`/vendor` 的 ext4 镜像；`/vendor` 里还带着 HDF 的设备描述（`.hcb`）。
 *
 * 这里做的是"板级"这一侧：把 qemu 的设备模型对齐到 OHOS 的 qemu 目标（GICv3、
 * PL011、virtio-mmio 在 0x0a000000、virtio-blk 的序列号就是分区名），并给出与之
 * 匹配的内核命令行。HDF 的 `.hcb` 由 hc-gen 从 `.hcs` 编译，本应用不生成它，也不能
 * 把别人的 vendor 当自己的——所以要的是用户镜像里真实存在的 vendor 分区。
 */
object OhosVirt {

    /** virt 机器上 virtio-mmio 的基址，OHOS 的 qemu vendor 就是按这个写的 HDF。 */
    const val VIRTIO_MMIO_BASE = 0x0a000000L

    data class Plan(
        val kernel: File,
        val ramdisk: File?,
        val append: String,
        val partitions: List<AndroidBootPlanner.Partition>,
        val notes: List<String>,
        /** 缺什么就直说，界面照抄。 */
        val missing: List<String>
    ) {
        val ready: Boolean get() = missing.isEmpty()
    }

    /** 看上去是 OHOS 标准系统：有 system.img，但没有 Android 的 boot.img。 */
    fun looksLikeOhos(files: List<File>): Boolean {
        val names = files.map { it.name.lowercase(Locale.US) }
        val hasSystem = names.any { it == "system.img" }
        val hasOhosName = names.any { n ->
            n.contains("ohos") || n.contains("harmony") || n.contains("openq")
        }
        val hasAndroidBoot = files.any { BootImage.isBootImage(it) }
        val hasVendor = names.any { it.startsWith("vendor") && it.endsWith(".img") }
        val hasKernel = files.any { isKernel(it) }
        val hasRamdisk = files.any { isRamdisk(it) }
        // 名字只是线索；结构（内核 + rootfs + system，且没有 Android boot.img）同样算证据，
        // 这样一份被改了名的 OHOS 目录不会被漏掉，而 Android 包也不会被误收。
        val structural = hasKernel && hasRamdisk
        return hasSystem && !hasAndroidBoot && (hasOhosName || structural) && (hasVendor || hasOhosName)
    }

    fun plan(files: List<File>): Plan? {
        if (!looksLikeOhos(files)) return null
        val kernel = files.firstOrNull { isKernel(it) }
        val ramdisk = files.firstOrNull { isRamdisk(it) }
        val partitions = partitions(files)
        val missing = buildList {
            if (kernel == null) add("内核（Image / kernel，需 OHOS qemu 目标的内核）")
            if (ramdisk == null) add("ramdisk（rootfs.img，含 /init）")
            if (partitions.none { it.mountPoint == "/system" }) add("system.img")
            if (partitions.none { it.mountPoint == "/vendor" }) add("vendor.img（HDF 的 .hcb 在这里）")
        }

        // vendor 里的 .hcb 才是 HDF 是否存在过的证据；读不出来就只说读不出来。
        val vendorFile = partitions.firstOrNull { it.mountPoint == "/vendor" }?.file
        val hdf = vendorFile?.let { ImageContents.hdfCount(it) } ?: -1
        val hdfNote = when {
            hdf > 0 -> "vendor 内有 $hdf 个 HDF 配置（.hcb），与 virt 的设备模型对得上"
            hdf == 0 -> "vendor 里有 hdfconfig 但没有 .hcb：HDF 不完整，启动会在挂载 vendor 后失败"
            vendorFile != null -> "vendor 不是可读的 ext4，无法确认 HDF"
            else -> ""
        }

        val append = buildString {
            append("console=ttyAMA0,115200")
            append(" root=/dev/ram0 rw rootwait")
            append(" init=/init")
            // OHOS 的 init 读这两个键决定 hardware 与分区命名；qemu 目标是官方支持的组合。
            append(" ohos.boot.hardware=qemu")
            append(" hardware=qemu")
            // HDF 的 selinux 策略在 qemu 目标上是 permissive；强制 enforcing 会在
            // 挂载 vendor 之前就被拒绝。
            append(" selinux=0")
            append(" enforcing=0")
        }

        val notes = buildList {
            add("OpenHarmony 标准系统 · QEMU virt 板级")
            add("设备模型：GICv3 + PL011 + virtio-mmio@0x0a000000 + virtio-blk/net/gpu/input")
            if (partitions.isNotEmpty()) {
                add("分区：" + partitions.joinToString(", ") { "${it.name}→${it.mountPoint}" })
            }
            add("HDF 的 .hcb 由 hc-gen 从 .hcs 编译，必须来自 OHOS 自己的 vendor 分区；本应用不伪造它")
            if (hdfNote.isNotEmpty()) add(hdfNote)
        }

        return Plan(
            kernel = kernel ?: return null,
            ramdisk = ramdisk,
            append = append,
            partitions = partitions,
            notes = notes,
            missing = if (hdf == 0) missing + "vendor 里的 HDF 配置（.hcb）" else missing
        )
    }

    private fun isKernel(file: File): Boolean {
        val n = file.name.lowercase(Locale.US)
        if (n.startsWith("system") || n.contains("vendor") || n.endsWith(".img")) return false
        if (n == "image" || n == "kernel" || n == "image.gz" || n == "zimage" || n == "vmlinux") return true
        // arm64 内核镜像没有魔数，靠头部两条 `MZ`/`ARM\x64` 之外的判据：大小 + 名字。
        return n.contains("kernel") && file.length() in 4L * 1024 * 1024..200L * 1024 * 1024
    }

    private fun isRamdisk(file: File): Boolean {
        val n = file.name.lowercase(Locale.US)
        if (n.startsWith("system") || n.contains("vendor")) return false
        return n == "ramdisk.img" || n == "rootfs.img" || n == "initrd.img" || n.startsWith("ramdisk")
    }

    private fun partitions(files: List<File>): List<AndroidBootPlanner.Partition> {
        val wanted = listOf(
            "system" to "/system",
            "vendor" to "/vendor",
            "product" to "/product",
            "sys_prod" to "/sys_prod",
            "chip_prod" to "/chip_prod",
            "userdata" to "/data"
        )
        return wanted.mapNotNull { (base, mount) ->
            val found = files.firstOrNull { file ->
                val n = file.name.lowercase(Locale.US).substringBeforeLast('.')
                n == base || n == "${base}_a" || n == "${base}_b"
            } ?: return@mapNotNull null
            AndroidBootPlanner.Partition(found.name, found, "raw", mount)
        }
    }

    fun summary(plan: Plan): String = buildString {
        append("OHOS virt · ").append(plan.partitions.size).append(" 个分区")
        if (plan.ramdisk != null) append(" · ramdisk")
        if (!plan.ready) append(" · 缺 ").append(plan.missing.size).append(" 项")
    }
}