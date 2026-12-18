// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * 把几十万字节的设备树另存一份到系统「下载」目录。
 *
 * 应用自己的固件目录在 filesDir 里，文件管理器看不到；用户会照着按钮文案去下载目录找
 * `DeviceTree.*.im4p`，找不到就认为没下成。这里用 MediaStore 落一份到 Download/ORT-UI，
 * 文件名保持 Apple 原始命名。失败不抛异常，只是没有这一份副本。
 */
object PublicDownloads {

    private val RELATIVE = "${Environment.DIRECTORY_DOWNLOADS}/ORT-UI"

    /** 返回展示用的相对路径（如 Download/ORT-UI/DeviceTree.apple.m5.im4p），失败返回 null。 */
    fun export(context: Context, file: File): String? {
        if (!file.isFile || file.length() == 0L) return null
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, RELATIVE)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: run {
                    resolver.delete(uri, null, null)
                    return null
                }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "$RELATIVE/${file.name}"
        }.getOrNull()
    }
}
