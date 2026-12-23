// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context
import java.io.File

/**
 * 运行时到底能吃哪些参数，用 QEMU 自己回答，不靠猜。
 *
 * 手机上的 QEMU 是新编译的，不同 ROM 上打进来的特性不一样：有的带 virgl（`virtio-gpu-gl-pci`），
 * 有的只带 ramfb；有的块层支持 io_uring，有的只有 threads。这些决定了画质和流畅度上限，
 * 所以启动前跑一次 `-device help` / `-drive help`，把结果缓存下来，界面里显示实际走的那条路。
 */
object QemuCapabilities {

    data class Caps(
        val devices: Set<String> = emptySet(),
        val gl: Boolean = false,
        val ioUring: Boolean = false,
        val summary: String = "未探测"
    )

    @Volatile
    private var cached: Caps? = null

    private fun cacheFile(context: Context) = File(context.filesDir, "qemu-caps.txt")

    /** 探测结果；没探过就先探一次（几百毫秒，放后台线程调用）。 */
    fun of(context: Context): Caps {
        cached?.let { return it }
        val fresh = runCatching { probe(context) }.getOrElse { Caps(summary = "探测失败：${it.message}") }
        cached = fresh
        return fresh
    }

    /** 强制重探（换了 QEMU 二进制或用户手动刷新时用）。 */
    fun refresh(context: Context): Caps {
        cached = null
        cacheFile(context).delete()
        return of(context)
    }

    private fun probe(context: Context): Caps {
        val cachedFile = cacheFile(context)
        val cachedCaps = cachedFile.takeIf { it.isFile }?.readText()?.let(::parseCache)
        if (cachedCaps != null) return cachedCaps

        val name = if (Runtime.getRuntime().availableProcessors() > 0) {
            // 用和主机同 ABI 的那个二进制探测；两个都在包里时优先 aarch64。
            if (QemuLocator.binary(context, "qemu-system-aarch64") != null) "qemu-system-aarch64"
            else "qemu-system-x86_64"
        } else "qemu-system-aarch64"

        val deviceHelp = runCatching {
            QemuRuntime.run(context, name, listOf("-device", "help"), timeoutSeconds = 20)
        }.getOrDefault("")
        val devices = deviceHelp.lineSequence()
            .map { it.trim().substringBefore(' ') }
            .filter { it.isNotBlank() && !it.startsWith("Possible") }
            .toSet()

        val driveHelp = runCatching {
            QemuRuntime.run(context, name, listOf("-drive", "help"), timeoutSeconds = 20)
        }.getOrDefault("")
        val ioUring = driveHelp.contains("io_uring", true) || deviceHelp.contains("io_uring", true)

        val gl = devices.any { it.startsWith("virtio-gpu-gl") } || devices.contains("virtio-vga-gl")
        val summary = buildString {
            append(if (gl) "GL 直通可用" else "软件渲染（ramfb）")
            append(" · ")
            append(if (ioUring) "块层 io_uring" else "块层 threads")
            append(" · ${devices.size} 个设备")
        }
        Caps(devices = devices, gl = gl, ioUring = ioUring, summary = summary).also { caps ->
            runCatching { cachedFile.writeText("${caps.gl}\n${caps.ioUring}\n${caps.summary}\n" + devices.joinToString("\n")) }
        }.let { return it }
    }

    private fun parseCache(text: String): Caps? {
        val lines = text.lineSequence().toList()
        if (lines.size < 3) return null
        val gl = lines[0].trim().toBooleanStrictOrNull() ?: return null
        val uring = lines[1].trim().toBooleanStrictOrNull() ?: return null
        return Caps(
            devices = lines.drop(3).filter { it.isNotBlank() }.toSet(),
            gl = gl,
            ioUring = uring,
            summary = lines[2].trim()
        )
    }
}
