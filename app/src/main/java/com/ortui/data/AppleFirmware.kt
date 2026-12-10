package com.ortui.data

import android.content.Context
import android.net.Uri
import com.ortui.model.ApplePlatform
import dev.idroid.panel.AppleInstall
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * iPadOS / macOS firmware beyond the built-in iPhone build.
 *
 * iDroid's firmware preparation is not iPhone-specific any more: `fwprep install` takes
 * `-system`, `-cryptex| -no-cryptex` and `-devicetree`, so an iPad IPSW's own images and
 * its own board device tree can be installed. What still has to be true is that the guest
 * kernel (ikernel) knows the board — when it does not, the install and the boot fail with
 * the log line, never with a black screen.
 *
 * macOS is refused on purpose: ikernel implements the iOS user space (SpringBoard,
 * backboardd, launchd jobs); a macOS restore image needs XNU's macOS configuration,
 * DriverKit and SEP, none of which this APK contains.
 */
object AppleFirmware {

    data class Members(
        val system: String?,
        val cryptex: String?,
        val deviceTree: String?,
        val platform: ApplePlatform,
        val board: String,
        val notes: List<String>
    ) {
        val installable: Boolean get() = system != null && deviceTree != null
    }

    /** Picks the images out of an already unpacked firmware folder (no 10 GB copy needed). */
    fun detect(dir: File): Members {
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        val dmgs = files.filter { it.name.lowercase(Locale.US).endsWith(".dmg.aea") }
            .sortedByDescending { it.length() }
        val trees = files.filter { it.name.startsWith("DeviceTree") && it.name.endsWith(".im4p") }
        val system = dmgs.firstOrNull()
        val cryptex = dmgs.getOrNull(1)
        val tree = trees.firstOrNull()
        val board = tree?.name?.removePrefix("DeviceTree.")?.removeSuffix(".im4p").orEmpty()
        val platform = when {
            board.startsWith("t8") || board.startsWith("t9") -> ApplePlatform.IPADOS
            else -> if (trees.any { it.name.contains("mac", true) }) ApplePlatform.MACOS else ApplePlatform.IPADOS
        }
        val notes = buildList {
            if (system == null) add("没有 .dmg.aea 系统卷：请选择已解包的固件目录")
            if (dmgs.size < 2) add("只有一个 .dmg.aea，按无 cryptex 处理")
            if (tree == null) add("没有 DeviceTree.*.im4p：无法生成该机型的 IOKit 注册表")
        }
        return Members(system?.name, cryptex?.name, tree?.name, platform, board, notes)
    }

    /** Copies the picked folder's members next to iDroid's firmware, then installs them. */
    fun installFromDirectory(context: Context, tree: Uri): String {
        val dir = Export.copyTree(context, tree) ?: return "无法读取所选目录"
        val members = detect(dir)
        if (!members.installable) return members.notes.joinToString("；").ifBlank { "固件不完整" }
        if (members.platform == ApplePlatform.MACOS) return macRefusal()
        val result = AppleInstall.install(
            context, dir, members.system, members.cryptex, members.deviceTree, members.cryptex == null
        )
        return buildString {
            append(result.message)
            if (result.ok) {
                append("\n机型板号 ").append(if (members.board.isBlank()) "未知" else members.board)
                append("；内核是否支持该板号由第一次启动的 ikernel 日志决定")
            }
        }
    }

    /**
     * Installs an iPadOS firmware that was downloaded by [IpadFirmware] into [dir]. The member
     * names are whatever Apple shipped, so they are chosen by shape, not by the iPhone names.
     */
    fun installDownloaded(context: Context, dir: File): String {
        if (!dir.isDirectory) return "固件目录不存在"
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        val dmgs = files.filter { it.name.endsWith(".dmg.aea") }.sortedByDescending { it.length() }
        val tree = files.firstOrNull { it.name.contains("DeviceTree") && it.name.endsWith(".im4p") }
            ?: files.firstOrNull { it.name.endsWith(".im4p") }
        if (dmgs.isEmpty()) return "缺少系统卷镜像（System .dmg.aea）"
        if (tree == null) return "缺少该机型的 DeviceTree（.im4p），无法生成 IOKit 注册表"
        val system = dmgs.first().name
        val cryptex = dmgs.getOrNull(1)?.name
        val result = AppleInstall.install(context, dir, system, cryptex, tree.name, cryptex == null)
        return buildString {
            append(result.message)
            if (result.ok) append("\n设备树 ").append(tree.name)
        }
    }

    fun macRefusal(): String =
        "macOS 需要 Apple Silicon 恢复镜像 + XNU 的 macOS 配置 + DriverKit/SEP，本包的 iDroid 只实现 iOS 用户空间（SpringBoard/backboardd/launchd），" +
            "因此拒绝安装而不是装出一个不能启动的根目录。iPadOS 走同一套 fwprep，只需对应的 iPad 设备树；" +
            "macOS 程序可走 Darling 兼容层，在自研 Linux 用户空间里运行，不依赖 DriverKit/SEP。"

    /** Copies the picked folder's members; a plain DocumentsContract walk, no extra library. */
    private object Export {
        private val WANT = listOf(".dmg.aea", ".im4p", ".plist", ".dmg")

        fun copyTree(context: Context, tree: Uri): File? = runCatching {
            val resolver = context.contentResolver
            val rootDoc = android.provider.DocumentsContract.getTreeDocumentId(tree)
            val out = File(context.filesDir, "firmware-apple").apply { deleteRecursively(); mkdirs() }

            fun children(docId: String): List<Triple<String, String, Boolean>> {
                val uri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
                val result = mutableListOf<Triple<String, String, Boolean>>()
                resolver.query(
                    uri,
                    arrayOf(
                        android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
                    ),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val mime = c.getString(2).orEmpty()
                        result += Triple(c.getString(0), c.getString(1).orEmpty(), mime == "vnd.android.document/directory")
                    }
                }
                return result
            }

            fun walk(docId: String, into: File) {
                children(docId).forEach { (id, name, dir) ->
                    if (dir) {
                        val sub = File(into, name).apply { mkdirs() }
                        walk(id, sub)
                    } else if (WANT.any { name.lowercase(Locale.US).endsWith(it) }) {
                        val uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        resolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(File(into, name)).use { output -> input.copyTo(output, 1 shl 20) }
                        }
                    }
                }
            }
            walk(rootDoc, out)
            out
        }.getOrNull()
    }
}
