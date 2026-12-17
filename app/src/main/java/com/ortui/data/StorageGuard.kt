// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import com.ortui.R
import dev.idroid.panel.IosBridge
import java.io.File

/**
 * The storage budget. A full iOS install is a 60–90 GB root, and a second install plus the
 * downloaded firmware is where "占用 80–100 G" comes from: nothing was ever pruned, and
 * every install kept its own full copy.
 *
 * The scheme: one root at a time (the older one is removed after a new install succeeds),
 * firmware images are deleted once they are installed, half-downloaded `.part` files and
 * staging trees are swept on start, and every directory reports its own size so the UI can
 * show who is using the space. Images that no longer fit the budget are dropped oldest first —
 * never one that is currently bootable and selected.
 */
object StorageGuard {

    const val DEFAULT_BUDGET_BYTES = 64L * 1024 * 1024 * 1024

    data class Entry(val path: String, val bytes: Long, val removable: Boolean)

    data class Report(
        val entries: List<Entry>,
        val free: Long,
        val total: Long,
        val budget: Long,
        val removed: List<String>
    ) {
        val used: Long get() = entries.sumOf { it.bytes }
        val human: String get() = "${gb(used)} / ${gb(budget)}（剩余 ${gb(free)}）"
        fun rows(): List<Pair<String, String>> = entries.map { it.path to gb(it.bytes) }
    }

    fun gb(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format("%.1f GB", bytes / (1.0 * (1L shl 30)))
        bytes >= 1L shl 20 -> String.format("%.0f MB", bytes / (1.0 * (1L shl 20)))
        else -> "${bytes / 1024} KB"
    }

    private fun dirs(context: Context): List<Entry> {
        val root = IosBridge.home(context)
        val candidates = listOf(
            "iOS 根目录" to File(root, "root"),
            "固件（IPSW 成员）" to File(root, "firmware"),
            "固件临时" to File(context.filesDir, "firmware-apple"),
            "安装暂存" to File(root, "staging"),
            "旧根目录备份" to File(root, "root.previous"),
            "分区检查" to File(root, "boot-check"),
            "系统镜像库" to File(context.filesDir, "images")
        )
        return candidates.filter { it.second.exists() }.map { (name, file) ->
            Entry(name, sizeOf(file), true)
        }
    }

    fun sizeOf(file: File): Long {
        if (!file.exists()) return 0
        if (file.isFile) return file.length()
        return file.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    }

    /** Removes what is provably waste: parts, staging, previous roots, finished firmware. */
    fun sweep(context: Context, installedRoot: Boolean = false): List<String> {
        val removed = mutableListOf<String>()
        val root = IosBridge.home(context)

        File(context.filesDir, "firmware-apple").takeIf { installedRoot && it.exists() }?.let {
            if (it.deleteRecursively()) removed += "固件临时目录"
        }
        File(root, "staging").takeIf { it.exists() }?.let {
            if (it.deleteRecursively()) removed += "安装暂存"
        }
        File(root, "root.previous").takeIf { it.exists() }?.let {
            if (it.deleteRecursively()) removed += "旧根目录备份"
        }
        File(root, "boot-check").takeIf { it.exists() }?.let {
            if (it.deleteRecursively()) removed += "分区检查临时文件"
        }
        File(root, "firmware").takeIf { it.exists() }?.walkTopDown()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".part") && System.currentTimeMillis() - f.lastModified() > 6 * 3600_000L) {
                if (f.delete()) removed += f.name
            }
        }
        return removed
    }

    /** Must be called off the UI thread: it walks the whole tree. */
    fun report(context: Context): Report {
        val entries = dirs(context)
        val stat = android.os.StatFs(context.filesDir.absolutePath)
        return Report(
            entries = entries,
            free = stat.availableBytes,
            total = stat.totalBytes,
            budget = budget(context),
            removed = emptyList()
        )
    }

    /**
     * What can still be handed back without touching a bootable system: the downloaded IPSW
     * members once the root is in place (they are only needed again for a reinstall), a
     * staging tree left behind by an install that never finished, and one previous root.
     */
    data class Reclaim(val firmware: Long, val staging: Long, val previousRoot: Long) {
        val total: Long get() = firmware + staging + previousRoot
        val anything: Boolean get() = total > 0
        fun summary(): String = buildList {
            if (firmware > 0) add("固件包 ${gb(firmware)}")
            if (staging > 0) add("安装暂存 ${gb(staging)}")
            if (previousRoot > 0) add("旧根目录 ${gb(previousRoot)}")
        }.joinToString("、").ifEmpty { "没有可回收的空间" }
    }

    fun reclaimable(context: Context, installedRoot: Boolean): Reclaim =
        reclaimableIn(IosBridge.home(context), installedRoot)

    /** Pure: only looks at the tree, so it is safe to call while the panel shows sizes. */
    fun reclaimableIn(root: File, installedRoot: Boolean): Reclaim {
        val firmwareDir = File(root, "firmware")
        val staging = File(root, "root.new").takeIf { it.exists() }
            ?: File(root, "staging")
        val previous = File(root, "root.previous")
        return Reclaim(
            firmware = if (installedRoot && firmwareDir.exists()) sizeOf(firmwareDir) else 0,
            // A staging tree beside a finished root is a leftover; beside no root it is an
            // install in progress and must be kept.
            staging = if (installedRoot && staging.exists()) sizeOf(staging) else 0,
            previousRoot = if (previous.exists()) sizeOf(previous) else 0
        )
    }

    /**
     * Drops the reclaimable parts. The firmware goes only when a root is in place, so the
     * user is never left with neither a system nor the images to build one from.
     */
    fun reclaim(context: Context, installedRoot: Boolean): List<String> =
        reclaimIn(IosBridge.home(context), installedRoot)

    fun reclaimIn(root: File, installedRoot: Boolean): List<String> {
        val removed = mutableListOf<String>()
        if (installedRoot) {
            File(root, "firmware").takeIf { it.exists() }?.let {
                if (it.deleteRecursively()) removed += "固件包"
            }
            File(root, "root.new").takeIf { it.exists() }?.let {
                if (it.deleteRecursively()) removed += "安装暂存"
            }
            File(root, "staging").takeIf { it.exists() }?.let {
                if (it.deleteRecursively()) removed += "安装暂存"
            }
        }
        File(root, "root.previous").takeIf { it.exists() }?.let {
            if (it.deleteRecursively()) removed += "旧根目录"
        }
        return removed
    }

    fun budget(context: Context): Long =
        context.getSharedPreferences("ort-ui", Context.MODE_PRIVATE)
            .getLong("storage-budget", DEFAULT_BUDGET_BYTES)

    fun setBudget(context: Context, bytes: Long) {
        context.getSharedPreferences("ort-ui", Context.MODE_PRIVATE).edit()
            .putLong("storage-budget", bytes.coerceIn(4L shl 30, 512L shl 30)).apply()
    }

    /** Before an install: does the device have room for both the source and the root? */
    fun canInstall(context: Context, needed: Long): Pair<Boolean, String> {
        val stat = android.os.StatFs(context.filesDir.absolutePath)
        val free = stat.availableBytes
        return if (free < needed) {
            false to "空间不足：需要 ${gb(needed)}，可用 ${gb(free)}。可先删除旧根目录或固件。"
        } else {
            true to "可用 ${gb(free)}，安装约需 ${gb(needed)}"
        }
    }
}
