// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * PRoot 执行层。
 *
 * PRoot 不是模拟器：它用 ptrace 把客机进程的路径解释一遍，再让**本机 CPU 原样执行**
 * 那条指令。所以 arm64 手机跑 arm64 rootfs 是指令级原生速度，只有路径翻译的开销。
 *
 * 二进制从 `nativeLibraryDir/libproot.so` 执行——那是 Android 唯一允许直接 exec 的
 * 应用目录，把它命名成 lib*.so 才能被系统解压并带上可执行位。
 */
object ProotRuntime {

    const val BINARY_NAME = "libproot.so"

    /**
     * PRoot 自己的临时目录。这一条曾经是最坑的地方：
     * Android 的应用进程没有可写的 /tmp，PRoot 默认往 $TMPDIR 里落临时文件，落不下去就
     * 直接 "can't create temporary directory"，表现成"一启动就退出、没有任何输出"。
     * 所以启动前必须把 PROOT_TMP_DIR 指到应用缓存目录。
     */
    @Volatile
    var tmpDir: File? = null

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
     * 绑定只有几项：/dev /proc /sys（客机里的工具要看）、/dev/shm（X 服务器与共享内存）、
     * /dev/urandom→/dev/random（Android 对 random 设备有额外限制），以及用户的共享目录。
     * 宿主其它路径一律不暴露。
     */
    fun command(
        root: File,
        extraBinds: List<String> = emptyList(),
        workDir: String = "/root",
        shareDir: File? = null,
        engine: File? = null
    ): List<String> {
        // -q 是"指令转换"的挂钩：PRoot 会把每条要执行的命令前缀成 `<engine> /bin/sh ...`。
        // 它只影响 exec 的那一层，路径翻译、绑定、系统调用都还是原来的 PRoot 行为。
        val base = mutableListOf<String>()
        engine?.let { base += listOf("-q", it.absolutePath) }
        base += listOf(
            "-r", root.absolutePath,
            "-0",
            "--link2symlink",
            // 客机里 uname -r 看到的是这个。apk 与部分软件会拿内核版本做判断，
            // 太老的版本号（Android 的 5.10）会触发一些没必要的兼容分支。
            "--kernel-release=6.8.0-youguest",
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/dev/urandom:/dev/random",
            "-b", "/dev/null:/dev/null",
            "-w", workDir
        )
        File("/dev/shm").takeIf { it.isDirectory }?.let { base += listOf("-b", "/dev/shm") }
        // 共享目录：手机的 files/share 绑到客机 /mnt/share，两边读写同一份文件。
        shareDir?.let {
            runCatching { it.mkdirs() }
            runCatching { File(root, "mnt/share").mkdirs() }
            base += listOf("-b", "${it.absolutePath}:/mnt/share")
        }
        extraBinds.forEach { base += listOf("-b", it) }
        return base
    }

    fun environment(): Map<String, String> {
        val env = mutableMapOf(
            "HOME" to "/root",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
            "LC_ALL" to "C.UTF-8",
            "TMPDIR" to "/tmp",
            "SHELL" to "/bin/sh",
            "USER" to "root",
            "LOGNAME" to "root",
            // 关门打狗：客机里跑的 GUI 程序（icewm 等）不该去连宿主的总线。
            "XDG_RUNTIME_DIR" to "/tmp/.xdg",
            // PRoot 的 seccomp 加速在部分国产内核上会被拦，关掉它只慢一点，但不会莫名 SIGSYS。
            "PROOT_NO_SECCOMP" to "1"
        )
        tmpDir?.let {
            runCatching { it.mkdirs() }
            // 这一行决定"能不能起来"，见上面字段注释。
            env["PROOT_TMP_DIR"] = it.absolutePath
            env["PROOT_TMP"] = it.absolutePath
        }
        return env
    }

    /** 一次性命令：用于自检和"跑一条就走"的场景。 */
    fun runOnce(
        context: Context,
        root: File,
        command: String,
        timeoutMs: Long = 20_000,
        engine: File? = null
    ): Result<String> =
        runCatching {
            val exe = binary(context) ?: error("APK 里没有 libproot.so")
            val builder = ProcessBuilder(
                listOf(exe.absolutePath) + command(root, engine = engine) + listOf("/bin/sh", "-c", command)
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
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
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

    /** 一条脚本的原始输出（不论退出码），自检用。 */
    fun runScript(
        root: File,
        exe: File,
        script: String,
        timeoutMs: Long = 25_000,
        engine: File? = null
    ): String = runCatching {
        val builder = ProcessBuilder(
            listOf(exe.absolutePath) + command(root, engine = engine) + listOf("/bin/sh", "-c", script)
        )
        builder.environment().putAll(environment())
        builder.redirectErrorStream(true)
        val process = builder.start()
        val text = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            return@runCatching text + "\n__TIMEOUT__"
        }
        text
    }.getOrElse { "__ERROR__" + (it.message ?: it.javaClass.simpleName) }

    /** 杀掉某套 rootfs 里所有残留进程（换 rootfs、重置会话时用）。 */
    fun killStrays(root: File) {
        runCatching {
            File("/proc").listFiles()?.forEach { dir ->
                val cmdline = File(dir, "cmdline")
                if (!cmdline.isFile) return@forEach
                val text = runCatching { cmdline.readText() }.getOrDefault("")
                if (text.contains(root.absolutePath)) {
                    dir.name.toIntOrNull()?.let { pid ->
                        if (pid != android.os.Process.myPid()) {
                            runCatching { android.os.Process.sendSignal(pid, 9) }
                        }
                    }
                }
            }
        }
    }
}
