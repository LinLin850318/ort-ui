package com.ortui.model

import org.json.JSONArray
import org.json.JSONObject

enum class ImageKind(val label: String, val badge: String, val runnable: Boolean) {
    ANDROID("Android 镜像", "A", true),
    ANDROID_GSI("Android GSI", "A", true),
    ANDROID_OTA("Android OTA 包", "O", false),
    IOS("iOS 镜像", "i", false),
    HARMONY("HarmonyOS 镜像", "H", false),
    VENDOR("厂商 ROM 卡刷包", "V", false),
    LINUX("Linux 镜像", "L", true),
    DEMO("演示镜像", "D", true),
    UNKNOWN("未识别", "?", false);

    companion object {
        fun of(key: String): ImageKind = entries.firstOrNull { it.name == key } ?: UNKNOWN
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
    val note: String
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
            note = o.optString("note")
        )
    }
}

class RomImportException(message: String) : Exception(message)
