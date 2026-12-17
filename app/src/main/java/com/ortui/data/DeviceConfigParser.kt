// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import com.ortui.model.DeviceProfile

/**
 * ini 风格配置解析器：`[device]` 分段、`key=value`、`#`/`;` 注释。
 *
 * 健壮性约定：未知字段忽略（保留在 extra 中），坏行跳过，缺少可选字段不影响整条记录。
 */
object DeviceConfigParser {

    private val KNOWN_KEYS = setOf(
        "vendor", "brand", "series", "model", "codename", "os", "os_version",
        "android_api", "soc", "fingerprint", "image_keywords"
    )

    fun parse(text: String, source: String): List<DeviceProfile> {
        val result = mutableListOf<DeviceProfile>()
        var current: MutableMap<String, String>? = null
        var index = 0

        fun flush() {
            val map = current ?: return
            current = null
            if (map.isEmpty()) return
            val vendor = map["vendor"].orEmpty()
            val model = map["model"].orEmpty()
            val brand = map["brand"].orEmpty()
            if (vendor.isBlank() && model.isBlank() && brand.isBlank()) return
            index++
            result += DeviceProfile(
                id = "$source#$index",
                sourceFile = source,
                vendor = vendor,
                brand = brand,
                series = map["series"].orEmpty(),
                model = model,
                codename = map["codename"].orEmpty(),
                os = map["os"].orEmpty(),
                osVersion = map["os_version"].orEmpty(),
                androidApi = map["android_api"].orEmpty(),
                soc = map["soc"].orEmpty(),
                fingerprint = map["fingerprint"].orEmpty(),
                imageKeywords = map["image_keywords"].orEmpty()
                    .split(',', ';')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() },
                extra = map.filterKeys { it !in KNOWN_KEYS }
            )
        }

        text.removePrefix("\uFEFF").lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.isEmpty() || line.startsWith("#") || line.startsWith(";") -> Unit
                line.startsWith("[") && line.endsWith("]") -> {
                    flush()
                    val section = line.substring(1, line.length - 1).trim().lowercase()
                    if (section == "device") current = mutableMapOf()
                }
                else -> {
                    val map = current ?: return@forEach
                    val eq = line.indexOf('=')
                    if (eq <= 0) return@forEach
                    val key = line.substring(0, eq).trim().lowercase()
                    val value = line.substring(eq + 1).trim()
                    if (key.isNotEmpty()) map[key] = value
                }
            }
        }
        flush()
        return result
    }
}
