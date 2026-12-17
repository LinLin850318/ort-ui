// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.model

/**
 * 一条机型配置（来自 config 目录 txt 的 [device] 分段）。
 *
 * 字段值支持 `*` 通配符；未公开的参数用 `*` 表示，匹配时跳过而不是判失败。
 */
data class DeviceProfile(
    val id: String,
    val sourceFile: String,
    val vendor: String = "",
    val brand: String = "",
    val series: String = "",
    val model: String = "",
    val codename: String = "",
    val os: String = "",
    val osVersion: String = "",
    val androidApi: String = "",
    val soc: String = "",
    val fingerprint: String = "",
    val imageKeywords: List<String> = emptyList(),
    val extra: Map<String, String> = emptyMap(),
    /** What the picker shows; falls back to brand + model. Kept out of `model`, which may be a wildcard. */
    val displayName: String = ""
) {
    val title: String
        get() = displayName.ifBlank {
            listOf(brand, model).filter { it.isNotBlank() }
                .joinToString(" ").ifBlank { model.ifBlank { "未命名机型" } }
        }

    val summary: String
        get() = listOf(
            os.ifBlank { "未知系统" },
            osVersion,
            soc
        ).filter { it.isNotBlank() && it != "*" }.joinToString(" · ")

    /** 厂商族：用于选择演示日志模板。 */
    val family: String
        get() = vendor.lowercase()
}
