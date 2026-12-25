// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * PRoot 执行层。
 *
 * PRoot 不是模拟器：它用 ptrace 把客机进程的路径解释一遍，再让**本机 CPU 原样执行**
 * 那条指令。所以 arm64 手机跑 arm64 rootfs 是指令级原生速度，只有路径翻译的开销。
 *
 * 二进制从 `nativeLibraryDir/libproot.so` 执行——那是 Android 唯一允许直接 exec 的
 * 应用目录，把它命名成 lib*.so 才能被系统解压并带上可执行位。
 *
 * 0.0.7 起这一层多了一条纪律：**每一次 exec 都要留下 argv、stdout、stderr、退出码和耗时**。
 * 之前那个版本的 libproot.so 在这台设备上任何参数都零输出、退出码 1，而应用只把
 * "版本为空"显示成一格 WARN，等于把根因藏起来了。现在同样的故障会在自检里直接写
 * 「无输出｜exit=1」并把 stderr 原文贴出来，同时落一份日志到 files/logs/。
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

    /** 一次进程执行的完整记录。 */
    data class Run(
        val argv: List<String>,
        val exit: Int,
        val out: String,
        val err: String,
        val ms: Long,
        val timedOut: Boolean = false
    ) {
        val ok: Boolean get() = exit == 0 && !timedOut
        fun clipped(max: Int = 300): String = when {
            out.isNotBlank() && err.isNotBlank() -> "${out.take(max)} ｜stderr: ${err.take(max)}"
            out.isNotBlank() -> out.take(max)
            err.isNotBlank() -> "stderr: ${err.take(max)}"
            else -> ""
        }
    }

    fun binary(context: Context): File? =
        File(context.applicationInfo.nativeLibraryDir, BINARY_NAME).takeIf { it.isFile }

    fun isAvailable(context: Context): Boolean = binary(context)?.let {
        it.canExecute() || runCatching { it.setExecutable(true) }.getOrDefault(false)
    } == true

    fun logDir(context: Context): File = File(context.filesDir, "logs").apply { mkdirs() }

    private fun stamp(): String =
        SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())

    /**
     * 统一执行器：分离 stdout / stderr，带超时，落日志。
     *
     * 分离是必须的——PRoot 的报错全在 stderr（"proot error: ..."），合并之后用户看到的是
     * 一坨混在一起的文字，分不清是客机输出的还是 proot 自己抱怨的。
     */
    fun exec(
        context: Context,
        exe: File,
        args: List<String>,
        env: Map<String, String> = emptyMap(),
        timeoutMs: Long = 20_000,
        tag: String = "proot"
    ): Run {
        val started = System.currentTimeMillis()
        val argv = listOf(exe.absolutePath) + args
        val builder = ProcessBuilder(argv)
        builder.redirectErrorStream(false)
        builder.environment().putAll(env)
        val process = builder.start()

        val out = StringBuilder()
        val err = StringBuilder()
        val readers = listOf(
            process.inputStream to out,
            process.errorStream to err
        ).map { (stream, sink) ->
            Thread {
                runCatching {
                    stream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val chunk = CharArray(4096)
                        while (true) {
                            val n = reader.read(chunk)
                            if (n <= 0) break
                            if (sink.length < 200_000) sink.append(chunk, 0, n)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
        }

        val finished = runCatching { process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        if (!finished) runCatching { process.destroyForcibly() }
        readers.forEach { runCatching { it.join(1200) } }
        val exit = runCatching { process.exitValue() }.getOrDefault(if (finished) -1 else -9)
        val run = Run(
            argv = argv,
            exit = exit,
            out = out.toString().trim(),
            err = err.toString().trim(),
            ms = System.currentTimeMillis() - started,
            timedOut = !finished
        )
        if (tag != "probe-quiet") writeLog(context, tag, run)
        return run
    }

    private fun writeLog(context: Context, tag: String, run: Run) {
        runCatching {
            val file = File(logDir(context), "proot-$tag-${stamp()}.log")
            file.appendText(
                buildString {
                    appendLine("# ${Date()}  ${run.ms}ms  exit=${run.exit}  timeout=${run.timedOut}")
                    appendLine("$ " + run.argv.joinToString(" "))
                    if (run.out.isNotBlank()) {
                        appendLine("--- stdout ---")
                        appendLine(run.out.take(20_000))
                    }
                    if (run.err.isNotBlank()) {
                        appendLine("--- stderr ---")
                        appendLine(run.err.take(20_000))
                    }
                    appendLine()
                }
            )
            // 只留最近 40 份，别让日志把应用目录撑爆。
            logDir(context).listFiles()?.sortedByDescending { it.lastModified() }
                ?.drop(40)?.forEach { runCatching { it.delete() } }
        }
    }

    /** 取一行"有意义"的版本信息：PRoot 的 banner 首行是 ASCII art，得跳过。 */
    private fun versionLineOf(text: String): String? {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        val ver = Regex("""v?\d+\.\d+\.\d+[\w.\-+]*""")
        lines.firstOrNull { ver.containsMatchIn(it) }?.let { return it.take(120) }
        lines.firstOrNull { it.contains("proot", true) }?.let { return it.take(120) }
        return lines.firstOrNull()?.take(80)
    }

    /** proot 自己的版本行，自检和兼容页都用它。 */
    fun version(context: Context): String = runCatching {
        val exe = binary(context) ?: return@runCatching "未打包"
        val v = exec(context, exe, listOf("--version"), timeoutMs = 8_000, tag = "version")
        versionLineOf(v.out)?.let { return@runCatching "$it｜exit=${v.exit}" }
        // --version 一个字都没有：换 --help 再问一次，分清"二进制死了"和"只是不支持 --version"。
        val h = exec(context, exe, listOf("--help"), timeoutMs = 8_000, tag = "help")
        versionLineOf(h.out)?.let { return@runCatching "help: $it｜exit=${h.exit}" }
        val firstErr = (v.err.ifBlank { h.err }).lineSequence().firstOrNull { it.isNotBlank() }
        val deadline = if (v.timedOut || h.timedOut) "超时" else "exit=${v.exit}/${h.exit}"
        if (firstErr != null) "无输出｜$deadline｜$firstErr".take(200) else "无输出｜$deadline"
    }.getOrElse { "跑不起来：" + (it.message ?: it.javaClass.simpleName) }

    private fun sha256(file: File, chars: Int = 16): String = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }.take(chars)
    }.getOrDefault("?")

    /**
     * 一键诊断：把"这台设备上 proot 到底能不能跑"拆成几行可读的事实。
     * 用户把这几行发出来，就不用再猜 ABI、页大小、执行位、stderr 原文。
     */
    fun diagnose(context: Context): List<String> = buildList {
        add("ABI: ${android.os.Build.SUPPORTED_ABIS.joinToString(" / ")}")
        add(
            "页大小: " + runCatching {
                android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE).toString() + " B"
            }.getOrDefault("?")
        )
        add("内核: ${System.getProperty("os.version") ?: "?"} · Android ${android.os.Build.VERSION.RELEASE}")
        val exe = binary(context)
        if (exe == null) {
            add("libproot.so: 不在 nativeLibraryDir 里（APK 没打包进去，或被系统删了）")
            return@buildList
        }
        add("libproot.so: ${exe.length()} B · 可执行=${exe.canExecute()} · sha256:${sha256(exe)}")
        // 先确认"exec 这条路"本身是通的：/system/bin/sh 一定能跑。
        runCatching {
            val sh = File("/system/bin/sh")
            val r = exec(context, sh, listOf("-c", "echo sh-ok"), timeoutMs = 5_000, tag = "shell")
            add("/system/bin/sh: exit=${r.exit} · ${r.out.ifBlank { r.err }.take(60)}")
        }
        val v = exec(context, exe, listOf("--version"), timeoutMs = 8_000, tag = "diag-version")
        add("proot --version: exit=${v.exit} · ${v.ms}ms")
        if (v.out.isNotBlank()) add("  stdout: " + v.out.replace("\n", " ⏎ ").take(240))
        if (v.err.isNotBlank()) add("  stderr: " + v.err.replace("\n", " ⏎ ").take(240))
        val h = exec(context, exe, listOf("--help"), timeoutMs = 8_000, tag = "diag-help")
        add("proot --help: exit=${h.exit} · 首行 ${h.out.lineSequence().firstOrNull { it.isNotBlank() } ?: "（空）"}")
    }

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
        script: String,
        timeoutMs: Long = 20_000,
        engine: File? = null,
        seccomp: Boolean = PerfProfile.seccomp,
        link2symlink: Boolean = true
    ): Result<String> =
        runCatching {
            val exe = binary(context) ?: error("APK 里没有 libproot.so")
            val run = exec(
                context = context,
                exe = exe,
                args = command(root, engine = engine, link2symlink = link2symlink) +
                    listOf("/bin/sh", "-c", script),
                env = environment(seccomp, engine),
                timeoutMs = timeoutMs,
                tag = "once"
            )
            if (!run.ok && run.out.isBlank()) {
                error("退出码 ${run.exit}，没有输出" + run.err.take(160).let { if (it.isBlank()) "" else "（$it）" })
            }
            run.out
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
