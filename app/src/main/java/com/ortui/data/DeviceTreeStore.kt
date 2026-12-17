// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import java.io.File
import java.util.Locale

/**
 * The board's device tree — `DeviceTree.<board>.im4p`, the one member of an IPSW that builds
 * the guest's IOKit registry.
 *
 * It is not something that can be written here: Apple ships it inside the IPSW, signed with
 * the rest of the firmware. What this store does is keep the real file where iDroid looks for
 * it, name it by its board, and say which board is installed. iPhone 14's tree comes with
 * iDroid's own root; iPad Pro 2026 (j817ap) is fetched from Apple's CDN by [IpadFirmware] and
 * adopted here.
 */
object DeviceTreeStore {

    /** `DeviceTree.j817ap.im4p`: lower case, as Apple names the member. */
    fun fileName(board: String): String = "DeviceTree." + board.lowercase(Locale.US) + ".im4p"

    /** 任意成员名里的板号：`DeviceTree.j817ap.im4p` → j817ap，`DeviceTree.apple.m5.im4p` → apple.m5。 */
    fun boardOf(name: String): String? {
        val base = name.substringAfterLast('/')
        val lower = base.lowercase(Locale.US)
        if (!lower.startsWith("devicetree.") || !lower.endsWith(".im4p")) return null
        val board = base.substring("DeviceTree.".length, base.length - ".im4p".length)
        return board.lowercase(Locale.US).takeIf { it.isNotBlank() }
    }

    /**
     * 是不是设备树成员。Apple 对 M 系列 iPad 用的是 SoC 名（`DeviceTree.apple.m5.im4p`），
     * 对 A 系列是板号（`DeviceTree.j817ap.im4p`），所以不能只按板号硬匹配文件名。
     */
    fun isTree(name: String): Boolean {
        val base = name.substringAfterLast('/').lowercase(Locale.US)
        return base.startsWith("devicetree") && base.endsWith(".im4p")
    }

    /** 从一批成员名里挑设备树：优先与板号同名，否则取第一个 Tree。 */
    fun pickTree(names: List<String>, board: String): String? {
        val trees = names.filter { isTree(it) }
        if (trees.isEmpty()) return null
        val canonical = fileName(board)
        return trees.firstOrNull { it.substringAfterLast('/').equals(canonical, true) }
            ?: trees.first()
    }

    /** 目录里已经下过、但名字与板号对不上的设备树（例如 Apple 的 SoC 命名）。 */
    fun findAny(context: Context): File? = roots(context)
        .asSequence()
        .mapNotNull { dir -> dir.listFiles()?.firstOrNull { it.isFile && isTree(it.name) } }
        .firstOrNull()

    /** Where a firmware's members live: the iPad dir, then the one a folder pick filled. */
    fun roots(context: Context): List<File> = listOf(
        File(context.filesDir, "firmware-ipad"),
        File(context.filesDir, "firmware-apple")
    )

    fun find(context: Context, board: String): File? {
        if (board.isBlank()) return null
        val name = fileName(board)
        return roots(context)
            .map { File(it, name) }
            .firstOrNull { it.isFile && it.length() > 0 && magicOk(it) }
    }

    fun installed(context: Context, board: String): Boolean = find(context, board) != null

    /**
     * IMG4 wrapper: `IM4P` in the first four bytes, then the type. A file that does not start
     * with it is a partial range download or something else named alike.
     */
    fun magicOk(file: File): Boolean = runCatching {
        java.io.RandomAccessFile(file, "r").use { f ->
            if (f.length() < 8) return false
            val head = ByteArray(4)
            f.readFully(head)
            String(head, Charsets.US_ASCII) == "IM4P"
        }
    }.getOrDefault(false)

    /**
     * Takes a freshly downloaded tree, checks it is an IM4P, names it by its board and puts
     * it beside the firmware. Returns "" on success, else the reason it was not accepted.
     */
    fun adopt(context: Context, board: String, downloaded: File): String {
        if (board.isBlank()) return "这台机型没有板号，无法放置设备树"
        if (!downloaded.isFile || downloaded.length() == 0L) return "设备树下载为空"
        if (!magicOk(downloaded)) return "${downloaded.name} 不是 IM4P，可能只下载到一半"
        val into = roots(context).first().apply { mkdirs() }
        val target = File(into, fileName(board))
        if (target.isFile && target.length() == downloaded.length() && magicOk(target)) {
            return ""
        }
        val part = File(target.path + ".part")
        runCatching {
            downloaded.copyTo(part, overwrite = true)
            if (!part.renameTo(target)) error("无法写入 ${target.name}")
        }.onFailure { part.delete(); return "设备树放置失败：${it.message}" }
        return if (magicOk(target)) "" else "设备树写入后校验失败"
    }

    /** What the page shows: which board's tree is where, and how big it is. */
    fun summary(context: Context, board: String): String {
        val file = find(context, board)
        if (file != null) return "${file.name} · ${StorageGuard.gb(file.length())} · ${file.parentFile?.name}"
        val other = findAny(context)
        if (other != null) {
            return "已有 ${other.name}（板号 ${boardOf(other.name) ?: "未知"} 与 $board 不同），可点下面按板号改名"
        }
        return "未安装 ${fileName(board)}"
    }
}