// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import java.io.File

/**
 * Pure Google GSI packages ship `system.img` only: no `boot.img`, therefore no launch
 * entry. On a rooted host the real way to make that image attemptable is to read the
 * host's own boot partition (kernel + ramdisk) into the image directory. This runs only
 * through `su`, says exactly why when it cannot, and never fabricates a boot image.
 */
object RootBootExtractor {
    data class Result(val file: File?, val message: String)

    private val CANDIDATES = listOf(
        "/dev/block/by-name/boot",
        "/dev/block/by-name/boot_a",
        "/dev/block/by-name/boot_b",
        "/dev/block/bootdevice/by-name/boot",
        "/dev/block/platform/bootdevice/by-name/boot",
        "/dev/block/platform/soc/1d84000.ufshc/by-name/boot"
    )

    fun extract(context: Context, dir: File): Result {
        dir.mkdirs()
        val probe = run("id")
        if (probe == null || !probe.contains("uid=0")) {
            return Result(null, "没有可用的 Root：请先在系统中授权 Root，或导入带 boot.img 的完整包。")
        }
        val target = File(dir, "boot-host.img")
        target.delete()
        for (path in CANDIDATES) {
            val exists = run("[ -b $path ] && echo yes || echo no")?.trim() == "yes"
            if (!exists) continue
            val dd = run("dd if=$path of=${target.absolutePath} bs=4096 2>&1")
            if (target.isFile && target.length() > 0 && BootImage.isBootImage(target)) {
                return Result(target, "已从 $path 提取 ${target.length() / 1024} KB boot.img")
            }
            val tail = dd?.lineSequence()?.lastOrNull { it.isNotBlank() }?.take(120).orEmpty()
            return Result(null, "读取 $path 失败：${tail.ifBlank { "dd 未产出有效的 boot 头" }}")
        }
        return Result(null, "没有找到本机 boot 分区；请确认设备使用标准 A/B 或 by-name 分区，或导入完整包。")
    }

    private fun run(command: String): String? = try {
        val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(40, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroy()
            null
        } else out
    } catch (e: Exception) {
        null
    }
}
