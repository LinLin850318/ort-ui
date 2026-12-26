// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * 解 tar.gz 的 rootfs 包。
 *
 * 为什么自己写：Android 上没有 tar 可调（busybox 在 rootfs 里，正是我们还没解开的东西），
 * 引一个 tar 库只为 500 个文件不值。这里只支持 ustar/GNU 长名两种头，Alpine、Debian 的
 * minirootfs 都用它们。符号链接必须真建（/bin/sh → busybox 这种），否则 shell 起不来。
 */
object TarExtractor {

    /**
     * @param oci OCI/Docker 镜像层语义：层里带 `.wh.` 白化（whiteout）条目，表示"删掉下层
     *   的同名文件"。镜像是一层层叠出来的，不做这一步，删掉的文件会从旧层里复活——deepin、
     *   openKylin 这类整包镜像都会踩到。普通 rootfs 包没有这种条目，传 false 即可。
     */
    fun extractGz(
        input: InputStream,
        target: File,
        oci: Boolean = false,
        onProgress: (Int) -> Unit = {}
    ) {
        GZIPInputStream(input, 64 * 1024).use { gz -> extract(gz, target, oci, onProgress) }
    }

    fun extract(
        stream: InputStream,
        target: File,
        oci: Boolean = false,
        onProgress: (Int) -> Unit = {}
    ) {
        target.mkdirs()
        val header = ByteArray(512)
        var longName: String? = null
        // PAX 扩展头（type 'x'）里的真名，长路径 / 非 ASCII 名（中文 locale 文件）都靠它。
        var paxName: String? = null
        var count = 0
        // 见到全零块 = tar 正常收尾。没见到就走完输入流，说明包被截断了（下载断流、
        // 缓存里留了半个文件都长这样）。以前这里默默返回，解出来的系统"能装上、啥都跑不了"，
        // 现在一律报错，让调用方换镜像/重下。
        var sawEnd = false
        // 硬链接的目标可能排在后面，先记下来，全部解完再补。
        val pendingLinks = mutableListOf<Pair<File, File>>()
        while (true) {
            val read = readFully(stream, header)
            if (read == 0) break
            if (read < 512) break
            if (header.all { it == 0.toByte() }) { sawEnd = true; break }
            val name = paxName ?: longName ?: readName(header)
            longName = null
            paxName = null
            val type = header[156].toInt().toChar()
            val size = readOctal(header, 124, 12)
            if (type == 'x' || type == 'X') {
                // PAX 扩展头：内容是若干 "<len> key=value\n"，只需要 path。
                if (size in 1..(1024 * 1024)) {
                    val bytes = ByteArray(size.toInt())
                    readFully(stream, bytes)
                    paxName = parsePaxPath(bytes)
                } else {
                    skipExactly(stream, size)
                }
                skipPadding(stream, size)
                continue
            }
            if (type == 'g') { // PAX 全局头，对解包没有用处
                skipExactly(stream, size); skipPadding(stream, size); continue
            }
            if (type == 'L') {
                // GNU 长文件名：内容就是下一段的真名。
                val bytes = ByteArray(size.toInt())
                if (size > 0) readFully(stream, bytes)
                longName = bytes.toString(Charsets.UTF_8).trimEnd('\u0000')
                skipPadding(stream, size)
                continue
            }
            // 防路径穿越：绝对路径剥掉前导斜杠，带 .. 的条目直接跳过。
            val clean = name.trimStart('.', '/')
            if (clean.split('/').any { it == ".." }) {
                skipExactly(stream, size); skipPadding(stream, size); continue
            }
            if (clean.isNotEmpty()) {
                if (oci && handleWhiteout(target, clean, stream, size)) continue
                val dest = File(target, clean)
                when (type) {
                    '5' -> {
                        dest.mkdirs()
                        // 目录也要给权限：tar 里的 0755 不落盘的话，proot 进不去子目录，
                        // 表现成"每条命令都没有输出"。
                        runCatching { Os.chmod(dest.absolutePath, 0x1ED) }
                    }
                    '2' -> {
                        dest.parentFile?.mkdirs()
                        runCatching { dest.delete() }
                        runCatching { Os.symlink(nameOfLink(header), dest.absolutePath) }
                    }
                    '1' -> {
                        // 硬链接：目标可能还没解开，退化成复制（真硬链接要建普通文件链接需要 root）。
                        // 复制**必须带权限**：Alpine 的 /bin/sh 就是 /bin/busybox 的硬链接，
                        // 复制出来的副本默认 0644，PRoot 一 exec 就是 "Permission denied"——
                        // 整套系统"装上了但按什么都没反应"就是从这里来的。
                        dest.parentFile?.mkdirs()
                        val source = File(target, nameOfLink(header).trimStart('.', '/'))
                        val copied = runCatching { copyWithMode(source, dest) }.isSuccess
                        if (!copied) pendingLinks += source to dest
                        skipPadding(stream, size)
                        continue
                    }
                    '0', '\u0000', '7' -> {
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { out -> copyExactly(stream, out, size) }
                        // 权限位照搬（rootfs 里 /bin/busybox 要是 0755，proot 才不报错）。
                        val mode = readOctal(header, 100, 8).toInt() and 0x1FF
                        if (mode > 0) runCatching { Os.chmod(dest.absolutePath, mode) }
                        count++
                        if (count % 25 == 0) onProgress(count)
                        skipPadding(stream, size)
                        continue
                    }
                }
            }
            skipExactly(stream, size)
            skipPadding(stream, size)
        }
        pendingLinks.forEach { (source, dest) ->
            if (!dest.exists()) runCatching { copyWithMode(source, dest) }
        }
        // 兜底：把 bin/sbin/usr/bin/usr/sbin 里的 ELF 一律补回 0755。
        // 丢执行位的路径不止硬链一条（老版本解包、导入的第三方 rootfs、Android 存储层），
        // 这是最后一道保险，代价是几百次 stat。
        runCatching { fixExecBits(target) }
        if (!sawEnd) {
            throw java.io.IOException("tar 包不完整：没有结束块（下载被截断，已解出 $count 个文件）")
        }
        onProgress(-1)
    }

    /**
     * 处理一个 `.wh.` 白化条目：`.wh..wh..opq` 表示"这一层整个目录重置"（下层内容全清），
     * `.wh.<name>` 表示"删掉下层里的 <name>"。返回 true 表示这条已经消费掉。
     */
    private fun handleWhiteout(target: File, clean: String, stream: InputStream, size: Long): Boolean {
        val base = clean.substringAfterLast('/')
        if (!base.startsWith(".wh.")) return false
        val parent = clean.substringBeforeLast('/', "")
        val parentDir = if (parent.isEmpty()) target else File(target, parent)
        when (base) {
            ".wh..wh..opq" -> parentDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            else -> runCatching { File(parentDir, base.removePrefix(".wh.")).deleteRecursively() }
        }
        skipExactly(stream, size)
        skipPadding(stream, size)
        return true
    }

    /** 复制并继承源文件权限；源和目标都是 0755 的二进制才可能被执行。 */
    private fun copyWithMode(source: File, dest: File) {
        source.copyTo(dest, overwrite = true)
        val mode = runCatching { Os.stat(source.absolutePath).st_mode and 0x1FF }.getOrDefault(0)
        runCatching { Os.chmod(dest.absolutePath, if (mode == 0) 0x1ED else mode) }
    }

    private val EXEC_DIRS = listOf("bin", "sbin", "usr/bin", "usr/sbin", "lib", "usr/lib", "usr/local/bin", "usr/local/sbin")

    /** 把可执行目录里的 ELF 补成 0755，目录本身补成 0755。幂等。 */
    fun fixExecBits(root: File) {
        EXEC_DIRS.forEach { rel ->
            val d = File(root, rel)
            if (!d.isDirectory) return@forEach
            runCatching { Os.chmod(d.absolutePath, 0x1ED) }
            val kids = d.listFiles() ?: return@forEach
            for (f in kids) {
                if (!f.isFile) continue
                val mode = runCatching { Os.stat(f.absolutePath).st_mode and 0x1FF }.getOrDefault(0)
                if (mode and 0x40 != 0) continue     // 已经有属主执行位
                if (!isElf(f)) continue
                runCatching { Os.chmod(f.absolutePath, 0x1ED) }
            }
        }
    }

    private fun isElf(f: File): Boolean = runCatching {
        f.inputStream().use { input ->
            val head = ByteArray(4)
            if (input.read(head) != 4) return@runCatching false
            head[0] == 0x7f.toByte() && head[1] == 'E'.code.toByte() &&
                head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte()
        }
    }.getOrDefault(false)

    private fun parsePaxPath(bytes: ByteArray): String? {
        val text = bytes.toString(Charsets.UTF_8)
        for (line in text.split('\n')) {
            // 每条是 "<记录长度> path=值"
            val rec = line.substringAfter(' ', line)
            if (rec.startsWith("path=")) return rec.removePrefix("path=")
        }
        return null
    }

    private fun nameOfLink(header: ByteArray): String =
        String(header, 157, 100, Charsets.UTF_8).trimEnd('\u0000')

    private fun readName(header: ByteArray): String {
        val prefix = String(header, 345, 155, Charsets.UTF_8).trimEnd('\u0000')
        val name = String(header, 0, 100, Charsets.UTF_8).trimEnd('\u0000')
        return if (prefix.isBlank()) name else "$prefix/$name"
    }

    private fun readOctal(header: ByteArray, offset: Int, length: Int): Long {
        var value = 0L
        for (i in 0 until length) {
            val c = header[offset + i].toInt() and 0xFF
            if (c == 0 || c == ' '.code) continue
            if (c < '0'.code || c > '7'.code) continue
            value = value * 8 + (c - '0'.code)
        }
        return value
    }

    private fun copyExactly(stream: InputStream, out: FileOutputStream, size: Long) {
        val buffer = ByteArray(64 * 1024)
        var left = size
        while (left > 0) {
            val n = stream.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n <= 0) break
            out.write(buffer, 0, n)
            left -= n
        }
        out.flush()
    }

    private fun skipExactly(stream: InputStream, size: Long) {
        var left = size
        val buffer = ByteArray(8 * 1024)
        while (left > 0) {
            val n = stream.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n <= 0) break
            left -= n
        }
    }

    private fun skipPadding(stream: InputStream, size: Long) {
        val pad = (512 - (size % 512)) % 512
        if (pad > 0) skipExactly(stream, pad)
    }

    private fun readFully(stream: InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val n = stream.read(buffer, offset, buffer.size - offset)
            if (n <= 0) break
            offset += n
        }
        return offset
    }
}
