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

    fun extractGz(input: InputStream, target: File, onProgress: (Int) -> Unit = {}) {
        GZIPInputStream(input, 64 * 1024).use { gz -> extract(gz, target, onProgress) }
    }

    fun extract(stream: InputStream, target: File, onProgress: (Int) -> Unit = {}) {
        target.mkdirs()
        val header = ByteArray(512)
        var longName: String? = null
        var count = 0
        // 硬链接的目标可能排在后面，先记下来，全部解完再补。
        val pendingLinks = mutableListOf<Pair<File, File>>()
        while (true) {
            val read = readFully(stream, header)
            if (read < 512 || header.all { it == 0.toByte() }) break
            val name = longName ?: readName(header)
            longName = null
            val type = header[156].toInt().toChar()
            val size = readOctal(header, 124, 12)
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
                val dest = File(target, clean)
                when (type) {
                    '5' -> dest.mkdirs()
                    '2' -> {
                        dest.parentFile?.mkdirs()
                        runCatching { dest.delete() }
                        runCatching { Os.symlink(nameOfLink(header), dest.absolutePath) }
                    }
                    '1' -> {
                        // 硬链接：目标可能还没解开，退化成复制（真硬链接要 root 才能建普通文件链接）。
                        dest.parentFile?.mkdirs()
                        val source = File(target, nameOfLink(header).trimStart('.', '/'))
                        if (!runCatching { source.copyTo(dest, overwrite = true) }.isSuccess) {
                            pendingLinks += source to dest
                        }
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
            if (!dest.exists()) runCatching { source.copyTo(dest, overwrite = true) }
        }
        onProgress(-1)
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
