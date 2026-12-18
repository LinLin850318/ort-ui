// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 用真实的 OPPO Find X10 Pro Max 全量包 payload 跑一遍 system 分区，验证两件事：
 *
 * 1. 进度回调是「分区累计字节」，不是「单次 op 字节」。厂商把 system 拆成 500 多个
 *    1–2 MB 的 XZ op，退回单 op 口径时分子永远停在 2 MB，界面就卡在 22%（= 14 +
 *    (12 + 0) × 72%）再也不动。
 * 2. 解包本身能走到 100%，产物长度等于 manifest 声明大小。
 *
 * 需要真实样本，默认跳过；用环境变量 ORTUI_PAYLOAD（可选 ORTUI_OUT）指过去才跑。
 */
class PayloadProgressRealTest {

    @Test
    fun system_progress_is_cumulative_and_finishes() {
        val path = System.getProperty("ortui.payload") ?: System.getenv("ORTUI_PAYLOAD")
        assumeTrue("没有提供真实 payload，跳过", !path.isNullOrBlank())
        val payload = File(path!!)
        assumeTrue("payload 不存在：$path", payload.isFile)

        val out = File(System.getProperty("ortui.out") ?: System.getenv("ORTUI_OUT") ?: "/tmp/ortui-extract")
        out.deleteRecursively()
        out.mkdirs()

        val extractor = PayloadExtractor(payload, out)
        val system = extractor.listPartitions().first { it.name == "system" }
        assertTrue("system 大小应 > 900 MB，实际 ${system.size}", system.size > 900L * 1024 * 1024)

        val percents = mutableListOf<Int>()
        val labels = mutableListOf<String>()
        val started = System.currentTimeMillis()
        val result = extractor.extract(
            only = setOf("system"),
            includeOptional = true,
            onProgress = { message, pct ->
                percents += pct
                if (labels.size < 3) labels += message
            }
        )
        val spent = (System.currentTimeMillis() - started) / 1000.0

        val done = result.first { it.name == "system" }
        println("system: supported=${done.supported} note=${done.note} size=${done.size} in ${"%.1f".format(spent)}s")
        println("first labels=$labels")
        println("progress samples=${percents.size} max=${percents.maxOrNull()} distinct=${percents.distinct().size}")

        assertTrue("system 应解包成功：${done.note}", done.supported)
        assertEquals("产物长度应等于 manifest 声明", system.size, File(out, "system.img").length())
        assertTrue("进度回调次数太少（${percents.size}），说明没有按累计字节上报", percents.size > 100)
        assertTrue("进度应单调不回退", percents.zipWithNext().all { (a, b) -> b >= a })
        assertTrue("最后进度应到 100，实际 ${percents.last()}", percents.last() >= 99)
        assertTrue("进度要越过 22% 那一档，实际最大值 ${percents.maxOrNull()}", percents.maxOrNull()!! >= 60)

        // 产物不是一堆零：system 在 OPPO 包里是 EROFS（magic 0xE0F5E1E2 @1024），GSI 常见 ext4（0xEF53 @1080）。
        val head = File(out, "system.img").inputStream().use { it.readNBytes(8192) }
        val erofs = head[1024] == 0xE2.toByte() && head[1025] == 0xE1.toByte() &&
            head[1026] == 0xF5.toByte() && head[1027] == 0xE0.toByte()
        val ext4 = head[1080] == 0x53.toByte() && head[1081] == 0xEF.toByte()
        assertTrue("system.img 不是已知文件系统（erofs=$erofs ext4=$ext4）", erofs || ext4)
    }

    /** 整包解一遍：47 个分区、13.7 GB，确认没有别的分区在最后一步被判失败。 */
    @Test
    fun whole_package_extracts_every_partition() {
        val path = System.getProperty("ortui.payload") ?: System.getenv("ORTUI_PAYLOAD")
        assumeTrue("没有提供真实 payload，跳过", !path.isNullOrBlank())
        assumeTrue("整包测试要显式开启 ORTUI_FULL=1", System.getenv("ORTUI_FULL") == "1")
        val payload = File(path!!)
        val out = File(System.getenv("ORTUI_OUT") ?: "/tmp/ortui-full")
        out.deleteRecursively()
        out.mkdirs()

        val started = System.currentTimeMillis()
        val result = PayloadExtractor(payload, out).extract(includeOptional = true)
        val spent = (System.currentTimeMillis() - started) / 1000.0
        val bad = result.filter { !it.supported }
        val total = result.filter { it.supported }.sumOf { it.size }
        println("full: partitions=${result.size} ok=${result.size - bad.size} bytes=$total in ${"%.0f".format(spent)}s")
        bad.forEach { println("  FAIL ${it.name}: ${it.note}") }
        assertTrue("所有分区都应解出，失败 ${bad.size} 个：${bad.map { it.name }}", bad.isEmpty())
        assertTrue("总量应 > 13 GB，实际 $total", total > 13L * 1024 * 1024 * 1024)
    }
}