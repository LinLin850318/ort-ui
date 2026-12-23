// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import java.io.File

/**
 * PRoot 运行时：不用 QEMU 也能跑一套完整 Linux。
 *
 * 为什么这样更快：手机是 arm64，rootfs 也是 arm64，**指令不需要翻译**，就是本机 CPU
 * 直接执行。PRoot 只做两件事——用 ptrace 拦下路径相关 syscall 把 `/usr/...` 重新映射到
 * `guest/alpine/usr/...`，以及在 execve 时自己把 ELF 装进内存（不经过内核 exec，所以
 * Android 10+ 的 W^X 限制也拦不住它）。
 *
 * 结果是：apt/apk 装软件、gcc/python/node 编译运行，全部按原生速度跑，没有 TCG 那层
 * 每指令几十倍的翻译开销，也没有 VNC 编码、9p、UEFI 那一堆会出问题的环节。
 *
 * 二进制从 `nativeLibraryDir/libproot.so` 执行——那是 Android 唯一允许直接 exec 的
 * 应用目录，把它命名成 lib*.so 才能被系统解压并带上可执行位。
 */
object ProotRuntime {

    const val BINARY_NAME = "libproot.so"

    fun binary(context: Context): File? =
        File(context.applicationInfo.nativeLibraryDir, BINARY_NAME).takeIf { it.isFile }

    fun isAvailable(context: Context): Boolean = binary(context)?.let {
        it.canExecute() || runCatching { it.setExecutable(true) }.getOrDefault(false)
    } == true

    /** proot 自己的版本行，自检和兼容页都用它。 */
    fun version(context: Context): String = runCatching {
        val exe = binary(context) ?: return "未打包"
        val p = ProcessBuilder(exe.absolutePath, "--version")
            .redirectErrorStream(true)
            .start()
        val text = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        text.lineSequence().firstOrNull { it.contains("PRoot", true) } ?: text.take(80)
    }.getOrDefault("未打包")

    /**
     * 组装一条 PRoot 命令。
     *
     * 绑定的目录只有四个：/dev /proc /sys（客机里的工具要看它们）和 /dev/urandom→/dev/random
     * （Android 的 random 设备对非 root 有限制，直接用 urandom 更稳）。宿主其它路径一律不暴露。
     */
    fun command(
        root: File,
        extraBinds: List<String> = emptyList(),
        workDir: String = "/root",
        shareDir: File? = null
    ): List<String> {
        val base = mutableListOf(
            "-r", root.absolutePath,
            "-0",
            "--link2symlink",
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/dev/urandom:/dev/random",
            "-b", "/dev/null:/dev/null",
            "-w", workDir
        )
        // 共享目录：手机的 files/share 绑到客机 /mnt/share，两边读写同一份文件。
        shareDir?.let {
            runCatching { it.mkdirs() }
            File(root, "mnt/share").mkdirs()
            base += listOf("-b", "${it.absolutePath}:/mnt/share")
        }
        extraBinds.forEach { base += listOf("-b", it) }
        return base
    }

    fun environment(): Map<String, String> = mapOf(
        "HOME" to "/root",
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "TERM" to "xterm-256color",
        "LANG" to "C.UTF-8",
        "LC_ALL" to "C.UTF-8",
        "TMPDIR" to "/tmp",
        "SHELL" to "/bin/sh",
        // PRoot 的 seccomp 加速在部分国产内核上会被拦，关掉它只慢一点，但不会莫名 SIGSYS。
        "PROOT_NO_SECCOMP" to "1"
    )

    /** 一次性命令：用于自检和"跑一条就走"的场景。 */
    fun runOnce(context: Context, root: File, command: String, timeoutMs: Long = 20_000): Result<String> =
        runCatching {
            val exe = binary(context) ?: error("APK 里没有 libproot.so")
            val builder = ProcessBuilder(
                listOf(exe.absolutePath) + command(root) + listOf("/bin/sh", "-c", command)
            )
            builder.environment().putAll(environment())
            builder.redirectErrorStream(true)
            val process = builder.start()
            val output = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader().forEachLine { line ->
                        if (output.length < 64_000) output.appendLine(line)
                    }
                }
            }.apply { isDaemon = true; start() }
            val finished = process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                error("命令超时（${timeoutMs}ms）")
            }
            reader.join(1000)
            val code = process.exitValue()
            val text = output.toString().trim()
            if (code != 0 && text.isBlank()) error("退出码 $code，没有输出")
            text
        }
}
