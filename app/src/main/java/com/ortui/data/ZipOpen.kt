// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.IOException
import java.nio.charset.Charset
import java.util.zip.ZipFile

/**
 * Vendor packages are not always UTF-8.
 *
 * A Chinese card-flashing ROM often stores entry names in GBK while the zip's general-purpose
 * flag does not say so; `ZipFile` then throws `IllegalArgumentException: MALFORMED` while the
 * entries are enumerated, which surfaced as "导入失败" with no explanation. Trying UTF-8, GBK
 * and Cp437 in turn opens both kinds, and the caller never has to know which one it got.
 */
object ZipOpen {

    private val charsets = listOf(Charsets.UTF_8, Charset.forName("GBK"), Charset.forName("Cp437"))

    fun open(file: File): ZipFile {
        var last: Throwable? = null
        for (charset in charsets) {
            val zip = runCatching { ZipFile(file, charset) }.getOrElse {
                last = it
                continue
            }
            val readable = runCatching {
                val entries = zip.entries()
                while (entries.hasMoreElements()) entries.nextElement().name
            }
            if (readable.isSuccess) return zip
            last = readable.exceptionOrNull()
            runCatching { zip.close() }
        }
        throw IOException("ZIP 条目名编码无法识别：${last?.message ?: "未知"}", last)
    }
}
