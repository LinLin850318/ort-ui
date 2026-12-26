// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import java.io.File

/**
 * 真机自测：测"客机里跑一条命令"到底比"宿主直接跑一条命令"慢多少，并据此决定
 * seccomp 快路径开不开。
 *
 * 为什么要测而不是猜：PRoot 的开销几乎全部在 syscall 拦截上，而"能不能用 seccomp 快路径"
 * 取决于内核和安全模块，不同机器答案不一样。写死一个值必然有一半设备吃亏。
 *
 * 测法刻意选了 fork+exec 循环（`/bin/true` × N）：这是 apt、桌面启动、编译脚本里出现最多的
 * 动作，也正好经过 PRoot 的全部改写路径（execve + 路径解析 + ptrace 往返）。CPU 纯计算
 * 不经过这些，arm64 客机那部分本来就是 100% 原生，测出来会接近 1.0，没信息量。
 */
object PerfProbe {

    private const val LOOPS = 12
    private const val ROUNDS = 3

    /** 一次测量结果。 */
    data class Report(
        val seccomp: Boolean,
        val guestMs: Long,
        val hostMs: Long,
        val text: String
    )

    fun calibrate(context: Context, root: File, engine: File?): Report {
        val exe = ProotRuntime.binary(context)
            ?: return Report(false, 0, 0, "APK 里没有 libproot.so，无法自测")

        val host = median { hostBaseline() }
        if (host <= 0) return Report(false, 0, 0, "宿主基线跑不起来，跳过校准")

        // 先按"开"跑：跑得通说明这台机器能装 seccomp 过滤器。
        val on = median { guestOnce(context, exe, root, engine, seccomp = true) }
        val off = median { guestOnce(context, exe, root, engine, seccomp = false) }

        val canOn = on > 0
        val useOn = canOn && (off <= 0 || on <= off)
        val guest = when {
            useOn -> on
            off > 0 -> off
            else -> 0
        }
        val ratio = if (host > 0 && guest > 0) (guest * 100 / host) else 0
        val text = when {
            guest <= 0 -> "客机跑不起来，先修系统再看性能"
            !canOn -> "这台机器装不了 seccomp 过滤器，已退回兼容路径（${guest}ms / 宿主 ${host}ms）"
            useOn -> "seccomp 快路径可用：${guest}ms / 宿主 ${host}ms（${ratio}%）"
            else -> "seccomp 开着反而更慢，已保留兼容路径（${guest}ms / 宿主 ${host}ms）"
        }
        PerfProfile.record(context, useOn, guest, host, text)
        return Report(useOn, guest, host, text)
    }

    /** 两种 x86_64 引擎跑同一段 x86_64 工作量的对比。 */
    data class EngineReport(
        val boxMs: Long,
        val qemuMs: Long,
        val text: String,
        /** 谁快就用谁；qemu 不在时也返回 box。 */
        val useBox: Boolean
    )

    /**
     * 比 Box64 与 qemu-user 谁快。
     *
     * 工作量刻意用"shell 算术循环"：它全部是 x86_64 指令，不掺系统调用，正好只测"指令速率"这一项。
     * 结果只用于选引擎和在界面上报数，不做"接近原生"的宣称——两个引擎都是用户态翻译，
     * 差别在"按块重编译并缓存"还是"逐条解释"。
     */
    fun compareEngines(context: Context, root: File, engines: EngineStore): EngineReport {
        val box = engines.box64()
        val qemu = engines.binary(GuestArch.X86_64)
        if (box == null && qemu == null) return EngineReport(0, 0, "两个引擎都没装", false)
        val script = "i=0; while \$i -lt 3000; do i=\$((i+1)); done; echo done"
        val boxMs = if (box != null) median { timed(context, root, box, script) } else 0
        val qemuMs = if (qemu != null) median { timed(context, root, qemu, script) } else 0
        val useBox = when {
            boxMs > 0 && qemuMs > 0 -> boxMs <= qemuMs
            boxMs > 0 -> true
            else -> false
        }
        val text = buildString {
            if (boxMs > 0) append("Box64 ${boxMs}ms")
            if (qemuMs > 0) {
                if (boxMs > 0) append(" · ")
                append("qemu ${qemuMs}ms")
            }
            if (boxMs > 0 && qemuMs > 0) {
                val faster = if (boxMs <= qemuMs) qemuMs.toDouble() / boxMs else boxMs.toDouble() / qemuMs
                append("（")
                append(String.format("%.2f", faster))
                append("× 差距，选 ")
                append(if (useBox) "Box64" else "qemu")
                append("）")
            }
        }
        return EngineReport(boxMs, qemuMs, text, useBox)
    }

    private fun timed(context: Context, root: File, engine: File, script: String): Long {
        val exe = ProotRuntime.binary(context) ?: return 0
        return runCatching {
            val builder = ProcessBuilder(
                listOf(exe.absolutePath) +
                    ProotRuntime.command(root, engine = engine, link2symlink = false) +
                    ProotRuntime.shellArgv(script, engine)
            )
            builder.environment().putAll(ProotRuntime.environment(engine = engine))
            builder.redirectErrorStream(true)
            val started = System.nanoTime()
            val process = builder.start()
            val text = process.inputStream.bufferedReader().readText()
            val finished = process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished || !text.contains("done")) 0L
            else (System.nanoTime() - started) / 1_000_000L
        }.getOrDefault(0L)
    }

    /** 客机里跑 N 次 /bin/true，返回毫秒；失败返回 0。 */
    private fun guestOnce(context: Context, exe: File, root: File, engine: File?, seccomp: Boolean): Long {
        val script = "i=0; while [ \$i -lt $LOOPS ]; do /bin/true 2>/dev/null || break; i=\$((i+1)); done; echo done"
        return runCatching {
            val builder = ProcessBuilder(
                listOf(exe.absolutePath) +
                    ProotRuntime.command(root, engine = engine, link2symlink = false) +
                    ProotRuntime.shellArgv(script, engine)
            )
            builder.environment().putAll(ProotRuntime.environment(seccomp))
            builder.redirectErrorStream(true)
            val started = System.nanoTime()
            val process = builder.start()
            val text = process.inputStream.bufferedReader().readText()
            val finished = process.waitFor()
            if (finished != 0 || !text.contains("done")) 0L
            else (System.nanoTime() - started) / 1_000_000L
        }.getOrDefault(0L)
    }

    /** 宿主基线：同一套循环，直接用系统的 sh 与 true。 */
    private fun hostBaseline(): Long {
        val trueBin = listOf("/system/bin/true", "/system/xbin/true").firstOrNull { File(it).canExecute() }
        val body = if (trueBin != null) trueBin else ":"
        val script = "i=0; while [ \$i -lt $LOOPS ]; do $body; i=\$((i+1)); done; echo done"
        return runCatching {
            val started = System.nanoTime()
            val process = ProcessBuilder("/system/bin/sh", "-c", script)
                .redirectErrorStream(true)
                .start()
            val text = process.inputStream.bufferedReader().readText()
            val finished = process.waitFor()
            if (finished != 0 || !text.contains("done")) 0L
            else (System.nanoTime() - started) / 1_000_000L
        }.getOrDefault(0L)
    }

    private inline fun median(block: () -> Long): Long {
        val values = (0 until ROUNDS).map { block() }.filter { it > 0 }.sorted()
        return if (values.isEmpty()) 0L else values[values.size / 2]
    }
}
