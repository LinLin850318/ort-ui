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
        val raw = p.inputStream.bufferedReader().readText().trim()
        val code = p.waitFor()
        val line = raw.lineSequence().firstOrNull { it.contains("roo", true) } ?: raw.take(80)
        // 把退出码一起带出来：139 = 被 SIGSEGV 干掉，127 = 找不到解释器，0 但无输出 = 进程一句话没说。
        // 自检里这比一句"没输出"有用得多，能直接判断是二进制在这台设备上跑不起来。
        if (line.isBlank()) "无输出｜exit=$code" else "$line｜exit=$code"
    }.getOrElse { "跑不起来：" + (it.message ?: it.javaClass.simpleName) }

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
        engine: File? = null,
        link2symlink: Boolean = true
    ): List<String> {
        // -q 是"指令转换"的挂钩：PRoot 会把每条要执行的命令前缀成 `<engine> /bin/sh ...`。
        // 它只影响 exec 的那一层，路径翻译、绑定、系统调用都还是原来的 PRoot 行为。
        val base = mutableListOf<String>()
        engine?.let { base += listOf("-q", it.absolutePath) }
        base += listOf(
            "-r", root.absolutePath,
            // 注意：这里不加 --kill-on-exit。会话退出时它会把客机里 nohup 起来的 Xvfb / VNC
            // 一起带走，表现成"关掉终端桌面就黑"。残留进程由 killStrays 统一收。
            "-0",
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
        // --link2symlink 只在"安装/写入"阶段需要（dpkg/rpm 会在同一文件系统里做硬链接，
        // 有些环境下内核不允许，PRoot 用符号链接兜住）。跑起来之后它只会让 link/rename
        // 多走一次改写，所以在运行期关掉。
        if (link2symlink) base += listOf("--link2symlink")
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

    fun environment(
        seccomp: Boolean = PerfProfile.seccomp,
        engine: File? = null
    ): Map<String, String> {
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
            "XDG_RUNTIME_DIR" to "/tmp/.xdg"
        )
        // PRoot 的 seccomp 快路径：开着能少走一部分 ptrace 往返，但在少数内核/安全模块上装过滤器
        // 会被拒（表现是 SIGSYS 或直接退出）。这里只是"按当前结论设置"，结论本身来自 PerfProbe
        // 在真机上跑出来的结果，见 PerfProfile。
        if (!seccomp) env["PROOT_NO_SECCOMP"] = "1"
        if (EngineStore.isBox64(engine)) env.putAll(box64Env())
        tmpDir?.let {
            runCatching { it.mkdirs() }
            // 这一行决定"能不能起来"，见上面字段注释。
            env["PROOT_TMP_DIR"] = it.absolutePath
            env["PROOT_TMP"] = it.absolutePath
        }
        return env
    }

    /**
     * Box64 的运行参数。
     *
     * BIGBLOCK=3 / CALLRET=1 / WAIT=1 是上游推荐给"桌面 + 办公软件"的组合：把基本块做大、
     * 允许调用/返回直接跳、JIT 编译期间让等待线程挂住。STRONGMEM=1 兼顾兼容性（不少国产软件
     * 依赖 x86 的强内存序，关了会偶发错乱）。X87DOUBLE=0 走 SSE 路径，浮点密集会明显快。
     * 其余保持默认，不要为了压数字把兼容性开关一路关到底——那是"跑分快、真用崩"的路子。
     */
    private fun box64Env(): Map<String, String> = mapOf(
        "BOX64_NOBANNER" to "1",
        "BOX64_LOG" to "0",
        "BOX64_DYNAREC" to "1",
        "BOX64_DYNAREC_BIGBLOCK" to "3",
        "BOX64_DYNAREC_STRONGMEM" to "1",
        "BOX64_DYNAREC_FASTNAN" to "1",
        "BOX64_DYNAREC_FASTROUND" to "1",
        "BOX64_DYNAREC_X87DOUBLE" to "0",
        "BOX64_DYNAREC_CALLRET" to "1",
        "BOX64_DYNAREC_WAIT" to "1",
        "BOX64_DYNAREC_SAFEFLAGS" to "1",
        // x86_64 客机里的动态库既可能在 Debian 风格目录，也可能在 /usr/lib64；
        // 全部列进去，省得每个发行版单独配。
        "BOX64_LD_LIBRARY_PATH" to "/usr/lib/x86_64-linux-gnu:/lib/x86_64-linux-gnu:/usr/lib64:/lib64:/usr/lib:/lib",
        "BOX64_NORCFILES" to "1",
        "BOX64_NOPULSE" to "1",
        "BOX64_NOGTK" to "1"
    )

    /** 一次性命令：用于自检和"跑一条就走"的场景。 */
    fun runOnce(
        context: Context,
        root: File,
        command: String,
        timeoutMs: Long = 20_000,
        engine: File? = null,
        seccomp: Boolean = PerfProfile.seccomp,
        link2symlink: Boolean = true
    ): Result<String> =
        runCatching {
            val exe = binary(context) ?: error("APK 里没有 libproot.so")
            val builder = ProcessBuilder(
                listOf(exe.absolutePath) +
                    command(root, engine = engine, link2symlink = link2symlink) +
                    listOf("/bin/sh", "-c", command)
            )
            builder.environment().putAll(environment(seccomp, engine))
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
        engine: File? = null,
        seccomp: Boolean = PerfProfile.seccomp
    ): String = runCatching {
        val builder = ProcessBuilder(
            listOf(exe.absolutePath) +
                command(root, engine = engine, link2symlink = false) +
                listOf("/bin/sh", "-c", script)
        )
        builder.environment().putAll(environment(seccomp, engine))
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
