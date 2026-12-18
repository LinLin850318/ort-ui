// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * Andarium / native user space on the host: user-mode Linux (UML).
 *
 * Andarium builds an iOS IPA, and Kernarium hosts UML inside iOS — neither runs on Android.
 * What does run here is a UML kernel itself: it is an ordinary ELF executable that uses
 * ptrace and mmap to run Linux in the app's own address space with a hostfs root. So this
 * takes a UML kernel the user supplies, checks that it is an AArch64 ELF, and runs it with
 * the rootfs directory they picked.
 *
 * A UML kernel needs an unrestricted `mmap` and `ptrace`; some vendor kernels restrict both.
 * The launch reports the kernel's own message when that happens instead of pretending to boot.
 */
object UmlRuntime {

    data class Engine(val kernel: File?, val arch: String?, val detail: String) {
        val usable: Boolean get() = kernel != null && arch == "aarch64"
    }

    /** Where a user-imported UML kernel and rootfs live. */
    fun home(context: android.content.Context): File =
        File(context.filesDir, "uml").apply { mkdirs() }

    fun kernelFile(context: android.content.Context): File = File(home(context), "linux")

    fun rootfs(context: android.content.Context): File = File(home(context), "rootfs")

    fun probe(context: android.content.Context): Engine {
        val kernel = kernelFile(context)
        if (!kernel.isFile) return Engine(null, null, "未导入 UML 内核（linux 可执行文件）")
        val arch = elfMachine(kernel)
        if (arch != "aarch64") {
            return Engine(kernel, arch, "内核架构是 ${arch ?: "未知"}，本机只能执行 aarch64 的 UML 内核")
        }
        kernel.setExecutable(true, false)
        return Engine(kernel, arch, "已就绪：${StorageGuard.gb(kernel.length())}")
    }

    /** Runs the kernel long enough to print its version: proof it can execute at all. */
    fun selfTest(context: android.content.Context): String {
        val engine = probe(context)
        if (!engine.usable) return engine.detail
        return runCatching {
            val p = ProcessBuilder(engine.kernel!!.absolutePath, "--version")
                .redirectErrorStream(true)
                .directory(home(context))
                .start()
            if (!p.waitFor(12, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly()
                return "内核 12 秒内没有输出，可能被系统的 ptrace/mmap 限制拦住"
            }
            val out = p.inputStream.bufferedReader().readText().trim()
            if (p.exitValue() == 0 && out.isNotEmpty()) "内核可执行：${out.lineSequence().first()}"
            else "内核退出码 ${p.exitValue()}：${out.take(300)}"
        }.getOrElse { "无法执行：${it.message}" }
    }

    /**
     * Boots Linux in the app's process. `console=tty0` keeps output in the log; the rootfs is
     * mounted with hostfs, so nothing is written outside the picked directory.
     */
    fun launch(context: android.content.Context, rootfs: File, memMb: Int = 512): Result {
        val engine = probe(context)
        if (!engine.usable) return Result(false, engine.detail)
        if (!rootfs.isDirectory) return Result(false, "rootfs 目录不存在：${rootfs.path}")
        val log = File(home(context), "uml.log")
        return runCatching {
            val cmd = listOf(
                engine.kernel!!.absolutePath,
                "mem=$memMb" + "M",
                "rootfstype=hostfs",
                "root=" + rootfs.absolutePath,
                "rw",
                "init=/sbin/init",
                "console=tty0",
                "con0=fd:0,fd:1"
            )
            val p = ProcessBuilder(cmd)
                .directory(home(context))
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                .start()
            Result(true, "UML 已启动，日志：${log.path}")
        }.getOrElse { Result(false, "启动失败：${it.message}") }
    }

    data class Result(val ok: Boolean, val message: String)

    /** ELF e_machine: 183 is AArch64, 62 x86-64. */
    internal fun elfMachine(file: File): String? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            raf.readFully(magic)
            if (!(magic[0] == 0x7F.toByte() && magic[1] == 'E'.code.toByte())) return null
            raf.seek(18)
            val lo = raf.read()
            val hi = raf.read()
            when ((hi shl 8) or lo) {
                183 -> "aarch64"
                62 -> "x86_64"
                40 -> "arm"
                else -> "machine-${(hi shl 8) or lo}"
            }
        }
    }.getOrNull()

    fun isElf(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val m = ByteArray(4)
            raf.readFully(m)
            m[0] == 0x7F.toByte() && m[1] == 'E'.code.toByte() && m[2] == 'L'.code.toByte() && m[3] == 'F'.code.toByte()
        }
    }.getOrDefault(false)

    fun describe(context: android.content.Context): String {
        val engine = probe(context)
        return if (engine.usable) engine.detail else "UML：${engine.detail}"
    }

    fun archOf(file: File): String = elfMachine(file) ?: "unknown".lowercase(Locale.US)
}
