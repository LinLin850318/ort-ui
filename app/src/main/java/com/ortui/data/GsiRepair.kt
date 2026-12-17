// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import android.net.Uri
import com.ortui.model.SystemImage
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream

/**
 * A pure Google GSI ships only `system.img`. It cannot start without a boot image (kernel
 * + ramdisk) and, for most builds, a vendor image. This fills in what can be filled in
 * honestly:
 *
 *  - descriptor presets we generate ourselves (fstab, partition map, kernel cmdline and a
 *    real, bootable-format cpio ramdisk skeleton) — these never pretend to be a kernel;
 *  - a boot image borrowed from another imported package in the library;
 *  - the host's own boot partition through Root;
 *  - files the user picks with the system file picker.
 *
 * Whatever is still missing afterwards is returned as a reason, never as a fake success.
 */
object GsiRepair {

    data class Result(
        val image: SystemImage,
        val added: List<String>,
        val missing: List<String>,
        val notes: List<String>
    ) {
        val ok: Boolean get() = missing.isEmpty()
        fun summary(): String = buildString {
            if (added.isNotEmpty()) append("已补：").append(added.joinToString("、"))
            if (missing.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append("仍缺少：").append(missing.joinToString("、"))
            }
            if (notes.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(notes.joinToString("\n"))
            }
        }
    }

    private val BOOT_NAMES = listOf("boot.img", "init_boot.img", "kernel")
    private val PARTITION_NAMES = listOf("system", "vendor", "product", "odm", "system_ext", "vendor_dlkm", "odm_dlkm")

    private fun dir(image: SystemImage) = File(image.dir)

    fun missingParts(image: SystemImage): List<String> {
        val d = dir(image)
        val files = d.walkTopDown().filter { it.isFile && it.length() > 0 }.toList()
        val names = files.map { normalize(it.name) }
        val missing = mutableListOf<String>()
        val hasBoot = files.any { BootImage.isBootImage(it) } || names.any { it == "kernel" }
        if (!hasBoot) missing += "boot.img（内核 + ramdisk）"
        if (names.none { it == "system" }) missing += "system.img"
        if (names.none { it == "vendor" }) missing += "vendor.img（厂商 HAL，非 GSI 包内自带）"
        return missing
    }

    /** Writes the descriptor presets; they are valid files, and they say what they are. */
    fun writePresets(image: SystemImage): List<String> {
        val out = File(dir(image), "gsi-supplement").apply { mkdirs() }
        val added = mutableListOf<String>()

        File(out, "fstab.ranchu").takeIf { !it.exists() }?.let { f ->
            f.writeText(
                """
                # ORT-UI GSI mount table (virtio-blk, first-match order)
                # generated from the imported image; guest init still prefers its own fstab
                /system        /dev/vda   ext4    ro  wait,first_stage_mount
                /vendor        /dev/vdb   ext4    ro  wait,first_stage_mount
                /product       /dev/vdc   ext4    ro  wait,first_stage_mount
                /odm           /dev/vdd   ext4    ro  wait,first_stage_mount
                /data          /dev/vde   f2fs    rw  wait,check,formattable
                """.trimIndent() + "\n"
            )
            added += "gsi-supplement/fstab.ranchu"
        }

        File(out, "partition-map.json").takeIf { !it.exists() }?.let { f ->
            val parts = dir(image).walkTopDown()
                .filter { it.isFile && it.length() > 0 && normalize(it.name) in PARTITION_NAMES }
                .sortedBy { PARTITION_NAMES.indexOf(normalize(it.name)) }
                .toList()
            f.writeText(
                buildString {
                    append("{\n  \"blockSize\": 4096,\n  \"partitions\": [\n")
                    parts.forEachIndexed { index, p ->
                        append("    {\"name\": \"").append(normalize(p.name)).append("\", ")
                        append("\"file\": \"").append(p.relativeTo(dir(image)).path).append("\", ")
                        append("\"device\": \"/dev/vd").append(('a'.code + index).toChar()).append("\"}")
                        append(if (index == parts.lastIndex) "\n" else ",\n")
                    }
                    append("  ]\n}\n")
                }
            )
            added += "gsi-supplement/partition-map.json"
        }

        File(out, "cmdline.txt").takeIf { !it.exists() }?.let { f ->
            f.writeText(
                "console=ttyAMA0 androidboot.hardware=ranchu androidboot.selinux=permissive " +
                    "androidboot.verifiedbootstate=orange androidboot.force_normal_boot=1 " +
                    "androidboot.hardware.gralloc=minigbm androidboot.hardware.hwcomposer=ranchu " +
                    "androidboot.hardware.hwcomposer.display_finder_mode=drm qemu=1\n"
            )
            added += "gsi-supplement/cmdline.txt"
        }

        File(out, "ramdisk.cpio.gz").takeIf { !it.exists() }?.let { f ->
            f.writeBytes(ramdisk())
            added += "gsi-supplement/ramdisk.cpio.gz"
        }

        File(out, "README.txt").takeIf { !it.exists() }?.let { f ->
            f.writeText(
                """
                ORT-UI GSI 补充文件
                ===================
                fstab.ranchu        virtio-blk 挂载表
                partition-map.json  分区→设备映射
                cmdline.txt         内核命令行
                ramdisk.cpio.gz     可用的最小 cpio 骨架（只有 /init 脚本，不含 Android init）

                这些都不是内核。boot.img 必须来自与本机 CPU/内核版本匹配的镜像：
                同库已解包的完整包、有 Root 时本机的 boot 分区，或你手动选择的文件。
                缺少 boot.img 时启动会直接报错，不会黑屏。
                """.trimIndent() + "\n"
            )
            added += "gsi-supplement/README.txt"
        }
        return added
    }

    /** Auto-fill: presets, then a borrowed boot image, then the host's own boot partition. */
    fun autoFill(context: Context, image: SystemImage, library: List<SystemImage>): Result {
        val added = mutableListOf<String>()
        val notes = mutableListOf<String>()
        added += writePresets(image)

        val d = dir(image)
        val hasBoot = d.walkTopDown().any { it.isFile && it.length() > 0 && (BootImage.isBootImage(it) || normalize(it.name) == "kernel") }
        if (!hasBoot) {
            val donor = library.firstOrNull { other ->
                other.id != image.id && File(other.dir).walkTopDown()
                    .any { it.isFile && it.length() > 0 && normalBootName(it.name) }
            }
            if (donor != null) {
                val src = File(donor.dir).walkTopDown()
                    .firstOrNull { it.isFile && it.length() > 0 && normalBootName(it.name) }
                if (src != null) {
                    val target = File(d, if (normalize(src.name) == "kernel") "kernel" else "boot.img")
                    src.copyTo(target, overwrite = true)
                    added += target.name
                    notes += "boot 取自库内「${donor.name}」，内核版本必须与 system 匹配"
                }
            }
        }

        if (!BootImage.isBootImage(File(d, "boot.img")) && !File(d, "kernel").exists()) {
            val r = RootBootExtractor.extract(context, d)
            notes += r.message
            if (r.file != null) added += r.file.name
        }

        val updated = recheck(image)
        return Result(updated, added.distinct(), missingParts(updated), notes)
    }

    /** Manual fill: the user picked boot/vendor/system images themselves. */
    fun manual(context: Context, image: SystemImage, uris: List<Uri>): Result {
        val d = dir(image)
        val added = mutableListOf<String>()
        val notes = mutableListOf<String>()
        uris.forEach { uri ->
            val name = displayName(context, uri)
            val target = File(d, targetName(name))
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(target).use { out -> input.copyTo(out) }
                } ?: error("无法读取 $name")
                added += target.name
            }.onFailure { notes += "$name 导入失败：${it.message}" }
        }
        added += writePresets(image)
        val updated = recheck(image)
        return Result(updated, added.distinct(), missingParts(updated), notes)
    }

    /** Re-plans the image with the new files and persists the verdict. */
    fun recheck(image: SystemImage): SystemImage {
        val d = dir(image)
        val files = d.walkTopDown().filter { it.isFile && it.length() > 0 }.toList()
        return try {
            val plan = AndroidBootPlanner.plan(files, File(d, "boot-check"), true, null)
            if (plan == null) {
                image.copy(bootable = false, note = missingParts(image).joinToString("；").ifBlank { "无法规划启动" })
            } else {
                val ok = plan.partitions.any { it.mountPoint == "/system" }
                image.copy(
                    bootable = ok,
                    bootDisk = plan.bootImage.relativeTo(d).path,
                    note = AndroidBootPlanner.summary(plan)
                )
            }
        } catch (e: Exception) {
            image.copy(bootable = false, note = "启动条件检查失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---- helpers ----

    private fun normalize(name: String): String =
        name.lowercase().substringBeforeLast('.').removeSuffix("_a").removeSuffix("_b")

    private fun normalBootName(name: String): Boolean {
        val n = normalize(name)
        return n == "boot" || n == "init_boot" || n == "kernel"
    }

    private fun targetName(name: String): String {
        val n = normalize(name)
        return when {
            n == "kernel" -> "kernel"
            n == "boot" || n == "init_boot" -> "boot.img"
            n in PARTITION_NAMES -> "system.img".takeIf { n == "system" } ?: "vendor.img".takeIf { n == "vendor" } ?: "$n.img"
            else -> name
        }
    }

    private fun displayName(context: Context, uri: Uri): String {
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        return runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else fallback
            } ?: fallback
        }.getOrDefault(fallback)
    }

    /**
     * A minimal but genuine newc cpio archive (gzipped): `/init` runs the mount table and
     * hands over; it is the skeleton a real ramdisk is built from, not Android's init.
     */
    internal fun ramdisk(): ByteArray {
        val init = """
            #!/system/bin/sh
            # ORT-UI GSI ramdisk skeleton: mounts the virtio partitions, then hands over
            # to the real /system/bin/init of the guest. Replace this file with the
            # ramdisk that matches your kernel when you have one.
            mount -t ext4 -o ro /dev/vda /system 2>/dev/null
            mount -t ext4 -o ro /dev/vdb /vendor 2>/dev/null
            exec /system/bin/init "$@"
        """.trimIndent() + "\n"
        val entries = listOf(
            "init" to (init.toByteArray() + ByteArray(0)),
            "etc/recovery.fstab" to ("/system /dev/vda ext4 ro\n".toByteArray())
        )
        val body = java.io.ByteArrayOutputStream()
        entries.forEach { (path, data) ->
            body.write(newcEntry(path, data, 0b111_101_101))
        }
        body.write(newcEntry("TRAILER!!!", ByteArray(0), 0))
        val padded = body.toByteArray()
        val raw = java.io.ByteArrayOutputStream()
        GZIPOutputStream(raw).use { it.write(padded) }
        return raw.toByteArray()
    }

    private fun newcEntry(name: String, data: ByteArray, mode: Int): ByteArray {
        val nameBytes = name.toByteArray()
        val header = buildString {
            append("070701")
            append(hex8(1))              // ino
            append(hex8(mode))           // mode
            append(hex8(0))              // uid
            append(hex8(0))              // gid
            append(hex8(1))              // nlink
            append(hex8(0))              // mtime
            append(hex8(data.size))      // filesize
            append(hex8(0))              // devmajor
            append(hex8(0))              // devminor
            append(hex8(0))              // rdevmajor
            append(hex8(0))              // rdevminor
            append(hex8(nameBytes.size + 1))
            append(hex8(0))              // check
        }.toByteArray()
        val out = java.io.ByteArrayOutputStream()
        out.write(header)
        out.write(nameBytes)
        out.write(0)
        pad4(out)
        out.write(data)
        pad4(out)
        return out.toByteArray()
    }

    private fun hex8(value: Int): String = "%08X".format(value)

    private fun pad4(out: java.io.ByteArrayOutputStream) {
        while (out.size() % 4 != 0) out.write(0)
    }
}
