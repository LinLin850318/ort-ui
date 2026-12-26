// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import com.ortui.data.CrashGuard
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

    private const val YG_SHELL = "/ygsh/busybox"
    private const val YG_SHELL_LIB = "libygsh.so"

    /** 内置静态 shell（busybox，musl 静态 aarch64），由 [OrtApp] 启动时指过来。 */
    @Volatile
    var shellBinary: File? = null

    /**
     * 内置 shell 的自证结果，自检页直接显示。
     *
     * 这一条是"文件不可执行"和"proot 进不去"的分界线：宿主侧 exec 成功、proot 里失败，
     * 问题在内核/proot 侧；两边都失败才是文件权限。
     */
    @Volatile
    var shellProbe: String = "还没测"

    /** 进客机执行一段脚本的 argv：优先内置 busybox，实在没有才退回客机 /bin/sh。 */
    fun shellArgv(script: String, engine: File? = null): List<String> =
        // 有指令转换引擎时（x86_64 客机 + Box64），必须是**客机自己的** /bin/sh：
        // Box64 只认 x86_64 ELF，把 arm64 的内置 busybox 喂给它只会 "not an x86 binary"。
        if (engine != null) listOf("/bin/sh", "-c", script)
        else if (shellBinary?.isFile == true) listOf(YG_SHELL, "sh", "-c", script)
        else listOf("/bin/sh", "-c", script)

    /**
     * 进客机时执行什么。
     *
     * 不再直接 exec 客机的 `/bin/sh`。Ubuntu/Debian 的 `/bin` 是 `/usr/bin` 的符号链接、
     * Alpine 的 `/bin/sh` 是 `/bin/busybox` 的链接，只要中间任何一环丢了执行位或者链接
     * 没解出来，PRoot 就只有一句 `execve("/usr/bin/sh"): Permission denied`，
     * 整套系统"装上了但什么都跑不了"。内置 busybox 是从 APK 的 nativeLibraryDir 直接
     * exec 的（Android 保证那里可执行），所以这一层永远能进去；进去之后再把客机的
     * `/bin/sh` 修好交回去。
     */
    fun launchArgv(): List<String> =
        if (shellBinary?.isFile == true) listOf(YG_SHELL, "sh") else listOf("/bin/sh")

    /**
     * 用内置 busybox 当引导：把客机里常见的 shell 执行位摆正，能修好就 exec 真 shell，
     * 修不好就留在 busybox 里（至少终端和 yg 工具是可用的，不会整个卡死）。
     */
    private val BOOTSTRAP = """
        for s in /bin/sh /usr/bin/sh /bin/bash /usr/bin/bash /bin/dash /usr/bin/dash /bin/ash /usr/bin/ash; do
          if [ -x "${'$'}s" ]; then exec "${'$'}s"; fi
        done
        if [ -f /bin/busybox ] && [ ! -x /bin/busybox ]; then chmod 0755 /bin/busybox 2>/dev/null; fi
        if [ ! -e /bin/sh ] && [ -x /bin/busybox ]; then ln -sf /bin/busybox /bin/sh 2>/dev/null; fi
        if [ -x /bin/sh ]; then exec /bin/sh; fi
        if [ -x /usr/bin/sh ]; then exec /usr/bin/sh; fi
        exec /ygsh/busybox sh
    """.trimIndent()

    /** 引导用的 argv（busybox sh -c bootstrap，脚本里最后 exec 到真正的 shell）。 */
    fun bootstrapArgv(engine: File? = null): List<String> = when {
        engine != null -> listOf("/bin/sh")
        shellBinary?.isFile == true -> listOf(YG_SHELL, "sh", "-c", BOOTSTRAP)
        else -> emptyList()
    }

    /** 内置 shell 的落地副本：必须在 files 目录（app_data_file 允许 exec）。 */
    private const val YG_SHELL_COPY = "yg/busybox"

    /**
     * 准备内置 shell，返回真正能 exec 的那个文件。
     *
     * 这里有一个很贵的坑：`/data/app/.../lib/arm64/libygsh.so` 是安装器解出来的 native lib，
     * 权限是 0644 —— dlopen 不需要执行位所以能加载，但 PRoot 要 execve 它，内核直接 EACCES，
     * 报出来就是 `proot error: execve("/ygsh/busybox"): Permission denied`，
     * 而这句话极容易被误读成"rootfs 的 /bin/sh 坏了"。
     *
     * 结论是只走一条路：复制到 `files/yg/busybox` 再 chmod 0755。私有数据目录（app_data_file）
     * 允许 exec，这也是 Termux 系应用放自带二进制的标准位置；nativeLibraryDir 只作为兜底。
     */
    fun prepareShell(context: Context): File? {
        val src = File(context.applicationInfo.nativeLibraryDir, YG_SHELL_LIB).takeIf { it.isFile }
        if (src == null) {
            shellBinary = null
            shellProbe = "APK 里没有 libygsh.so（打包漏了）"
            return null
        }
        val dst = File(context.filesDir, YG_SHELL_COPY)
        if (!dst.isFile || dst.length() != src.length()) {
            runCatching {
                dst.parentFile?.mkdirs()
                src.inputStream().use { input -> dst.outputStream().use { out -> input.copyTo(out) } }
            }.onFailure { CrashGuard.note(context, "guest", "内置 shell 落盘失败：${it.message}") }
        }
        // 两个候选位置都给上执行位，然后**用真跑一次来挑**，不看 canExecute()。
        // canExecute 只反映 DAC 权限位，拦在 SELinux 上的那种它照样返回 true。
        runCatching { dst.setExecutable(true, false) }
        runCatching { src.setExecutable(true, false) }

        val tried = mutableListOf<String>()
        var picked: File? = null
        for (cand in listOf(dst, src)) {
            if (!cand.isFile || cand.length() <= 0) continue
            val (ok, why) = tryExec(cand)
            tried += "${cand.absolutePath} → $why"
            if (ok) { picked = cand; break }
        }
        shellBinary = picked
        shellProbe = if (picked != null) {
            "宿主 exec 成功 · ${if (picked == dst) "私有目录" else "APK lib 目录"} · ${picked.length()} B"
        } else {
            "两条路都起不来｜" + tried.joinToString(" ｜ ")
        }
        if (picked == null || picked != dst) {
            CrashGuard.note(context, "guest", "内置 shell 自测：$shellProbe")
        }
        return shellBinary
    }

    /** 真跑一次 `busybox true`：返回 (是否成功, 一句原因)。 */
    private fun tryExec(file: File): Pair<Boolean, String> = runCatching {
        val p = ProcessBuilder(file.absolutePath, "true").redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText().trim()
        val done = p.waitFor(6, TimeUnit.SECONDS)
        if (!done) {
            p.destroyForcibly()
            false to "超时"
        } else if (p.exitValue() == 0) {
            true to "exit=0"
        } else {
            false to ("exit=${p.exitValue()}" + if (text.isBlank()) "" else " · $text")
        }
    }.getOrElse { false to ("${it.javaClass.simpleName}: ${it.message ?: ""}") }

    fun binary(context: Context): File? =
        File(context.applicationInfo.nativeLibraryDir, BINARY_NAME).takeIf { it.isFile }

    fun isAvailable(context: Context): Boolean = binary(context)?.let {
        it.canExecute() || runCatching { it.setExecutable(true) }.getOrDefault(false)
    } == true

    /** 上次摆执行位的时间：同一套 rootfs 十分钟内不重复 walk（几十万文件很贵）。 */
    private val execFixedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 把 rootfs 里 ELF 的执行位摆正。
     *
     * 离开客机 shell 做这件事是关键：`execve("/bin/sh"): Permission denied` 的时候，
     * 客机里根本没有能用的命令去 chmod。宿主端改权限不需要客机配合。
     */
    /**
     * 把内置 busybox 真正写进 rootfs 的 /ygsh/busybox。
     *
     * 只靠 `-b <源>:/ygsh/busybox` 单文件绑定是不够的：PRoot 的路径翻译在"目标已存在"
     * 时会落到 rootfs 里的那个占位空文件上，execve 一个 0644 的空文件就是
     * `proot error: execve("/ygsh/busybox"): Permission denied` —— 看起来像权限问题，
     * 其实是"执行了个空壳"。所以直接把真文件放进去，bind 只当冗余。
     */
    fun installBuiltinShell(root: File) {
        val src = shellBinary ?: return
        runCatching {
            val dir = File(root, "ygsh").apply { mkdirs() }
            val dst = File(dir, "busybox")
            if (!dst.isFile || dst.length() != src.length() || !dst.canExecute()) {
                src.inputStream().use { input -> dst.outputStream().use { out -> input.copyTo(out) } }
                dst.setExecutable(true, false)
            }
        }
    }

    /** 进客机前的准备：绑定目标目录、执行位、DNS。已经在的解包流程里做过，这里兜旧系统。 */
    fun prepareGuestRoot(root: File) {
        installBuiltinShell(root)
        ensureExecBits(root)
        ensureDns(root)
    }

    fun ensureExecBits(root: File) {
        val now = System.currentTimeMillis()
        val last = execFixedAt[root.absolutePath] ?: 0L
        if (now - last < 10 * 60_000L) return
        execFixedAt[root.absolutePath] = now
        runCatching { TarExtractor.fixExecBits(root) }
    }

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
        workDir: String = "/",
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
        // 内置 shell 绑进客机 /yg-sh：客机自己的 /bin/sh 坏不坏都能进去。
        shellBinary?.takeIf { it.isFile }?.let { base += listOf("-b", "${it.absolutePath}:$YG_SHELL") }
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
        // 无条件关掉 PRoot 的 seccomp 加速：Android 的内核对应用进程装 seccomp 过滤器限制很死，
        // 一旦 prctl(PR_SET_SECCOMP) 被拒，proot 表现成"一启动就退出、没有任何输出"——
        // 这是最难查的一类失败（没有报错可看）。少一层 ptrace 往返换"一定能起来"，值。
        env["PROOT_NO_SECCOMP"] = "1"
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
    /**
     * 每次启动客机前补一次 DNS。
     *
     * OCI 镜像里的 /etc/resolv.conf 是 Docker 运行时的占位：ubuntu / fedora / rocky / opensuse
     * 的官方镜像里是**空文件**，kali 是 169.254.169.254，deepin 系是 WSL 的 10.255.255.254。
     * 装完软件、跑过升级之后，resolvconf/dhcp 脚本还可能把它清空。没有 nameserver 时，
     * 客机里 apt/dnf 全是 "Temporary failure resolving"，用户看到的就是"一直下载中"。
     *
     * 只在"一个 nameserver 都没有"时写：已经能用的 DNS 不覆盖，商业系统自带的内网
     * DNS 也不会被动。
     */
    fun ensureDns(root: File) {
        runCatching {
            val f = File(root, "etc/resolv.conf")
            val text = if (f.isFile) f.readText() else ""
            if (text.lineSequence().any { it.trim().startsWith("nameserver") && it.trim().length > 10 }) return
            f.parentFile?.mkdirs()
            val fallback = File(root, "etc/yg-dns")
            val body = if (fallback.isFile && fallback.readText().contains("nameserver")) {
                fallback.readText()
            } else {
                "nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 1.1.1.1\n"
            }
            f.writeText(body)
        }
    }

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
            ensureExecBits(root)
            ensureDns(root)
            installBuiltinShell(root)
            val exe = binary(context) ?: error("APK 里没有 libproot.so")
            val run = exec(
                context = context,
                exe = exe,
                args = command(root, engine = engine, link2symlink = link2symlink) +
                    shellArgv(script, engine),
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
        ensureExecBits(root)
        ensureDns(root)
        installBuiltinShell(root)
        val builder = ProcessBuilder(
            listOf(exe.absolutePath) +
                command(root, engine = engine, link2symlink = false) +
                shellArgv(script, engine)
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
