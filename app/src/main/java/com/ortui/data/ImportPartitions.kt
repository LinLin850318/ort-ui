// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.util.Locale

/**
 * 导入向导用的分区清单：把包内条目变成「能不能勾、默认勾不勾」的一行行，
 * 并负责把勾选结果折成解包器认的分区键。纯函数，单测覆盖。
 */
object ImportPartitions {

    /** 固定顺序：启动链在前，用户数据在中，私有固件在最后。 */
    private val ORDER = listOf(
        "boot", "init_boot", "vendor_boot", "dtbo", "vbmeta",
        "super", "system", "system_ext", "vendor", "product", "odm", "mi_ext",
        "userdata", "metadata", "cache",
        "recovery", "modem", "mdtp", "tz", "xbl", "aop", "bluetooth", "dsp", "hyp", "abl", "devcfg", "keymaster"
    )

    /** 缺了这些，虚拟机基本起不来；勾掉会提示，但不拦。 */
    private val BOOT_CRITICAL = setOf("boot", "init_boot", "system", "super")

    data class Choice(
        val key: String,
        val label: String,
        val sizeLabel: String,
        val critical: Boolean,
        val optional: Boolean,
        val selected: Boolean
    )

    /** 分区键：去目录、去扩展名、去 A/B 槽位后缀，统一小写。 */
    fun key(entryName: String): String {
        val base = entryName.substringAfterLast('/').substringBeforeLast('.').lowercase(Locale.US)
        return base
            .removeSuffix("_ab")
            .removeSuffix("_a")
            .removeSuffix("_b")
            .ifBlank { base }
    }

    /**
     * payload 包用这个：分区名和大小都来自 manifest，所以向导能逐个列出、逐个勾，
     * 而不是只给一行「全部系统分区」。勾掉的分区在解包时真的不解。
     */
    fun fromPayload(parts: List<PayloadExtractor.PartitionInfo>): List<Choice> =
        parts.mapNotNull { part ->
            val k = key(part.name)
            if (k.isBlank()) return@mapNotNull null
            val optional = PayloadExtractor.isOptional(part.name)
            Choice(
                key = k,
                label = displayName(k),
                sizeLabel = if (part.size > 0) com.ortui.model.human(part.size) else "—",
                critical = k in BOOT_CRITICAL || k == "super",
                optional = optional,
                selected = !optional
            )
        }.sortedWith(compareBy({ rank(it.key) }, { it.key }))

    private fun rank(key: String): Int = ORDER.indexOf(key).let { if (it < 0) ORDER.size else it }

    /** 分区名对人话：my_product 这类厂商变体保留原名，但常见的给个括号说明。 */
    private fun displayName(key: String): String = when (key) {
        "system" -> "system（系统）"
        "system_ext" -> "system_ext（系统扩展）"
        "vendor" -> "vendor（厂商）"
        "product" -> "product（产品）"
        "odm" -> "odm（定制）"
        "boot" -> "boot（内核 + ramdisk）"
        "init_boot" -> "init_boot"
        "vendor_boot" -> "vendor_boot"
        "dtbo" -> "dtbo（设备树覆盖）"
        "vbmeta" -> "vbmeta（校验）"
        "super" -> "super（动态分区容器）"
        "userdata" -> "userdata（用户数据）"
        "my_product" -> "my_product（OPPO product）"
        "my_heytap" -> "my_heytap（OPPO 应用）"
        "my_stock" -> "my_stock（OPPO 预装）"
        "my_carrier" -> "my_carrier（运营商）"
        "mi_ext" -> "mi_ext（小米扩展）"
        "modem" -> "modem（基带，可跳过）"
        else -> key
    }

    fun fromEntries(entries: List<Pair<String, Long>>): List<Choice> {
        val merged = LinkedHashMap<String, Long>()
        entries.forEach { (name, size) ->
            if (!PackageInspector.isImageEntry(name)) return@forEach
            val lower = name.lowercase(Locale.US)
            if (lower.endsWith("payload.bin") || lower.endsWith(".transfer.list") ||
                lower.contains(".new.dat")
            ) return@forEach
            val k = key(name)
            if (k.isBlank()) return@forEach
            merged[k] = (merged[k] ?: 0L) + size.coerceAtLeast(0)
        }
        return merged.entries
            .sortedWith(compareBy({ ORDER.indexOf(it.key).let { i -> if (i < 0) ORDER.size else i } }, { it.key }))
            .map { (k, size) ->
                val optional = PayloadExtractor.isOptional(k) ||
                    listOf("mdtp", "modem", "tz", "xbl", "aop", "bluetooth", "dsp", "hyp", "abl", "devcfg", "keymaster")
                        .any { it == k }
                Choice(
                    key = k,
                    // payload.bin 是一个整体，里面的 boot/system/vendor 在向导阶段列不出来，
                    // 写清楚「全部」比只显示一个 payload 更像回事，也避免用户以为少解了分区。
                    label = if (k == "payload") "全部系统分区（payload 内含 boot / system / vendor…）" else k,
                    sizeLabel = if (size > 0) com.ortui.model.human(size) else "—",
                    critical = k in BOOT_CRITICAL || k == "payload",
                    optional = optional,
                    selected = !optional
                )
            }
    }

    fun toggle(choices: List<Choice>, key: String): List<Choice> =
        choices.map { if (it.key == key) it.copy(selected = !it.selected) else it }

    fun selectAll(choices: List<Choice>, selected: Boolean): List<Choice> =
        choices.map { it.copy(selected = selected) }

    fun selectedKeys(choices: List<Choice>): Set<String> =
        choices.filter { it.selected }.map { it.key }.toSet()

    /** 勾空了启动链就别让用户点开始，给一句人话。 */
    fun guard(choices: List<Choice>): String? {
        val keys = selectedKeys(choices)
        if (keys.isEmpty()) return "至少选一个分区"
        return if (keys.none { it in BOOT_CRITICAL }) "没有 boot / system，导入后大概率无法启动" else null
    }
}