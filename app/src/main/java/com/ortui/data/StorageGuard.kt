// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import java.io.File

/**
 * 空间账本：一套 rootfs 几百 MB、装软件后几个 GB，装崩的残留、半截下载都要能看见、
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
            "用户空间" to File(context.filesDir, "guest"),
            "宿主桥收发" to File(context.filesDir, "bridge"),
            "分享目录" to File(context.filesDir, "share"),
            "临时区" to File(context.cacheDir, "guest")
        )
        return candidates.filter { it.second.exists() }.map { (name, file) ->
            Entry(name, sizeOf(file), true)
        }
    }

    /**
     * 删掉可证明的废料：只动三类东西——半截安装目录、上次残留的 .trash、缓存里的过期临时文件。
     *
     * 早先按"空目录 + 6 小时"扫全树，会顺手删掉客机里的空目录（/mnt/share、/root），
     * 下次启动 PRoot 就报 -w 目录不存在。rootfs 内部一律不碰。
     */
    fun sweep(context: Context): List<String> {
        val removed = mutableListOf<String>()
        val now = System.currentTimeMillis()
        val guest = File(context.filesDir, "guest")
        guest.listFiles()?.forEach { f ->
            val stale = now - f.lastModified() > 6 * 3600_000L
            if (stale && f.isDirectory &&
                (f.name.startsWith(".staging-") || f.name.startsWith(".trash-"))
            ) {
                if (f.deleteRecursively()) removed += "${f.name}/"
            }
        }
        context.cacheDir.listFiles()?.forEach { f ->
            val stale = now - f.lastModified() > 6 * 3600_000L
            if (f.isFile && stale && (f.name.endsWith(".part") || f.name.endsWith(".tmp"))) {
                if (f.delete()) removed += f.name
            }
            if (f.isDirectory && f.name.startsWith("proot-tmp")) {
                // PRoot 的临时目录只在没有进程用它时才清：写一个探针文件确认。
                val probe = File(f, ".alive")
                if (runCatching { probe.writeText("x"); probe.delete() }.isSuccess && stale) {
                    f.listFiles()?.forEach { child ->
                        if (now - child.lastModified() > 30 * 60_000L) runCatching { child.deleteRecursively() }
                    }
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
