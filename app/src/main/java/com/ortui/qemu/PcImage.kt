// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * PC 系统（Windows / Linux / DOS）支持里与 Android 无关的纯 Kotlin 逻辑：
 * ISO9660 探测、Windows 安装盘识别、磁盘格式规划。
 *
 * 这里不执行 QEMU 或 qemu-img，单元测试可以直接覆盖。
 */
enum class PcGuestKind(val label: String) {
    WINDOWS("Windows"),
    LINUX("Linux"),
    FREEDOS("FreeDOS / DOS"),
    OTHER("PC 系统")
}

/** 从 ISO9660 镜像读出的信息，不依赖任何外部工具。 */
data class IsoInfo(
    val volumeLabel: String,
    val guest: PcGuestKind,
    val bootable: Boolean,
    val windowsSetup: Boolean,
    val markers: List<String>,
    /** Ubuntu / Debian / Fedora … read from the volume label; empty when unknown. */
    val distro: String = "",
    /** "arm64" or "x86_64": which QEMU binary and which edk2 firmware this ISO needs. */
    val arch: String = ""
) {
    val isWindows: Boolean get() = guest == PcGuestKind.WINDOWS

    /** 一行给界面用的说明，例如「Windows 安装盘 · 卷标 WIN11」。 */
    fun summary(): String = buildString {
        append(if (windowsSetup) "Windows 安装盘" else when (guest) {
            PcGuestKind.WINDOWS -> "Windows ISO"
            PcGuestKind.LINUX -> "Linux ISO"
            PcGuestKind.FREEDOS -> "FreeDOS / DOS ISO"
            PcGuestKind.OTHER -> "PC ISO"
        })
        if (volumeLabel.isNotBlank()) append(" · 卷标 ").append(volumeLabel)
        if (distro.isNotEmpty()) append(" · ").append(distro)
        if (arch.isNotEmpty()) append(" · ").append(arch)
        if (markers.isNotEmpty()) append(" · ").append(markers.take(3).joinToString("、"))
    }
}

/**
 * 只读 ISO9660 解析：主卷描述符、卷标、根目录、一级子目录和 El Torito 引导记录。
 * 不认识的文件返回 null，不做任何写入。
 */
object IsoInspector {

    const val SECTOR = 2048
    private const val PVD_SECTOR = 16
    private const val CD001 = "CD001"
    private const val MAX_DIR_BYTES = 2 * 1024 * 1024

    private data class DirEntry(val name: String, val lba: Int, val size: Int, val isDir: Boolean)

    fun isIso(file: File): Boolean {
        if (!file.isFile || file.length() < (PVD_SECTOR + 1L) * SECTOR) return false
        return RandomAccessFile(file, "r").use { raf ->
            raf.seek(PVD_SECTOR.toLong() * SECTOR)
            val head = ByteArray(6)
            raf.readFully(head)
            head[0].toInt() == 1 && String(head, 1, 5, StandardCharsets.ISO_8859_1) == CD001
        }
    }

    fun inspect(file: File): IsoInfo? {
        if (!isIso(file)) return null
        return RandomAccessFile(file, "r").use { raf ->
            val pvd = ByteArray(SECTOR)
            raf.seek(PVD_SECTOR.toLong() * SECTOR)
            raf.readFully(pvd)
            if (leShort(pvd, 128) != SECTOR) return null

            val volumeLabel = String(pvd, 40, 32, StandardCharsets.ISO_8859_1).trim()
            val root = readDir(raf, leInt(pvd, 158), leInt(pvd, 166))
            val rootNames = root.map { it.name }.toSet()

            val children = linkedMapOf<String, Set<String>>()
            for (dirName in WALK_DIRS) {
                val dir = root.firstOrNull { it.isDir && it.name == dirName } ?: continue
                children[dirName] = readDir(raf, dir.lba, dir.size).map { it.name }.toSet()
            }

            // /EFI/BOOT decides the architecture: bootaa64.efi only ships on ARM64 media,
            // bootx64.efi on x86_64. Getting this wrong picked the wrong QEMU binary.
            val efi = root.firstOrNull { it.isDir && it.name == "EFI" }
            val efiBoot = efi?.let { dir ->
                readDir(raf, dir.lba, dir.size).firstOrNull { it.isDir && it.name == "BOOT" }
                    ?.let { boot -> readDir(raf, boot.lba, boot.size).map { it.name }.toSet() }
            }.orEmpty()

            val markers = mutableListOf<String>()
            if (volumeLabel.isNotBlank()) markers += "卷标 $volumeLabel"
            for (name in WINDOWS_ROOT_MARKERS) {
                if (name in rootNames) markers += "根目录 $name"
            }
            val sources = children["SOURCES"].orEmpty()
            for (name in WINDOWS_SOURCES_MARKERS) {
                if (name in sources) markers += "sources/$name"
            }
            if ("I386" in rootNames) markers += "根目录 I386"

            val windowsScore =
                (if (hasWindowsLabel(volumeLabel)) 2 else 0) +
                    (if ("SOURCES" in rootNames) 2 else 0) +
                    (if ("SETUP.EXE" in rootNames || "BOOTMGR" in rootNames) 2 else 0) +
                    (if (sources.any { it in WINDOWS_SOURCES_MARKERS }) 3 else 0) +
                    (if ("I386" in rootNames) 3 else 0)
            val windowsSetup =
                sources.any { it in setOf("INSTALL.WIM", "INSTALL.ESD", "INSTALL.SWM") } ||
                    ("I386" in rootNames && "SETUP.EXE" in rootNames)

            val freedos =
                volumeLabel.contains("FREEDOS", true) ||
                    rootNames.any { it in setOf("FDBOOT", "KERNEL.SYS", "COMMAND.COM") }
            val linux =
                volumeLabel.anyOf(LINUX_LABELS) ||
                    rootNames.any { it in setOf("ISOLINUX", "CASPER", "LIVEOS", "ARCH", "SLACKWARE") } ||
                    (("BOOT" in rootNames || "EFI" in rootNames) &&
                        (rootNames.any { it.startsWith("VMLINUZ") || it.startsWith("BZIMAGE") } ||
                            children["BOOT"].orEmpty().any { it.startsWith("VMLINUZ") || it.startsWith("BZIMAGE") }))

            val guest = when {
                windowsScore >= 4 -> PcGuestKind.WINDOWS
                freedos -> PcGuestKind.FREEDOS
                linux -> PcGuestKind.LINUX
                else -> PcGuestKind.OTHER
            }
            val arch = when {
                "BOOTAA64.EFI" in efiBoot -> "arm64"
                "BOOTX64.EFI" in efiBoot -> "x86_64"
                volumeLabel.contains("aarch64", true) || volumeLabel.contains("arm64", true) -> "arm64"
                volumeLabel.contains("x86_64", true) || volumeLabel.contains("amd64", true) -> "x86_64"
                else -> ""
            }
            val distro = DISTROS.firstOrNull { volumeLabel.contains(it, true) }.orEmpty().ifEmpty {
                // ISOs with a generic label still name the distro inside their boot directory.
                DISTROS.firstOrNull { d ->
                    (children.values.flatten() + rootNames).any { name -> name.contains(d.uppercase(Locale.US)) }
                }.orEmpty()
            }
            IsoInfo(
                volumeLabel = volumeLabel,
                guest = guest,
                bootable = hasElTorito(raf),
                windowsSetup = windowsSetup,
                markers = markers,
                distro = distro,
                arch = arch
            )
        }
    }

    private val WALK_DIRS = listOf("SOURCES", "BOOT", "ISOLINUX", "CASPER", "EFI", "LIVEOS")
    private val WINDOWS_ROOT_MARKERS = listOf("SETUP.EXE", "BOOTMGR", "SOURCES", "AUTORUN.INF", "I386")
    private val WINDOWS_SOURCES_MARKERS = listOf("INSTALL.WIM", "INSTALL.ESD", "INSTALL.SWM", "BOOT.WIM")
    /** Distributions worth naming: the boot line differs enough to matter. */
    private val DISTROS = listOf(
        "Ubuntu", "Linux Mint", "Debian", "Fedora", "Arch Linux", "Manjaro", "Alpine",
        "openSUSE", "SUSE", "Kali", "Rocky", "AlmaLinux", "CentOS", "Gentoo", "NixOS",
        "EndeavourOS", "Pop!_OS", "Deepin", "openKylin", "Kylin", "Zorin", "MX Linux",
        "Slackware", "Void", "Tails", "Proxmox", "Raspberry Pi OS"
    )

    private val LINUX_LABELS = listOf(
        "UBUNTU", "DEBIAN", "ALPINE", "FEDORA", "ARCH", "LINUX", "MINT", "KALI", "MAGEIA", "OPENSUSE"
    )

    private fun hasWindowsLabel(label: String): Boolean {
        val upper = label.uppercase(Locale.US)
        return upper.contains("WIN") || upper.contains("CCCOMA") || upper.contains("GRMC") ||
            upper.contains("ESD_ISO") || upper.contains("MICROSOFT")
    }

    private fun String.anyOf(needles: List<String>): Boolean =
        needles.any { contains(it, ignoreCase = true) }

    private fun hasElTorito(raf: RandomAccessFile): Boolean {
        val buffer = ByteArray(SECTOR)
        for (sector in 17..18) {
            raf.seek(sector.toLong() * SECTOR)
            if (raf.read(buffer) < 40) return false
            if (buffer[0].toInt() != 0) continue
            if (String(buffer, 1, 5, StandardCharsets.ISO_8859_1) != CD001) continue
            val systemId = String(buffer, 7, 32, StandardCharsets.ISO_8859_1)
            if (systemId.startsWith("EL TORITO")) return true
        }
        return false
    }

    private fun readDir(raf: RandomAccessFile, lba: Int, size: Int): List<DirEntry> {
        if (lba <= 0 || size <= 0) return emptyList()
        val length = size.coerceAtMost(MAX_DIR_BYTES)
        val data = ByteArray(length)
        raf.seek(lba.toLong() * SECTOR)
        raf.readFully(data)
        val entries = mutableListOf<DirEntry>()
        var offset = 0
        while (offset + 33 < data.size) {
            val recordLength = data[offset].toInt() and 0xFF
            if (recordLength == 0) {
                offset = ((offset / SECTOR) + 1) * SECTOR
                continue
            }
            if (offset + recordLength > data.size) break
            val nameLength = data[offset + 32].toInt() and 0xFF
            if (nameLength > 0 && offset + 33 + nameLength <= data.size) {
                val raw = String(data, offset + 33, nameLength, StandardCharsets.ISO_8859_1)
                val name = raw.substringBefore(';').trim().uppercase(Locale.US)
                if (name.isNotEmpty() && raw != "." && raw != ".." && raw[0].code > 1) {
                    entries += DirEntry(
                        name = name,
                        lba = leInt(data, offset + 2),
                        size = leInt(data, offset + 10),
                        isDir = (data[offset + 25].toInt() and 0x02) != 0
                    )
                }
            }
            offset += recordLength
        }
        return entries
    }

    internal fun leInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    internal fun leShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}

/**
 * 磁盘格式规划：哪些格式 QEMU 能直接打开，哪些要先 qemu-img 转成 qcow2，
 * 只有 ISO 时创建多大的安装磁盘。命令参数由这里生成，单元测试覆盖。
 */
enum class PcDiskAction { NO_DISK, USE_AS_IS, CONVERT_TO_QCOW2, CREATE_FRESH }

data class PcDiskPlan(
    val action: PcDiskAction,
    val sourceFormat: String? = null,
    val diskFormat: String = "raw",
    val installSizeGb: Int = 0
) {
    fun convertArgs(source: File, target: File): List<String> = buildList {
        add("convert")
        sourceFormat?.let { add("-f"); add(it) }
        add("-O"); add("qcow2")
        add(source.absolutePath)
        add(target.absolutePath)
    }

    fun createArgs(target: File): List<String> =
        listOf("create", "-f", "qcow2", target.absolutePath, "${installSizeGb}G")
}

object PcDiskPlanner {

    /** QEMU 能直接打开的格式：扩展名 -> -drive format= 值。 */
    val DIRECT_FORMATS: Map<String, String> = mapOf(
        "qcow2" to "qcow2",
        "qcow" to "qcow2",
        "img" to "raw",
        "raw" to "raw"
    )

    /** 需要 qemu-img convert 的格式：扩展名 -> qemu-img 输入格式名。 */
    val CONVERT_FORMATS: Map<String, String> = mapOf(
        "vhd" to "vpc",
        "vpc" to "vpc",
        "vhdx" to "vhdx",
        "vmdk" to "vmdk",
        "vdi" to "vdi"
    )

    fun normalizeExtension(extension: String?): String =
        extension.orEmpty().lowercase(Locale.US)

    fun isDiskExtension(extension: String): Boolean {
        val ext = normalizeExtension(extension)
        return ext in DIRECT_FORMATS || ext in CONVERT_FORMATS
    }

    /** Windows 安装盘给更大的稀疏磁盘；qcow2 只按需分配。 */
    fun installDiskSizeGb(windows: Boolean): Int = if (windows) 32 else 16

    /**
     * @param format QEMU 格式名（qcow2/raw/vpc/vhdx/vmdk/vdi）或扩展名；null 表示没有磁盘
     */
    fun plan(format: String?, hasIso: Boolean, windows: Boolean): PcDiskPlan {
        val fmt = formatForExtension(format) ?: format
        return when {
            fmt == "qcow2" -> PcDiskPlan(PcDiskAction.USE_AS_IS, diskFormat = "qcow2")
            fmt == "raw" -> PcDiskPlan(PcDiskAction.USE_AS_IS, diskFormat = "raw")
            fmt in setOf("vpc", "vhdx", "vmdk", "vdi") ->
                PcDiskPlan(PcDiskAction.CONVERT_TO_QCOW2, sourceFormat = fmt)
            hasIso -> PcDiskPlan(
                PcDiskAction.CREATE_FRESH,
                diskFormat = "qcow2",
                installSizeGb = installDiskSizeGb(windows)
            )
            else -> PcDiskPlan(PcDiskAction.NO_DISK)
        }
    }

    /** 扩展名对应的 QEMU 格式名，不认识返回 null。 */
    fun formatForExtension(extension: String?): String? {
        val ext = normalizeExtension(extension)
        return DIRECT_FORMATS[ext] ?: CONVERT_FORMATS[ext]
    }
}

/** 按文件头/尾部识别磁盘与光盘格式，扩展名不可信时使用。 */
object PcDiskFormat {

    fun sniff(file: File): String? {
        if (!file.isFile || file.length() < 16) return null
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(16)
            raf.readFully(head)
            when {
                String(head, 0, 4, StandardCharsets.ISO_8859_1) == "QFI\u00fb" -> return "qcow2"
                String(head, 0, 4, StandardCharsets.ISO_8859_1) == "KDMV" -> return "vmdk"
                String(head, 0, 8, StandardCharsets.ISO_8859_1) == "vhdxfile" -> return "vhdx"
                (head[0].toInt() and 0xFF) == 0x7F && (head[1].toInt() and 0xFF) == 0x10 &&
                    (head[2].toInt() and 0xFF) == 0xDA && (head[3].toInt() and 0xFF) == 0xBE -> return "vdi"
            }
            if (file.length() >= 512) {
                raf.seek(file.length() - 512)
                val tail = ByteArray(8)
                raf.readFully(tail)
                if (String(tail, 0, 8, StandardCharsets.ISO_8859_1) == "conectix") return "vpc"
            }
            if (file.length() >= 0x8006L) {
                raf.seek(0x8001L)
                val magic = ByteArray(5)
                raf.readFully(magic)
                if (String(magic, StandardCharsets.ISO_8859_1) == "CD001") return "iso"
            }
        }
        return null
    }
}
