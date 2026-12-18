// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.model

import org.json.JSONArray
import org.json.JSONObject

enum class ImageKind(val label: String, val badge: String, val runnable: Boolean) {
    ANDROID("Android 镜像", "A", true),
    ANDROID_GSI("Android GSI", "A", true),
    ANDROID_OTA("Android OTA 包", "O", false),
    IOS("iOS 镜像", "i", false),
    OPENHARMONY("开源鸿蒙 OpenHarmony", "H", false),
    VENDOR("厂商 ROM 包", "V", true),
    LINUX("Linux 镜像", "L", true),
    WINDOWS("Windows PC 系统", "W", true),
    PC("PC 系统镜像", "P", true),
    DEMO("演示镜像", "D", true),
    UNKNOWN("未识别", "?", false);

    companion object {
        fun of(key: String): ImageKind = when (key) {
            "HARMONY" -> OPENHARMONY
            else -> entries.firstOrNull { it.name == key } ?: UNKNOWN
        }
    }
}

enum class PackageType(val label: String) {
    RECOVERY_ZIP("卡刷包"),
    FASTBOOT_PACKAGE("线刷包"),
    PAYLOAD_OTA("A/B OTA 包（payload.bin）"),
    RAW_IMAGE("单文件镜像"),
    VENDOR_ROM("厂商 ROM 包"),
    OZIP("OPPO 加密包 .ozip"),
    IPSW("iOS 固件 .ipsw"),
    APK("APK 安装包"),
    UNKNOWN("未知安装包");

    companion object {
        fun of(key: String): PackageType = entries.firstOrNull { it.name == key } ?: UNKNOWN
    }
}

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
    val packageType: String = "",
    val matchedDevice: String = "",
    val verifySummary: String = "",
    val unpacked: Boolean = false
) {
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
        put("packageType", packageType)
        put("matchedDevice", matchedDevice)
        put("verifySummary", verifySummary)
        put("unpacked", unpacked)
    }

    companion object {
        fun fromJson(o: JSONObject) = SystemImage(
            id = o.optString("id"),
            name = o.optString("name"),
            kind = ImageKind.of(o.optString("kind")),
            arch = o.optString("arch", "arm64-v8a"),
            format = o.optString("format", "zip"),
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
            packageType = o.optString("packageType"),
            matchedDevice = o.optString("matchedDevice"),
            verifySummary = o.optString("verifySummary"),
            unpacked = o.optBoolean("unpacked")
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
