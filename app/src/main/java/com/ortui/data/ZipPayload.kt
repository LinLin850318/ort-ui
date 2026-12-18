// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File

/**
 * 卡刷包里的 payload.bin 通常是 stored（不压缩）存放的：它在 zip 里就是一段连续字节。
 * 这种情况下解包器可以按偏移直接读，省掉「先把 11 GB 复制到工作目录」这一步——
 * 手机上既省时间也省十几 GB 空间。压缩存储的包没有这个便利，仍走复制。
 */
object ZipPayload {

    /** 返回 payload.bin 在 zip 文件里的绝对偏移与长度；不是 stored 或解析失败时返回 null。 */
    fun storedOffset(archive: File, name: String): Pair<Long, Long>? = runCatching {
        org.apache.commons.compress.archivers.zip.ZipFile.builder().setFile(archive).get().use { zf ->
            val entry = zf.getEntry(name) ?: return@use null
            if (entry.method != java.util.zip.ZipEntry.STORED) return@use null
            val offset = entry.dataOffset
            if (offset <= 0 || entry.size <= 0) null else offset to entry.size
        }
    }.getOrNull()
}