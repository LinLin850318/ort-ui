// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 这台应用只跑 PC 系统：Windows、Linux、DOS 之类的整机镜像。
 * 以前那套 Android 分区 / iOS 固件 / 鸿蒙的类型一并去掉，界面上不再出现。
 */
enum class ImageKind(val label: String, val badge: String) {
    WINDOWS("Windows 系统", "W"),
    LINUX("Linux 系统", "L"),
    DOS("DOS 系统", "D"),
    PC("PC 系统镜像", "P"),
    UNKNOWN("未识别", "?");

    companion object {
        fun of(key: String): ImageKind = when (key) {
            "WINDOWS" -> WINDOWS
            "LINUX" -> LINUX
            "FREEDOS" -> DOS
            "DOS" -> DOS
            "PC" -> PC
            "OTHER" -> PC
            else -> entries.firstOrNull { it.name == key } ?: UNKNOWN
        }
    }
}

/** 介质类型：安装盘（ISO）还是可写磁盘。 */
enum class MediaType(val label: String) {
    ISO("安装盘 ISO"),
    DISK("磁盘镜像"),
    UNKNOWN("未知介质");

    companion object {
        fun of(key: String): MediaType = entries.firstOrNull { it.name == key } ?: UNKNOWN
    }
}

/**
 * 一个可启动的 PC 镜像。字段沿用旧的 JSON 结构，老索引还能读出来；
 * 新增 [memoryMb] / [cpus] / [media] 三个字段描述这台虚拟机自己的配置。
 */
data class SystemImage(
    val id: String,
    val name: String,
    val kind: ImageKind,
    val arch: String,
    val format: String,
    val sizeBytes: Long,
    val sha256: String,
    val importedAt: Long,
    val dir: String,
    val bootDisk: String,
    val files: List<String>,
    val bootable: Boolean,
    val note: String,
    val media: MediaType = MediaType.UNKNOWN,
    val memoryMb: Int = 0,
    val cpus: Int = 0,
    /** 端口转发，形如 `2222:22,8080:80`（宿主端口:客机端口）。 */
    val forwards: String = "",
    /** 显示分辨率，形如 `1280x720`；空表示跟随窗口。 */
    val resolution: String = "",
    val lastBootAt: Long = 0,
    val bootCount: Int = 0
) {
    val isIso: Boolean get() = media == MediaType.ISO

    /** `2222:22` 这类文本解析成 (宿主端口, 客机端口)。 */
    fun forwardsList(): List<Pair<Int, Int>> = forwards.split(',')
        .mapNotNull { part ->
            val bits = part.trim().split(':')
            if (bits.size != 2) return@mapNotNull null
            val host = bits[0].trim().toIntOrNull() ?: return@mapNotNull null
            val guest = bits[1].trim().toIntOrNull() ?: return@mapNotNull null
            if (host in 1..65535 && guest in 1..65535) host to guest else null
        }

    fun resolutionPair(): Pair<Int, Int>? {
        val bits = resolution.lowercase().split('x')
        if (bits.size != 2) return null
        val w = bits[0].trim().toIntOrNull() ?: return null
        val h = bits[1].trim().toIntOrNull() ?: return null
        return if (w in 320..3840 && h in 240..2160) w to h else null
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("kind", kind.name)
        put("arch", arch)
        put("format", format)
        put("size", sizeBytes)
        put("sha256", sha256)
        put("importedAt", importedAt)
        put("dir", dir)
        put("bootDisk", bootDisk)
        put("files", JSONArray(files))
        put("bootable", bootable)
        put("note", note)
        put("media", media.name)
        put("memoryMb", memoryMb)
        put("cpus", cpus)
        put("forwards", forwards)
        put("resolution", resolution)
        put("lastBootAt", lastBootAt)
        put("bootCount", bootCount)
    }

    companion object {
        fun fromJson(o: JSONObject) = SystemImage(
            id = o.optString("id"),
            name = o.optString("name"),
            kind = ImageKind.of(o.optString("kind")),
            arch = o.optString("arch", "x86_64"),
            format = o.optString("format", "qcow2"),
            sizeBytes = o.optLong("size"),
            sha256 = o.optString("sha256"),
            importedAt = o.optLong("importedAt"),
            dir = o.optString("dir"),
            bootDisk = o.optString("bootDisk"),
            files = o.optJSONArray("files")?.let { arr ->
                List(arr.length()) { arr.optString(it) }
            } ?: emptyList(),
            bootable = o.optBoolean("bootable"),
            note = o.optString("note"),
            media = MediaType.of(o.optString("media")),
            memoryMb = o.optInt("memoryMb"),
            cpus = o.optInt("cpus"),
            forwards = o.optString("forwards"),
            resolution = o.optString("resolution"),
            lastBootAt = o.optLong("lastBootAt"),
            bootCount = o.optInt("bootCount")
        )
    }
}

class RomImportException(message: String) : Exception(message)

fun human(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.size - 1) {
        value /= 1024
        unit++
    }
    return if (value >= 100 || unit == 0) "%.0f %s".format(value, units[unit])
    else "%.1f %s".format(value, units[unit])
}
