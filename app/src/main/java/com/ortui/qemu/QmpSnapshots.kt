// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

/**
 * 解析 QEMU HMP 的 `info snapshots` 文本。
 *
 * 输出形如：
 * ```
 * List of snapshots present on all disks:
 * ID        TAG                     VM SIZE                DATE       VM CLOCK
 * --        ort-1700000000          61M 2024-05-01 12:00:00   00:00:12.345
 * ```
 * 名字在 TAG 列，ID 列是 `--` 表示当前没有停在该快照上。名字里带空格时 QEMU 不会加引号，
 * 所以只取 TAG 一列；本应用自己存的快照名 `ort-<秒>` 里没有空格。
 */
object QmpSnapshots {

    fun parse(text: String): List<String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { it.startsWith("List of snapshots") }
            .filterNot { it.startsWith("ID") }
            .mapNotNull { line ->
                val tokens = line.split(Regex("\\s+"))
                if (tokens.size < 2) return@mapNotNull null
                val tag = tokens[1]
                if (tag == "--" || tag.isBlank()) return@mapNotNull null
                tag
            }
            .distinct()
            .toList()
}