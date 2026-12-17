// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.RandomAccessFile

/**
 * The GSI side of an Android device space.
 *
 * A GSI ships system only: boot, vendor_boot and the device tree are the phone's own, and
 * Google never publishes them because they carry that phone's kernel and signing keys. So the
 * version page lists what Google actually serves, and the pairing step takes the user's own
 * boot image and checks that the two halves can live together before anything is launched.
 */
object GsiCatalog {

    /** Google's release page: the only place the zips are officially listed. */
    const val RELEASES = "https://developer.android.com/topic/generic-system-image/releases"

    data class Version(
        val api: Int,
        val name: String,
        val codename: String,
        val gsi: Boolean,
        val note: String
    )

    /**
     * 1–8 predate the GSI programme; 9 is the first release with an official image. Android 17
     * shipped its GSI on 18 June 2026 (CP2A.260605.012), so the row is real now — the same
     * 10–17 window AndVM advertises.
     */
    val versions: List<Version> = listOf(
        Version(1, "Android 1.0", "—", false, "无 GSI，只能厂商包或 QEMU"),
        Version(2, "Android 1.6", "Donut", false, "无 GSI"),
        Version(3, "Android 2.0", "Eclair", false, "无 GSI"),
        Version(4, "Android 2.3", "Gingerbread", false, "无 GSI"),
        Version(5, "Android 3.0", "Honeycomb", false, "无 GSI"),
        Version(6, "Android 4.0", "Ice Cream Sandwich", false, "无 GSI"),
        Version(7, "Android 4.4", "KitKat", false, "无 GSI"),
        Version(8, "Android 5.0", "Lollipop", false, "无 GSI"),
        Version(9, "Android 9", "Pie", true, "首个官方 GSI"),
        Version(10, "Android 10", "Q", true, "arm64 a/b"),
        Version(11, "Android 11", "R", true, "arm64 a/b"),
        Version(12, "Android 12", "S", true, "arm64 a/b"),
        Version(13, "Android 13", "T", true, "arm64 a/b"),
        Version(14, "Android 14", "U", true, "arm64 a/b"),
        Version(15, "Android 15", "V", true, "arm64 a/b"),
        Version(16, "Android 16", "Baklava", true, "arm64 a/b"),
        Version(17, "Android 17", "Cinnamon Bun", true, "arm64 a/b · CP2A.260605.012")
    )

    fun find(api: Int): Version? = versions.firstOrNull { it.api == api }

    /** Google's GKI release listing: the certified boot images GSI pairs with. */
    const val GKI = "https://source.android.com/docs/core/architecture/kernel/gki-release-builds"

    /**
     * A GSI needs a boot image, and since Android 12 that boot does not have to come from the
     * phone: Google certifies GKI boot images for exactly this pairing. The kernel line follows
     * the release (5.10 for 12, 5.15 for 13, 6.1 for 14, 6.6 for 15, 6.12 for 16, 6.18 for 17), and the zip name carries the build
     * date, which only the listing page knows — so the version page links there instead of
     * inventing a file name that would 404.
     */
    data class Gki(val api: Int, val kernel: String, val note: String)

    fun gki(api: Int): Gki? = when (api) {
        12 -> Gki(12, "5.10", "GKI certified boot 5.10")
        13 -> Gki(13, "5.15", "GKI certified boot 5.15")
        14 -> Gki(14, "6.1", "GKI certified boot 6.1")
        15 -> Gki(15, "6.6", "GKI certified boot 6.6")
        16 -> Gki(16, "6.12", "GKI certified boot 6.12")
        17 -> Gki(17, "6.18", "GKI certified boot 6.18")
        else -> null
    }

    /** Android boot image header magic, "ANDROID!" (and the vendor_boot variant). */
    fun isBootImage(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { f ->
            if (f.length() < 8) return false
            val magic = ByteArray(8)
            f.readFully(magic)
            val text = String(magic, Charsets.US_ASCII)
            text == "ANDROID!" || text.startsWith("VNDRBOOT") || text.startsWith("ANDROID")
        }
    }.getOrDefault(false)

    /**
     * A GSI is either a raw ext4 image or an Android sparse image; both start with a magic we
     * can recognise, and both are valid system halves for a pairing.
     */
    fun isSystemImage(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { f ->
            if (f.length() < 1080) return false
            val head = ByteArray(4)
            f.readFully(head)
            val sparse = (head[0].toInt() and 0xFF) == 0x3A && (head[1].toInt() and 0xFF) == 0xFF &&
                (head[2].toInt() and 0xFF) == 0x26 && (head[3].toInt() and 0xFF) == 0xED
            if (sparse) return true
            f.seek(1080)  // ext4 superblock magic 0xEF53 at offset 0x438
            val magic = ByteArray(2)
            f.readFully(magic)
            (magic[0].toInt() and 0xFF) == 0x53 && (magic[1].toInt() and 0xFF) == 0xEF
        }
    }.getOrDefault(false)

    data class Pairing(val ok: Boolean, val note: String, val dir: File?)

    /**
     * Joins the user's boot image to a GSI system image in one directory with a manifest, so
     * the boot planner has both halves under one name instead of two loose files. Nothing is
     * flashed and nothing is modified: the two files are copied as they are.
     */
    fun pair(boot: File, system: File, into: File): Pairing {
        if (!boot.isFile || boot.length() == 0L) return Pairing(false, "boot.img 不存在或为空", null)
        if (!isBootImage(boot)) return Pairing(false, "不是 Android boot 镜像：${boot.name}", null)
        if (!system.isFile || system.length() == 0L) return Pairing(false, "system 镜像不存在或为空", null)
        if (!isSystemImage(system)) return Pairing(false, "不是 ext4/稀疏 system 镜像：${system.name}", null)
        val room = into.let { if (it.exists()) it.usableSpace else 0L }
        val need = boot.length() + system.length()
        if (room in 1 until need) {
            return Pairing(false, "空间不足：需要 ${StorageGuard.gb(need)}，可用 ${StorageGuard.gb(room)}", null)
        }
        into.mkdirs()
        val bootCopy = File(into, "boot.img")
        val systemCopy = File(into, "system.img")
        runCatching {
            boot.copyTo(bootCopy, overwrite = true)
            system.copyTo(systemCopy, overwrite = true)
        }.onFailure { return Pairing(false, "复制失败：${it.message}", null) }
        File(into, "gsi.json").writeText(
            """
            {"boot":"boot.img","system":"system.img","bootBytes":${bootCopy.length()},"systemBytes":${systemCopy.length()}}
            """.trimIndent()
        )
        return Pairing(true, "已配对：boot ${StorageGuard.gb(bootCopy.length())} + system ${StorageGuard.gb(systemCopy.length())}", into)
    }
}
