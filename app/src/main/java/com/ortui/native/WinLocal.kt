// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 本地 Windows 相关的东西：把手机里已有的 Windows 程序/目录搬进容器。
 *
 * 这里得说清一件事，免得界面吹过头：Android 上没有虚拟化，跑不了 Windows 内核，
 * 所以"本地 Windows 系统"落地成两件具体的事——
 *
 * 1. **本地 Windows 程序**（.exe / .zip 便携包 / 整个程序文件夹）→ 进 Wine 容器跑；
 * 2. **本地 Wine 前缀**（别的机器上装好的一整套 C:，目录里有 drive_c 或 system.reg）→
 *    原样搬进容器当它的 C 盘，省掉重装一遍。
 *
 * 三种来源都走同一个入口，认出来的类型写在 [Imported.kind] 里，界面照着说人话。
 */
object WinLocal {

    enum class Kind {
        /** 单个 exe/msi，直接跑 */
        EXE,

        /** 一堆文件（zip 解出来的或整个文件夹），里面有主程序 */
        APP,

        /** 完整的 Wine 前缀（C: 盘），里面已经有装好的软件 */
        PREFIX
    }

    data class Imported(
        val name: String,
        val dir: File,
        val kind: Kind,
        /** 主程序在 [dir] 里的相对路径；PREFIX 时为空。 */
        val mainExe: String? = null,
        val bytes: Long = 0,
        val note: String = ""
    )

    private fun inbox(context: Context): File =
        File(context.filesDir, "wine-inbox").apply { mkdirs() }

    /** 文件名里的空格、中文标点这些，进客机 shell 容易咬断，统一换掉。 */
    fun safeName(raw: String): String {
        val base = raw.substringBeforeLast('.').trim()
        val cleaned = base.map { ch ->
            if (ch.isLetterOrDigit() && ch.code < 128) ch else '_'
        }.joinToString("").trim('_')
        return cleaned.ifBlank { "winapp" }.take(28)
    }

    /** 单个 exe/msi：拷到 inbox 里。 */
    suspend fun importExe(context: Context, uri: Uri, displayName: String?): Imported =
        withContext(Dispatchers.IO) {
            val raw = (displayName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "app.exe")
            val withExt = if (raw.endsWith(".exe", true) || raw.endsWith(".msi", true)) raw else "$raw.exe"
            val dir = File(inbox(context), safeName(withExt) + "-" + System.currentTimeMillis().toString(36))
            dir.mkdirs()
            val out = File(dir, withExt.replace(' ', '_'))
            context.contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            } ?: throw IllegalStateException("读不到这个文件（权限或来源已失效）")
            val bytes = out.length()
            if (bytes < 1024) throw IllegalStateException("文件只有 $bytes 字节，不像是安装包")
            Imported(
                name = safeName(withExt),
                dir = dir,
                kind = Kind.EXE,
                mainExe = out.name,
                bytes = bytes
            )
        }

    /** zip 便携包：解到 inbox 的一个子目录里，认前缀或认主程序。 */
    suspend fun importZip(context: Context, uri: Uri, displayName: String?): Imported =
        withContext(Dispatchers.IO) {
            val raw = displayName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "winapp.zip"
            val dir = File(inbox(context), safeName(raw) + "-" + System.currentTimeMillis().toString(36))
            dir.mkdirs()
            var written = 0L
            context.contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(input.buffered()).use { zip ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val name = entry.name.replace('\\', '/')
                        if (name.split('/').any { it == ".." }) {
                            zip.closeEntry(); continue
                        }
                        val dest = File(dir, name.trimStart('/'))
                        if (entry.isDirectory) {
                            dest.mkdirs()
                        } else {
                            dest.parentFile?.mkdirs()
                            dest.outputStream().use { out ->
                                while (true) {
                                    val n = zip.read(buffer)
                                    if (n <= 0) break
                                    out.write(buffer, 0, n)
                                    written += n
                                }
                            }
                        }
                        zip.closeEntry()
                    }
                }
            } ?: throw IllegalStateException("读不到这个压缩包")
            if (written < 1024) throw IllegalStateException("压缩包里几乎没东西（$written 字节）")
            classify(safeName(raw), dir)
        }

    /** 整个文件夹（SAF 目录树）：递归拷进来。 */
    suspend fun importTree(context: Context, treeUri: Uri, displayName: String?): Imported =
        withContext(Dispatchers.IO) {
            val name = safeName(displayName ?: "winapp")
            val dir = File(inbox(context), name + "-" + System.currentTimeMillis().toString(36))
            dir.mkdirs()
            copyTree(context, treeUri, dir)
            classify(name, dir)
        }

    /** 判断这坨东西是前缀还是程序，顺便挑主程序。 */
    private fun classify(name: String, dir: File): Imported {
        val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        if (bytes < 1024) throw IllegalStateException("解出来的东西是空的")
        if (isWinePrefix(dir)) {
            return Imported(name = name, dir = dir, kind = Kind.PREFIX, bytes = bytes,
                note = "识别为 Wine 前缀（C: 盘），搬进容器后软件直接能用")
        }
        val exe = findMainExe(dir)
            ?: throw IllegalStateException("里面没找到 .exe 主程序（有安装包的话先挑 .exe 那条路）")
        return Imported(
            name = name, dir = dir, kind = Kind.APP,
            mainExe = exe.relativeTo(dir).invariantSeparatorsPath, bytes = bytes,
            note = "主程序：${exe.name}"
        )
    }

    /** Wine 前缀的判据：有 drive_c 或 system.reg，两个都是 Wine 建出来的标志物。 */
    fun isWinePrefix(dir: File): Boolean {
        if (File(dir, "drive_c").isDirectory) return true
        if (File(dir, "system.reg").isFile) return true
        // 允许"外面再套一层目录"的打包方式
        val nested = dir.listFiles()?.filter { it.isDirectory } ?: emptyList()
        return nested.any { File(it, "drive_c").isDirectory || File(it, "system.reg").isFile }
    }

    /**
     * 挑主程序：`setup/unins/crash` 这类明显不是入口的排掉，剩下的取体积最大的那个
     * （主程序几乎总比插件大），一样大就按名字短的优先。
     */
    fun findMainExe(dir: File): File? {
        val banned = listOf("setup", "install", "unins", "uninst", "crash", "update", "vc_redist", "dxsetup")
        return dir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".exe", true) }
            .filter { f -> banned.none { f.name.lowercase().startsWith(it) } }
            .sortedWith(compareByDescending<File> { it.length() }.thenBy { it.name.length })
            .firstOrNull()
            ?: dir.walkTopDown().filter { it.isFile && it.name.endsWith(".exe", true) }.firstOrNull()
    }

    /** 把导入结果搬进容器：程序进 opt/<name>，前缀进容器的 wine 目录（即客机 /opt/wine-prefix）。 */
    suspend fun placeInto(boxDir: File, imported: Imported): String = withContext(Dispatchers.IO) {
        when (imported.kind) {
            Kind.PREFIX -> {
                val target = File(boxDir, "wine")
                target.mkdirs()
                // 前缀可能在外面套了一层目录，认准含 drive_c 的那层往里拷。
                val source = if (File(imported.dir, "drive_c").isDirectory) imported.dir
                else imported.dir.listFiles()?.firstOrNull {
                    File(it, "drive_c").isDirectory || File(it, "system.reg").isFile
                } ?: imported.dir
                source.copyRecursively(target, overwrite = true)
                "yg-wine status"
            }
            Kind.EXE -> {
                val opt = File(boxDir, "opt").apply { mkdirs() }
                val dest = File(opt, imported.mainExe ?: "app.exe")
                dest.parentFile?.mkdirs()
                File(imported.dir, imported.mainExe ?: "app.exe").copyTo(dest, overwrite = true)
                "yg-wine run /opt/wine-prefix /opt/${dest.name}"
            }
            Kind.APP -> {
                val opt = File(boxDir, "opt").apply { mkdirs() }
                val destDir = File(opt, imported.name)
                destDir.deleteRecursively()
                destDir.mkdirs()
                imported.dir.copyRecursively(destDir, overwrite = true)
                val exe = imported.mainExe ?: "app.exe"
                "yg-wine run /opt/wine-prefix /opt/${imported.name}/$exe"
            }
        }
    }

    // ---- SAF 目录树递归拷贝（不依赖 documentfile 库，直接用 DocumentsContract） ----

    private fun copyTree(context: Context, treeUri: Uri, dest: File) {
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: throw IllegalStateException("这个来源不支持按文件夹选，换成 zip 也行")
        copyNode(context, treeUri, rootId, dest, 0)
    }

    private fun copyNode(context: Context, treeUri: Uri, docId: String, dest: File, depth: Int) {
        if (depth > 8) return
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val name = (cursor.getString(1) ?: "unnamed").replace('/', '_')
                val mime = cursor.getString(2).orEmpty()
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val sub = File(dest, name).apply { mkdirs() }
                    copyNode(context, treeUri, id, sub, depth + 1)
                } else {
                    val out = File(dest, name)
                    out.parentFile?.mkdirs()
                    runCatching {
                        context.contentResolver.openInputStream(
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        )?.use { input -> out.outputStream().use { o -> input.copyTo(o) } }
                    }
                }
            }
        }
    }
}
