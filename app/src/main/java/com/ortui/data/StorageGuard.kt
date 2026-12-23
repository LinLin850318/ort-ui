// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import java.io.File

/**
 * 空间账本：PC 虚拟机吃几十 GB，装到一半的转换文件、旧覆盖层、半截下载都要能看见、
 * 能回收。只删能证明是废料的东西（超期的 `.part` / `.tmp`、空目录）。
 */
object StorageGuard {

    data class Entry(val path: String, val bytes: Long, val removable: Boolean)

    data class Report(
        val entries: List<Entry>,
        val free: Long,
        val total: Long,
        val budget: Long,
        val removed: List<String> = emptyList()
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

    fun sizeOf(file: File): Long {
        if (!file.exists()) return 0
        if (file.isFile) return file.length()
        return file.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    }

    private fun dirs(context: Context): List<Entry> {
        val candidates = listOf(
            "镜像库" to File(context.filesDir, "library"),
            "虚拟机运行区" to File(context.filesDir, "qemu-vm"),
            "宿主桥收发" to File(context.filesDir, "bridge"),
            "分享目录" to File(context.filesDir, "share"),
            "临时区" to File(context.cacheDir, "qemu")
        )
        return candidates.filter { it.second.exists() }.map { (name, file) ->
            Entry(name, sizeOf(file), true)
        }
    }

    /** 删掉可证明的废料：超期的 .part/.tmp、空目录。 */
    fun sweep(context: Context): List<String> {
        val removed = mutableListOf<String>()
        val roots = listOf(File(context.filesDir, "library"), File(context.filesDir, "qemu-vm"), context.cacheDir)
        val now = System.currentTimeMillis()
        roots.filter { it.exists() }.forEach { root ->
            root.walkTopDown().toList().forEach { file ->
                val stale = now - file.lastModified() > 6 * 3600_000L
                if (file.isFile && stale && (file.name.endsWith(".part") || file.name.endsWith(".tmp"))) {
                    if (file.delete()) removed += file.name
                }
                if (file.isDirectory && stale && file.list()?.isEmpty() == true && file != root) {
                    if (file.delete()) removed += "${file.name}/"
                }
            }
        }
        return removed
    }

    fun report(context: Context): Report {
        val entries = dirs(context)
        val stat = android.os.StatFs(context.filesDir.absolutePath)
        return Report(entries = entries, free = stat.availableBytes, total = stat.totalBytes, budget = stat.totalBytes)
    }
}
