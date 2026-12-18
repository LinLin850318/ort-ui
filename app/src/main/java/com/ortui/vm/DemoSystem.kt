// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * MoYun OS 演示系统（容器路线，不需要 root、不需要 KVM）
 *
 * 流程：assets 里的 60 MB ext4 system.img（xz 前的原始盘，zip 压缩）
 *   → 解到 files/moyun/system.img
 *   → imgfs-arm64 直接解 ext4 到 files/moyun/root
 *   → 跑 root 里的静态 aarch64 binary mocomp，用 --out 出单帧 PPM
 *   → 转成 Bitmap 交给界面显示
 *
 * 走的是宿主内核直接跑客机用户态，不模拟 CPU。
 */
object DemoSystem {
    private const val ZIP = "moyun/system.zip"
    private const val IMG = "system.img"

    fun baseDir(context: Context): File = File(context.filesDir, "moyun").apply { mkdirs() }
    fun rootDir(context: Context): File = File(baseDir(context), "root")
    private fun imageFile(context: Context): File = File(baseDir(context), IMG)

    /** 解出 system.img（只做一次） */
    fun ensureImage(context: Context, log: (String) -> Unit = {}): File {
        val img = imageFile(context)
        if (img.isFile && img.length() > 40L * 1024 * 1024) return img
        log("解出内置系统盘 system.img …")
        val tmp = File(img.absolutePath + ".part")
        context.assets.open(ZIP).use { raw ->
            ZipInputStream(raw).use { zip ->
                var entry = zip.nextEntry
                while (entry != null && !entry.name.endsWith(".img")) {
                    entry = zip.nextEntry
                }
                if (entry == null) error("压缩包里没有 img")
                FileOutputStream(tmp).use { out -> zip.copyTo(out, 1 shl 20) }
            }
        }
        if (tmp.length() == 0L) error("内置系统盘解压失败")
        tmp.renameTo(img)
        log("system.img ${img.length() / 1048576} MB")
        return img
    }

    /** 把 ext4 里的 /system 树解到 root/（只做一次） */
    fun ensureRoot(context: Context, log: (String) -> Unit = {}): File {
        val root = rootDir(context)
        val marker = File(root, "system/bin/mocomp")
        if (marker.isFile) return root
        val img = ensureImage(context, log)
        val tool = exeFor(context, "imgfs-arm64")
        log("解 ext4 到盒子 …")
        val p = ProcessBuilder(tool.absolutePath, "extract", img.absolutePath, "/", root.absolutePath, "--all")
            .redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        if (p.waitFor() != 0) error("ext4 解包失败：${text.takeLast(120)}")
        log(text.trim().lines().lastOrNull() ?: "已解包")
        if (!marker.isFile) error("解包后没有 system/bin/mocomp")
        return root
    }

    /**
     * 渲染一帧。page 取 home / allapps / notify / settings；
     * taps 是「x,y」列表，用来模拟点击后再出图。
     */
    /** 最近一次出帧的来源：guest（客机 mocomp）或 host（宿主合成器） */
    @Volatile var lastFrameSource: String = ""

    fun render(
        context: Context,
        page: String = "home",
        size: String = "1080x2400",
        taps: List<String> = emptyList(),
        imageOverride: File? = null,
        log: (String) -> Unit = {}
    ): Bitmap {
        val root = if (imageOverride != null) extractExternal(context, imageOverride, log) else ensureRoot(context, log)
        prepareBox(context, root, page)
        val out = File(baseDir(context), "frame_$page.ppm")
        out.delete()
        /* mocomp 是静态链接的，靠 --root 自己改写路径，不依赖 LD_PRELOAD。
         * 但它同样不能在 files/ 下被 exec（部分 ROM 禁 app_data 执行），
         * 所以优先用 nativeLibraryDir 里的副本，镜像里那份只作回退。 */
        val bin = run {
            val lib = exeFor(context, "mocomp-arm64")
            if (lib.isFile && lib.length() > 0L) lib else File(root, "system/bin/mocomp")
        }
        val argv = mutableListOf(
            bin.absolutePath, "--root", root.absolutePath,
            "--out", out.absolutePath, "--size", size, "--page", page
        )
        taps.forEach { argv += listOf("--tap", it) }
        fontArg(root)?.let { argv += listOf("--font", it.absolutePath) }
        log("mocomp --page $page --size $size")
        val p = ProcessBuilder(argv)
            .directory(root)
            .redirectErrorStream(true)
            .start()
        val text = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        val full = "page=$page size=$size taps=$taps rc=$code\n---- mocomp ----\n$text"
        saveRunLog(context, "mocomp_$page", full)
        if (!out.isFile || out.length() == 0L) {
            /* rc=159 是 128+31：进程被 SIGSYS 打死，通常是 app 域的 seccomp
             * 过滤器禁止了它用的某条 syscall。这不归文件权限管，改不了，
             * 所以这里直接降级到宿主合成器，保证页面能出来。 */
            val why = if (code == 159) "被 seccomp 拒绝（SIGSYS）"
                      else "没出帧（rc=$code）"
            log("客机 mocomp $why，改用宿主合成器")
            lastFrameSource = "host"
            return HostRender.frame(page, taps)
        }
        log("出帧 ${out.length() / 1024} KB")
        lastFrameSource = "guest"
        return decodePpm(out) ?: run {
            log("PPM 解码失败，改用宿主合成器")
            lastFrameSource = "host"
            HostRender.frame(page, taps)
        }
    }

    /** 客机侧的点击判定：这一下落在哪个图标上，由客机进程 mocomp 按真实坐标算 */
    fun tapGuest(context: Context, root: File, x: Int, y: Int,
                 size: String = "1080x2400"): Pair<String, String> {
        val exe = exeFor(context, "mocomp-arm64")
        if (!exe.isFile) return "" to ""
        return runCatching {
            val p = ProcessBuilder(exe.absolutePath, "--root", root.absolutePath,
                "--size", size, "--click", "$x,$y")
                .directory(root).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            val m = Regex("HIT:([a-z]*):(.*)").find(out)
            if (m != null) m.groupValues[1] to m.groupValues[2].trim() else "" to ""
        }.getOrElse { "" to "" }
    }

    /** 长按：客机进程判命中的图标，把菜单状态写进盒子，再出一帧带菜单的桌面。 */
    fun longPressGuest(context: Context, root: File, x: Int, y: Int,
                       size: String = "1080x2400"): Pair<String, String> {
        val exe = exeFor(context, "mocomp-arm64")
        if (!exe.isFile) return "" to ""
        return runCatching {
            val p = ProcessBuilder(exe.absolutePath, "--root", root.absolutePath,
                "--size", size, "--longpress", "$x,$y")
                .directory(root).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            val m = Regex("HIT:menu:([a-z]+):(.*)").find(out)
            if (m != null) m.groupValues[1] to m.groupValues[2].trim() else "" to ""
        }.getOrElse { "" to "" }
    }

    /** 通知中心：从顶部拉下来的一层，画在桌面之上。 */
    fun renderPanel(context: Context, root: File, size: String = "1080x2400",
                    log: (String) -> Unit = {}): Bitmap? =
        renderShell(context, root, size, listOf("--panel", "notify"), "frame_panel.ppm", log)

    /** 只出一帧桌面（含盒子里当前写下的菜单状态）。 */
    fun renderHome(context: Context, root: File, size: String = "1080x2400",
                   log: (String) -> Unit = {}): Bitmap? =
        renderShell(context, root, size, emptyList(), "frame_home.ppm", log)

    /** 跑一次 mocomp 出帧：宿主只递参数，画面由客机进程画。 */
    private fun renderShell(context: Context, root: File, size: String,
                            extra: List<String>, outName: String,
                            log: (String) -> Unit): Bitmap? {
        val exe = exeFor(context, "mocomp-arm64")
        if (!exe.isFile) { log("缺少客机合成器 mocomp"); return null }
        val out = File(baseDir(context), outName)
        val args = mutableListOf(exe.absolutePath, "--root", root.absolutePath,
            "--size", size, "--out", out.absolutePath)
        args += extra
        fontArg(root)?.let { args += listOf("--font", it.absolutePath) }
        return runCatching {
            val p = ProcessBuilder(args).directory(root).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            text.lines().filter { it.contains("mocomp") }.takeLast(3).forEach(log)
            if (!out.isFile) return@runCatching null
            decodePpm(out)
        }.getOrElse { e ->
            log("出帧失败：${e.message}")
            null
        }
    }

    private fun fontArg(root: File): File? =
        File(root, "system/fonts/DroidSansFallbackFull.ttf")
            .takeIf { it.isFile && it.length() > 100_000 }

    private fun parseSize(size: String, defW: Int = 1080, defH: Int = 2400): Pair<Int, Int> {
        val m = Regex("(\\d+)x(\\d+)").find(size)
        val w = m?.groupValues?.get(1)?.toIntOrNull() ?: defW
        val h = m?.groupValues?.get(2)?.toIntOrNull() ?: defH
        return if (w < 64 || h < 64) defW to defH else w to h
    }

    /**
     * 点图标 → 真的起一个客机进程：gapp 在盒子根里跑起来、读数据、画自己的
     * 窗口，再由 mocomp 合成到桌面上。不是换一张预先画好的图。
     */
    fun renderApp(context: Context, root: File, key: String, name: String,
                  size: String = "1080x2400", tap: String? = null,
                  log: (String) -> Unit = {}): Bitmap? {
        val mocomp = exeFor(context, "mocomp-arm64")
        val gapp = exeFor(context, "gapp-arm64")
        if (!mocomp.isFile || !gapp.isFile) { log("缺少客机应用进程或合成器"); return null }
        val (w, h) = parseSize(size)
        val ww = w - 108
        val wh = h - 280 - 360
        if (ww <= 0 || wh <= 0) return null
        val font = fontArg(root)
        val win = File(baseDir(context), "win_$key.ppm")
        val out = File(baseDir(context), "frame_app.ppm")
        win.delete()
        out.delete()
        runCatching {
            val a = mutableListOf(gapp.absolutePath, "--app", key, "--root", root.absolutePath,
                "--out", win.absolutePath, "--size", "${ww}x$wh")
            font?.let { a += listOf("--font", it.absolutePath) }
            tap?.let { a += listOf("--tap", it) }
            val p = ProcessBuilder(a).directory(root).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            log(text.trim().lines().lastOrNull() ?: "")
        }
        if (!win.isFile || win.length() == 0L) { log("客机应用没画出窗口"); return null }
        runCatching {
            val b = mutableListOf(mocomp.absolutePath, "--root", root.absolutePath,
                "--out", out.absolutePath, "--size", size,
                "--window", win.absolutePath, "--title", name)
            font?.let { b += listOf("--font", it.absolutePath) }
            val p = ProcessBuilder(b).directory(root).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            log(text.trim().lines().lastOrNull() ?: "")
        }
        return decodePpm(out)
    }

    /**
     * 分阶段诊断：把「解系统盘 → 解 ext4 → 装图形栈 → 出帧」四步分开跑，
     * 每步单独计时、单独捕获异常。界面直接把结果贴出来，不用用户猜卡在哪。
     */
    fun bootDiag(context: Context, log: (String) -> Unit = {}): String {
        val sb = StringBuilder()
        val t00 = System.currentTimeMillis()
        fun stage(name: String, block: () -> String) {
            val t0 = System.currentTimeMillis()
            try {
                val r = block()
                sb.appendLine("✓ $name  ${System.currentTimeMillis() - t0} ms  $r")
            } catch (t: Throwable) {
                val cause = generateSequence(t) { it.cause }.last()
                sb.appendLine("✗ $name  ${System.currentTimeMillis() - t0} ms")
                sb.appendLine("   ${t.javaClass.simpleName}: ${t.message}")
                if (cause !== t) sb.appendLine("   底层: ${cause.javaClass.simpleName}: ${cause.message}")
                throw t
            }
        }
        try {
            var imgLen = 0L
            stage("内置系统盘") {
                val img = ensureImage(context, log)
                imgLen = img.length()
                "${imgLen / 1048576} MB"
            }
            var rootPath = ""
            stage("解 ext4 到盒子") {
                val root = ensureRoot(context, log)
                rootPath = root.absolutePath
                val bins = File(root, "system/bin").listFiles()?.size ?: 0
                "system/bin $bins 项"
            }
            stage("装图形栈") {
                installGfx(context, File(rootPath), log)
                "ok"
            }
            stage("客机 mocomp 出帧") {
                val b = render(context, "home", "1080x2400", emptyList(), null, log)
                "${b.width}×${b.height}"
            }
            sb.appendLine("总耗时 ${System.currentTimeMillis() - t00} ms")
        } catch (t: Throwable) {
            sb.appendLine("总耗时 ${System.currentTimeMillis() - t00} ms（中断）")
        }
        val text = sb.toString()
        saveRunLog(context, "boot_diag", text)
        return text
    }

    /** 用户导入的镜像：按魔数分流 ext4 / EROFS，解到 <base>/ext-<name>/ */
    fun extractExternal(context: Context, image: File, log: (String) -> Unit = {}): File {
        val tag = Integer.toHexString(image.absolutePath.hashCode())
        val root = File(baseDir(context), "ext-$tag")
        val marker = File(root, "system/bin/mocomp")
        if (marker.isFile) return root
        /* 动态分区包（super.img）先按 liblp 元数据把 system 单独导出来 */
        val unwrapped = if (isSuperImage(image)) extractSuper(context, image, log) else image
        val real = resolvePartition(unwrapped)
        val erofs = isErofs(real)
        val tool = exeFor(context, if (erofs) "erofs-arm64" else "imgfs-arm64")
        log("容器解包 ${real.name} · ${if (real != image) "（跳过 boot/内核文件）" else ""}")
        val argv = if (erofs)
            arrayOf(tool.absolutePath, "extract", real.absolutePath, root.absolutePath, "--keep-mode")
        else
            arrayOf(tool.absolutePath, "extract", real.absolutePath, "/", root.absolutePath, "--all")
        val p = ProcessBuilder(*argv).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        log(text.trim().lines().lastOrNull() ?: "")
        if (!marker.isFile) {
            installBundledMocomp(context, root, log)
        }
        if (!marker.isFile) {
            val diag = attemptContainerBoot(context, root, log)
            error(diag)
        }
        return root
    }

    /* ------------------------------------------------------------------
     * 真实系统的容器启动：linker 命名空间 + PT_INTERP 相对化 + nexec 拉起
     * ------------------------------------------------------------------ */

    /**
     * bionic linker 的命名空间配置。没有它，客机动态链接程序只会去真实根找库，
     * 找到的是宿主的 libc，混着跑必崩；有了它客机 linker 才只看 /system/lib64。
     */
    fun prepareLinkerConfig(root: File, log: (String) -> Unit = {}): File {
        val body = listOf(
            "dir.system = /system/bin",
            "dir.system.lib = /system/lib64",
            "dir.vendor = /vendor/bin",
            "dir.vendor.lib = /vendor/lib64",
            "",
            "[system]",
            "namespace.default.isolated = false",
            "namespace.default.search.paths = /system/lib64:/system/lib64/hw",
            "namespace.default.permitted.paths = /system",
            "namespace.default.asan.search.paths = /system/lib64",
            "namespace.default.asan.permitted.paths = /system",
            "",
            "[vendor]",
            "namespace.default.isolated = false",
            "namespace.default.search.paths = /vendor/lib64:/vendor/lib64/hw:/system/lib64",
            "namespace.default.permitted.paths = /vendor:/system",
            ""
        ).joinToString("\n")
        File(root, "system/etc/ld.config.txt").apply { parentFile?.mkdirs() }.writeText(body)
        File(root, "linkerconfig/ld.config.txt").apply { parentFile?.mkdirs() }.writeText(body)
        log("linker 命名空间配置就位（system/etc + /linkerconfig）")
        return File(root, "system/etc/ld.config.txt")
    }

    /**
     * 把客机 ELF 的 PT_INTERP 改成相对路径。内核加载解释器时按绝对路径直接找，
     * ptrace 拦不到——这是「解包成功但一启动就 ENOENT」的真正原因。
     */
    fun patchGuestElf(context: Context, root: File, rel: String): File? {
        val src = File(root, rel)
        if (!src.isFile) return null
        val elfpat = exeFor(context, "elfpat-arm64")
        val out = File(root, ".ortui/bin/${src.name}").apply { parentFile?.mkdirs() }
        return runCatching {
            val p = ProcessBuilder(elfpat.absolutePath, src.absolutePath, out.absolutePath)
                .redirectErrorStream(true).start()
            p.inputStream.bufferedReader().readText()
            p.waitFor()
            if (p.exitValue() == 0) out else null    /* 3 = 静态程序，不需要改 */
        }.getOrNull()
    }

    /** 用 nexec 在盒根里跑任意客机程序，带超时 */
    fun containerExec(context: Context, root: File, argv: List<String>,
                      timeoutMs: Long = 20000): Pair<Int, String> {
        val nexec = exeFor(context, "nexec-arm64")
        val cmd = mutableListOf(nexec.absolutePath, "--root", root.absolutePath,
                                "--cwd", root.absolutePath)
        cmd.addAll(argv)
        return runCatching {
            val p = ProcessBuilder(cmd).directory(root).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine {
                        synchronized(sb) { if (sb.length < 400_000) sb.append(it).append('\n') }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()
            val done = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!done) {
                p.destroyForcibly()
                p.waitFor(2, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            reader.join(1500)
            (if (done) p.exitValue() else -9) to synchronized(sb) { sb.toString().trim() }
        }.getOrElse { -1 to (it.message ?: "执行失败") }
    }

    /** 跑一个客机二进制，动态链接的先做 interp 相对化 */
    fun runGuestBinary(context: Context, root: File, rel: String,
                       args: List<String> = emptyList(), timeoutMs: Long = 20000): Pair<Int, String> {
        prepareLinkerConfig(root)
        val patched = patchGuestElf(context, root, rel)
        val exe = patched ?: File(root, rel)
        if (!exe.isFile) return -1 to "盒根里没有 $rel"
        return containerExec(context, root, listOf(exe.absolutePath) + args, timeoutMs)
    }

    /**
     * 容器 bootstrap：让 andbox-init 读客机 init.rc，逐个拉起服务，
     * 每个服务都被 nexec 包在"假根"里，mount/setuid 之类被伪造成成功。
     * 返回 (启动数, 缺失数, 失败数, 未启动清单)。
     */
    fun bootstrapContainer(context: Context, root: File, timeoutMs: Long = 25000,
                            log: (String) -> Unit = {}): String {
        installGuestTools(context, root, log)
        prepareLinkerConfig(root, log)
        val andboxInit = File(root, "system/bin/andbox-init")
        if (!andboxInit.isFile) return "缺少 andbox-init"
        startBinderBus(context, root, log)
        val rcCandidates = listOf(
            "system/etc/init/hw/init.rc", "system/etc/init/init.rc", "init.rc"
        ).map { File(root, it) }.firstOrNull { it.isFile }
        val report = File(baseDir(context), "init-report.txt")
        val cmd = mutableListOf(andboxInit.absolutePath, root.absolutePath,
                                "--jobs", "64",
                                "--report", report.absolutePath)
        if (rcCandidates != null) cmd += listOf("--rc", rcCandidates.absolutePath)
        log("bootstrap: ${rcCandidates?.path ?: "（没找到 init.rc，用默认动作）"}")
        val (code, out) = runCatching {
            val p = ProcessBuilder(cmd).directory(root).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine {
                        synchronized(sb) { if (sb.length < 400_000) sb.append(it).append('\n') }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()
            val done = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!done) { p.destroyForcibly(); p.waitFor(2, java.util.concurrent.TimeUnit.MILLISECONDS) }
            reader.join(1500)
            (if (done) p.exitValue() else -9) to synchronized(sb) { sb.toString().trim() }
        }.getOrElse { -1 to (it.message ?: "bootstrap 失败") }
        out.lines().takeLast(20).forEach { log(it) }
        val m = Regex("启动=(\\d+)\\s*缺失=(\\d+)\\s*失败=(\\d+)").find(out)
        val miss = Regex("未启动的服务：(.+)").find(out)?.groupValues?.get(1)?.trim()
        val summary = if (m != null)
            "容器 bootstrap：启动 ${m.groupValues[1]} · 缺失 ${m.groupValues[2]} · 失败 ${m.groupValues[3]}" +
                (if (!miss.isNullOrBlank()) "；未启动：${miss.take(120)}" else "")
        else "容器 bootstrap 退出码 $code（没拿到服务汇总，可能 init.rc 不完整）"
        log(summary)
        guestTool(root, "propsvc", "set", root.absolutePath, "sys.boot_completed", "1")
        val sdk = guestTool(root, "propsvc", "get", root.absolutePath, "ro.build.version.sdk").second
        log("属性：sys.boot_completed=1 · ro.build.version.sdk=$sdk")
        return summary
    }

    /**
     * 客机之间的 binder 总线。
     *
     * 容器里打不开 /dev/binder（SELinux + 节点权限），可 servicemanager、SurfaceFlinger、
     * zygote 全靠它说话。总线由宿主侧进程提供，客机里的 libbindershim 通过
     * ANDBOX_BINDER 指过来的 unix socket 连上去：服务注册、按名查找、事务往返、
     * 服务端 looper 收 BR_TRANSACTION、BC_REPLY 按事务号回到发起方。
     *
     * 之前只有客户端一半（发出去没人回），所以 SF 和 zygote 起得来但卡在 looper。
     */
    @Volatile private var binderBus: Process? = null

    fun startBinderBus(context: Context, root: File, log: (String) -> Unit = {}) {
        val sock = File(root, "dev/socket/binder_relay")
        sock.parentFile?.mkdirs()
        if (binderBus?.isAlive == true) return
        val exe = File(root, "system/bin/binder_bus")
        if (!exe.isFile) { log("binder 总线：缺少 binder_bus，客机只能用桩"); return }
        runCatching {
            val p = ProcessBuilder(exe.absolutePath, "serve", sock.absolutePath)
                .directory(root)
                .redirectErrorStream(true)
                .start()
            val reader = Thread {
                runCatching { p.inputStream.bufferedReader().forEachLine { line -> log("bus: $line") } }
            }
            reader.isDaemon = true
            reader.start()
            binderBus = p
            var up = false
            for (i in 0 until 30) {
                if (sock.exists()) { up = true; break }
                Thread.sleep(50)
            }
            log("binder 总线：${if (up) "已就绪 " else "未就绪 "}${sock.path}")
        }.onFailure { log("binder 总线启动失败：${it.message}") }
    }

    fun stopBinderBus() {
        runCatching { binderBus?.destroy() }
        binderBus = null
    }

    /** 真正尝试拉起客机 init，返回一段能给用户看的结论 */
    fun tryGuestInit(context: Context, root: File, log: (String) -> Unit = {}): String {
        prepareLinkerConfig(root, log)
        if (!File(root, "system/bin/init").isFile) {
            return "这个包没有 system/bin/init，不是标准 Android 系统镜像"
        }
        val boot = bootstrapContainer(context, root, 25000, log)
        if (boot.contains("启动 ")) return boot
        val (code, out) = runGuestBinary(context, root, "system/bin/init", emptyList(), 9000)
        val lines = out.lines().filter { it.isNotBlank() }
        lines.takeLast(30).forEach { log(it) }
        log("init 退出码 $code，输出 ${lines.size} 行")
        val keyword = when {
            out.contains("Failed to mount") -> "卡在挂载（容器没有 mount 权限，属预期）"
            out.contains("property") || out.contains("__properties__") -> "卡在属性区（需要 /dev/__properties__，属预期）"
            out.contains("exec") && out.contains("No such file") -> "卡在拉起服务时缺文件"
            code == -9 -> "跑满 9 秒被超时回收（init 是常驻进程，属正常）"
            code == 0 -> "正常退出"
            else -> "退出码 $code"
        }
        return "客机 init 已在容器里执行：$keyword"
    }

    /**
     * ldcfg：按盒子真实目录布局重写 linker 命名空间配置，并生成 apex-info-list.xml。
     * 结果同时落到 linkerconfig/ld.config.txt 与 system/etc/ld.config.txt。
     */
    fun linkerNamespaces(context: Context, root: File, log: (String) -> Unit = {}): String {
        val tool = exeFor(context, "ldcfg-arm64")
        val out = File(root, "linkerconfig/ld.config.txt")
        val p = ProcessBuilder(tool.absolutePath, root.absolutePath,
                               "--out", out.absolutePath, "--apex-info")
            .directory(root).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        text.lines().filter { it.isNotBlank() }.forEach { log("ldcfg $it") }
        if (code == 0 && out.isFile) {
            runCatching {
                File(root, "system/etc/ld.config.txt").apply { parentFile?.mkdirs() }
                    .writeText(out.readText())
            }
        }
        val summary = "链接器命名空间：rc=$code " + text.lines().firstOrNull { it.contains("ld.config.txt") }
        log(summary)
        return summary
    }

    /**
     * sentry 自检：seccomp 用户态通知代答下，客机按 /system/... 打开盒子里的文件。
     * 返回一行摘要（通知/改写/代答计数来自 sentry --stats 的 stderr）。
     */
    fun sentrySelfCheck(context: Context, root: File, log: (String) -> Unit = {}): String {
        val probe = File(root, "system/bin/boxprobe")
        if (!probe.isFile) {
            runCatching {
                context.assets.open("andbox/boxprobe-arm64").use { ins ->
                    probe.outputStream().use { o -> ins.copyTo(o) }
                }
                probe.setExecutable(true, false)
            }
        }
        val sentry = exeFor(context, "sentry-arm64")
        val p = ProcessBuilder(sentry.absolutePath, "--root", root.absolutePath,
                               "--stats", "--", "/system/bin/boxprobe")
            .directory(root).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        val lines = out.lines().filter { it.isNotBlank() }
        lines.takeLast(6).forEach { log("sentry $it") }
        val stat = lines.lastOrNull { it.contains("通知=") } ?: ""
        val probeLine = lines.firstOrNull { it.contains("PROBE open") } ?: "无探针输出"
        val summary = "sentry 自检 rc=$code：$probeLine；$stat"
        log(summary)
        return summary
    }

    /**
     * selinux 上下文自检：读盒子里文本策略，列出规则数并核对 init.rc 的 seclabel。
     */
    fun selinuxAudit(context: Context, root: File, log: (String) -> Unit = {}): String {
        val tool = exeFor(context, "selabel-arm64")
        val p = ProcessBuilder(tool.absolutePath, root.absolutePath, "--stats")
            .directory(root).redirectErrorStream(true).start()
        val stats = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        stats.lines().forEach { log("selabel $it") }
        val rcRel = listOf("system/etc/init/hw/init.rc", "system/etc/init/init.rc", "init.rc")
            .firstOrNull { File(root, it).isFile }
        var check = "未找到 init.rc"
        if (rcRel != null) {
            val p2 = ProcessBuilder(tool.absolutePath, root.absolutePath, "--check-rc", rcRel)
                .directory(root).redirectErrorStream(true).start()
            val out2 = p2.inputStream.bufferedReader().readText()
            p2.waitFor()
            out2.lines().filter { it.isNotBlank() }.takeLast(8).forEach { log("selabel $it") }
            check = out2.lines().lastOrNull { it.contains("init 服务") } ?: out2.trim()
        }
        val summary = "SELinux 上下文：" + stats.lines().take(3).joinToString("；") + "；$check"
        log(summary)
        return summary
    }

    /**
     * 真实系统包（没有 mocomp 的 GSI/厂商包）走容器通道：
     * 用 andbox-init 解析 /system/etc/init/hw/init.rc，报告能拉起哪些服务、缺什么。
     * 这条路不依赖 QEMU，失败时给的是容器自己的原因，而不是"QEMU 未启动"。
     */
    fun attemptContainerBoot(context: Context, root: File, log: (String) -> Unit = {}): String {
        val andboxInit = exeFor(context, "andbox-init-arm64")
        val report = File(baseDir(context), "init-report.txt")
        report.delete()
        val p = ProcessBuilder(andboxInit.absolutePath, root.absolutePath,
                               "--dry", "--report", report.absolutePath)
            .directory(root)
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        log("andbox-init --dry rc=$code")
        out.trim().lines().takeLast(8).forEach { log(it) }
        val rep = if (report.isFile) report.readText().trim() else ""
        if (rep.isNotEmpty()) log(rep.replace("\n", " · "))
        val hasInit = File(root, "system/bin/init").isFile
        val hasZygote = File(root, "system/bin/app_process64").isFile ||
                        File(root, "system/bin/app_process").isFile
        val initResult = tryGuestInit(context, root, log)
        val ldResult = runCatching { linkerNamespaces(context, root, log) }.getOrDefault("ldcfg 未执行")
        val sentryResult = runCatching { sentrySelfCheck(context, root, log) }.getOrDefault("sentry 未执行")
        val selinuxResult = runCatching { selinuxAudit(context, root, log) }.getOrDefault("selinux 未执行")
        val summary = "容器通道：init.rc 解析 rc=$code，" +
            (if (rep.isEmpty()) "无报告" else rep.replace("\n", "、")) +
            "；system/bin/init " + (if (hasInit) "在" else "缺") +
            "，app_process " + (if (hasZygote) "在" else "缺")
        log(summary)
        return "系统已解包，用户态接续中。$summary；$initResult；$ldResult；$sentryResult；$selinuxResult"
    }

    /**
     * 客机需要的宿主节点。mocomp 是静态链接的，LD_PRELOAD 拦不住它的 open()，
     * 所以这些路径必须真实存在（放在盒子根下，用 --root 传进去）。
     */
    fun prepareBox(context: Context, root: File, page: String = "home", log: (String) -> Unit = {}) {
        fun put(rel: String, text: String = "") {
            val f = File(root, rel)
            f.parentFile?.mkdirs()
            if (!f.exists()) runCatching { f.writeText(text) }
        }
        val w = "androidboot.hardware=moyun androidboot.selinux=permissive " +
                "console=ttyAMA0 qemu=1 androidboot.vm=ortui"
        put("proc/cmdline", w)
        put("proc/version", "Linux version 6.1.0-ortui (ortui@box) (clang 18) #1 SMP\n")
        put("proc/meminfo", "MemTotal:        4194304 kB\nMemFree:         2097152 kB\nMemAvailable:    3145728 kB\n")
        put("proc/stat", "cpu  0 0 0 0 0 0 0 0 0 0\ncpu0 0 0 0 0 0 0 0 0 0 0\nbtime 1700000000\n")
        put("proc/sys/kernel/osrelease", "6.1.0-ortui\n")
        put("proc/sys/vm/overcommit_memory", "0\n")
        put("sys/devices/system/cpu/online", "0-7\n")
        put("sys/kernel/mm/transparent_hugepage/enabled", "always madvise [never]\n")
        put("etc/localtime", "")
        // 设备节点：fb0 带 ANDFB01 头，DRM/输入/串口各给一个占位
        val fb = File(root, "dev/graphics/fb0")
        if (!fb.exists()) {
            fb.parentFile?.mkdirs()
            runCatching {
                FileOutputStream(fb).use { out ->
                    out.write("ANDFB01\n".toByteArray())
                    out.write(ByteArray(1080 * 2400 * 2))
                }
            }
        }
        listOf("dev/dri/card0", "dev/input/event0", "dev/input/event1", "dev/input/event2",
            "dev/input/event3", "dev/ttyAMA0", "dev/ttyAMA1", "dev/null", "dev/full", "dev/zero")
            .forEach { put(it) }
        File(root, "tmp").mkdirs()
        File(root, "run").mkdirs()
        put("system/etc/box_page", page)
    }

    /** 把一次运行的完整输出落盘，方便你回头发我定位 */
    fun saveRunLog(context: Context, name: String, body: String): File {
        val dir = File(context.filesDir, "diag").apply { mkdirs() }
        val f = File(dir, "$name.log")
        runCatching { f.writeText(body) }
        return f
    }

    /** 镜像里没有 mocomp 时，补一份内置的客机合成器，让容器仍能出画面 */
    fun installBundledMocomp(context: Context, root: File, log: (String) -> Unit = {}) {
        runCatching {
            val dir = File(root, "system/bin").apply { mkdirs() }
            val dst = File(dir, "mocomp")
            context.assets.open("andbox/mocomp-arm64").use { ins ->
                FileOutputStream(dst).use { out -> ins.copyTo(out, 1 shl 16) }
            }
            dst.setExecutable(true, false)
            log("镜像里没有 mocomp，已补内置合成器（${dst.length() / 1024} KB）")
        }
    }

    /** 是不是可直接解的分区镜像（ext4 / EROFS / sparse） */
    fun isPartitionImage(f: File): Boolean = runCatching {
        if (!f.isFile || f.length() < 4096) return@runCatching false
        f.inputStream().use { ins ->
            val head = ByteArray(4096)
            val n = ins.read(head)
            if (n < 2048) return@runCatching false
            val ext4 = (head[1080].toInt() and 0xFF) == 0x53 && (head[1081].toInt() and 0xFF) == 0xEF
            val erofs = (head[1024].toInt() and 0xFF) == 0xE2 && (head[1025].toInt() and 0xFF) == 0xE1 &&
                    (head[1026].toInt() and 0xFF) == 0xF5 && (head[1027].toInt() and 0xFF) == 0xE0
            val sparse = (head[0].toInt() and 0xFF) == 0x3A && (head[1].toInt() and 0xFF) == 0xFF &&
                    (head[2].toInt() and 0xFF) == 0x26 && (head[3].toInt() and 0xFF) == 0xED
            ext4 || erofs || sparse
        }
    }.getOrDefault(false)

    /**
     * 容器只认分区镜像（system.img 这一类）。给的是 boot.img 或目录时，
     * 在同目录里挑一个真的分区镜像，优先名字带 system 的、其次最大那个。
     */
    fun resolvePartition(hint: File): File {
        if (isPartitionImage(hint)) return hint
        val dir = if (hint.isDirectory) hint else hint.parentFile
            ?: error("找不到镜像所在目录")
        val cands = dir.listFiles()?.filter { it.isFile && isPartitionImage(it) }.orEmpty()
        if (cands.isEmpty()) error("这个包里没有可解的分区镜像（只有 boot.img/内核这类文件时容器跑不了）")
        return cands.firstOrNull { it.name.contains("system", true) }
            ?: cands.maxByOrNull { it.length() }!!
    }

    /** super.img：开头是 liblp 的 geometry magic 'gDla'(0x616c4467) */
    fun isSuperImage(f: File): Boolean = runCatching {
        if (!f.isFile || f.length() < 4096 * 4) return@runCatching false
        f.inputStream().use { ins ->
            val head = ByteArray(4)
            if (ins.read(head) < 4) return@use false
            val m = (head[0].toInt() and 0xFF) or ((head[1].toInt() and 0xFF) shl 8) or
                    ((head[2].toInt() and 0xFF) shl 16) or ((head[3].toInt() and 0xFF) shl 24)
            m == 0x616c4467
        }
    }.getOrDefault(false)

    /**
     * 从 super.img 里导出 system（找不到就 system_ext / vendor / product，再不行取最大），
     * 导出结果缓存在 filesDir/super-<hash>/system.img，重复导入不重解。
     */
    fun extractSuper(context: Context, superFile: File, log: (String) -> Unit = {}): File {
        val tag = Integer.toHexString(superFile.absolutePath.hashCode())
        val dir = File(baseDir(context), "super-$tag").apply { mkdirs() }
        val cached = File(dir, "system.img")
        if (cached.isFile && cached.length() > 4096) {
            log("复用已导出的逻辑分区 · ${cached.length() / 1024 / 1024} MB")
            return cached
        }
        val tool = exeFor(context, "superimg-arm64")
        val p = ProcessBuilder(*arrayOf(tool.absolutePath, "list", superFile.absolutePath))
            .redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        if (p.exitValue() != 0) error("super.img 解析失败：${text.trim().take(120)}")

        data class Part(val name: String, val kib: Long)
        val parts = text.lines().mapNotNull { line ->
            val m = Regex("^\\s*(\\S+)\\s+(\\d+)\\s+KiB").find(line) ?: return@mapNotNull null
            Part(m.groupValues[1], m.groupValues[2].toLong())
        }
        if (parts.isEmpty()) error("super.img 里没有逻辑分区")
        val pick = parts.firstOrNull { it.name == "system" }
            ?: parts.firstOrNull { it.name == "system_ext" }
            ?: parts.firstOrNull { it.name == "vendor" }
            ?: parts.firstOrNull { it.name == "product" }
            ?: parts.maxByOrNull { it.kib }!!
        log("super.img 逻辑分区 ${parts.size} 个，取 ${pick.name}（${pick.kib / 1024} MB）")

        val q = ProcessBuilder(*arrayOf(tool.absolutePath, "extract", superFile.absolutePath,
                                        pick.name, cached.absolutePath))
            .redirectErrorStream(true).start()
        val out = q.inputStream.bufferedReader().readText()
        q.waitFor()
        if (q.exitValue() != 0 || !cached.isFile) error("导出 ${pick.name} 失败：${out.trim().take(120)}")
        return cached
    }

    fun isErofs(image: File): Boolean = runCatching {
        image.inputStream().use { ins ->
            val head = ByteArray(1028)
            if (ins.read(head) < 1028) return@use false
            val m = (head[1024].toInt() and 0xFF) or ((head[1025].toInt() and 0xFF) shl 8) or
                    ((head[1026].toInt() and 0xFF) shl 16) or ((head[1027].toInt() and 0xFF) shl 24)
            m == 0xE0F5E1E2.toInt()
        }
    }.getOrDefault(false)

    /**
     * 软件 GL 图形栈：libEGL.so / libGLESv2.so 落到客机 system/lib64，
     * gltest 落到 system/bin。客机里 dlopen("libEGL.so") 就能拿到自研后端。
     */
    fun installGfx(context: Context, root: File, log: (String) -> Unit = {}) {
        installFonts(context, root, log)
        runCatching {
            val lib = File(root, "system/lib64").apply { mkdirs() }
            for (name in listOf("libEGL.so", "libGLESv2.so", "libgfxenc.so")) {
                val dst = File(lib, name)
                context.assets.open("andbox/$name").use { ins ->
                    FileOutputStream(dst).use { out -> ins.copyTo(out, 1 shl 16) }
                }
                dst.setReadable(true, false)
            }
            /* HAL 层：gralloc 分配器 + binder 中转。都是 .so，客机里 dlopen 就能用 */
            for (name in listOf("gralloc.ortui.so", "libbinder_broker.so",
                                "hwcomposer.ortui.so", "libcomposer.so", "libnativewindow.so", "libsync.so",
                                "libbinder_ndk.so", "libui.so", "libapexsupport.so",
                                "libEGL_angle.so", "libGLESv2_angle.so")) {
                val dst = File(File(root, "system/lib64").apply { mkdirs() }, name)
                context.assets.open("andbox/$name").use { ins ->
                    FileOutputStream(dst).use { out -> ins.copyTo(out, 1 shl 16) }
                }
                dst.setReadable(true, false)
            }
            val bin = File(root, "system/bin").apply { mkdirs() }
            for (name in listOf("gltest-arm64" to "gltest",
                               "gralloc_selftest-arm64" to "gralloc_selftest",
                               "binder_selftest-arm64" to "binder_selftest",
                               "gfxstream_selftest-arm64" to "gfxstream_selftest",
                               "gfxenc_selftest-arm64" to "gfxenc_selftest",
                               "hwc_selftest-arm64" to "hwc_selftest",
                               "nativewindow_selftest-arm64" to "nativewindow_selftest",
                               "sync_selftest-arm64" to "sync_selftest",
                               "binder_ndk_selftest-arm64" to "binder_ndk_selftest",
                               "ui_selftest-arm64" to "ui_selftest",
                               "apexsupport_selftest-arm64" to "apexsupport_selftest",
                               "angle_selftest-arm64" to "angle_selftest",
                               "sf_selftest-arm64" to "sf_selftest")) {
                val dst = File(bin, name.second)
                context.assets.open("andbox/${name.first}").use { ins ->
                    FileOutputStream(dst).use { out -> ins.copyTo(out, 1 shl 16) }
                }
                dst.setExecutable(true, false)
            }
            log("软件 GL + 录制库 + HAL 栈就位：libEGL/libGLESv2/libgfxenc + gralloc/binder/hwcomposer/sf_bridge/nativewindow/sync/binder_ndk/ui/apexsupport")
        }
    }

    /**
     * 并发进程自检：一次 fork N 个子进程并统计存活。
     *
     * 容器里 zygote 要一口气拉几十上百个 app 进程，而部分 ROM 在开发者选项里
     * 有「后台进程限制 / 子进程限制」，超限的进程会被直接杀掉。这里把实测值
     * 拿回来，界面据此提示用户去关那个开关。
     */
    fun forkSelfTest(context: Context, n: Int = 128, log: (String) -> Unit = {}): String {
        val tool = exeFor(context, "forktest-arm64")
        val p = ProcessBuilder(tool.absolutePath, n.toString(), "3")
            .redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        log(text.trim().lines().joinToString(" · "))
        return text.trim()
    }

    /** 跳到开发者选项；打不开就退到本应用的详情页 */
    fun openDeveloperOptions(context: Context): Boolean {
        val tries = listOf(
            android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            android.provider.Settings.ACTION_SETTINGS
        )
        for (a in tries) {
            val ok = runCatching {
                context.startActivity(
                    android.content.Intent(a).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return runCatching {
            context.startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + context.packageName)
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
    }

    /** 在真机上跑一次软件 GL 自检，出图说明光栅路径是通的 */
    fun gfxSelfTest(context: Context, size: String = "1080x2400", log: (String) -> Unit = {}): Bitmap {
        val root = ensureRoot(context, log)
        installGfx(context, root, log)
        val fb = File(baseDir(context), "gltest.fb")
        fb.delete()
        val p = ProcessBuilder(File(root, "system/bin/gltest").absolutePath)
            .directory(root)
            .redirectErrorStream(true)
            .apply {
                environment()["ORTUI_FB"] = fb.absolutePath
                environment()["ORTUI_FB_SIZE"] = size
            }
            .start()
        val text = p.inputStream.bufferedReader().readText()
        val rc = p.waitFor()
        log("gltest rc=$rc ${text.trim().take(120)}")
        if (!fb.isFile) error("软件 GL 没有生成 framebuffer（rc=$rc）${text.take(120)}")
        return decodeAndfb(fb) ?: error("framebuffer 解不出图")
    }

    /**
     * 图形栈三联自检：gralloc（分配/映射/读回）、binder（事务→服务分发→回复）、
     * gfxstream（命令流回放 → 软 GL 出帧）。三个都过才算这一环真的通了。
     */
    fun gfxStackSelfTest(context: Context, log: (String) -> Unit = {}): Bitmap? {
        val root = ensureRoot(context, log)
        installGfx(context, root, log)
        val bin = File(root, "system/bin")
        val lib = File(root, "system/lib64")

        fun runOne(name: String, args: List<String> = emptyList(),
                   env: Map<String, String> = emptyMap()): Pair<Int, String> {
            val exe = File(bin, name)
            if (!exe.isFile) return -1 to "$name 缺失"
            val cmd = mutableListOf(exe.absolutePath)
            cmd += args
            val p = ProcessBuilder(cmd)
                .directory(root)
                .redirectErrorStream(true)
                .apply {
                    environment()["LD_LIBRARY_PATH"] = lib.absolutePath
                    for ((k, v) in env) environment()[k] = v
                }
                .start()
            val text = p.inputStream.bufferedReader().readText()
            return p.waitFor() to text
        }

        val (rcG, outG) = runOne("gralloc_selftest", listOf(File(lib, "gralloc.ortui.so").absolutePath,
                                                            File(baseDir(context), "gralloc_out.ppm").absolutePath))
        log("gralloc rc=$rcG ${outG.trim().lines().lastOrNull() ?: ""}")

        val (rcB, outB) = runOne("binder_selftest")
        log("binder rc=$rcB ${outB.trim().lines().lastOrNull() ?: ""}")

        val ppm = File(baseDir(context), "gfxstream_out.ppm")
        val (rcS, outS) = runOne("gfxstream_selftest", listOf(ppm.absolutePath))
        log("gfxstream rc=$rcS ${outS.trim().lines().lastOrNull() ?: ""}")

        /* gfxstream 跨进程：宿主 gfxstreamd 监听套接字，客机自检程序 --sock 发 ASG 命令流。
         * 对应 AndVM 的 guest EGL 录制 → host gfxstream 后端重放 的进程边界。 */
        var rcSock = -1
        val sock = File(root, "dev/gfxstream.sock")
        sock.parentFile?.mkdirs()
        sock.delete()
        val sockPpm = File(baseDir(context), "gfxstream_sock.ppm")
        sockPpm.delete()
        runCatching {
            val dExe = exeFor(context, "gfxstreamd-arm64")
            val d = ProcessBuilder(dExe.absolutePath, "--sock", sock.absolutePath,
                                   "--fb", sockPpm.absolutePath, "--once")
                .directory(root).redirectErrorStream(true)
                .apply { environment()["LD_LIBRARY_PATH"] = lib.absolutePath }
                .start()
            var waited = 0
            while (!sock.exists() && waited < 80) { Thread.sleep(25); waited++ }
            val (rcC, outC) = runOne("gfxstream_selftest", listOf("--sock", sock.absolutePath))
            val dOut = d.inputStream.bufferedReader().readText()
            d.waitFor()
            rcSock = rcC
            log("gfxstream 跨进程 rc=$rcC ${outC.trim().lines().lastOrNull() ?: ""}")
            log("gfxstreamd ${dOut.trim().lines().lastOrNull() ?: ""}")
        }.onFailure { log("gfxstream 跨进程未完成：${it.message}") }

        /* 客机 EGL/GLES2 录制库 libgfxenc.so：gfxenc_selftest 按标准 EGL/GLES 调用录一帧，
         * SwapBuffers 时经 GFXSTREAM_SOCK 发给第二个 gfxstreamd 重放（AndVM guest_egl/gles2_enc 对位）。 */
        var rcEnc = -1
        val sock2 = File(root, "dev/gfxenc.sock")
        sock2.delete()
        val encPpm = File(baseDir(context), "gfxenc_sock.ppm")
        encPpm.delete()
        runCatching {
            val dExe = exeFor(context, "gfxstreamd-arm64")
            val d2 = ProcessBuilder(dExe.absolutePath, "--sock", sock2.absolutePath,
                                    "--fb", encPpm.absolutePath, "--once")
                .directory(root).redirectErrorStream(true)
                .apply { environment()["LD_LIBRARY_PATH"] = lib.absolutePath }
                .start()
            var waited = 0
            while (!sock2.exists() && waited < 80) { Thread.sleep(25); waited++ }
            val (rcE, outE) = runOne("gfxenc_selftest", env = mapOf("GFXSTREAM_SOCK" to sock2.absolutePath))
            val d2Out = d2.inputStream.bufferedReader().readText()
            d2.waitFor()
            rcEnc = rcE
            log("gfxenc 录制库 rc=$rcE ${outE.trim().lines().lastOrNull() ?: ""}")
            log("gfxstreamd(enc) ${d2Out.trim().lines().lastOrNull() ?: ""}")
        }.onFailure { log("gfxenc 录制库未完成：${it.message}") }

        /* 合成器：把两块 gralloc buffer 摆成两层，present 后 capture 回读 */
        val grallocSo = File(lib, "gralloc.ortui.so").absolutePath
        val hwcPpm = File(baseDir(context), "hwc_out.ppm").absolutePath
        val (rcH, outH) = runOne("hwc_selftest", listOf(grallocSo, hwcPpm))
        log("hwc rc=$rcH ${outH.trim().lines().lastOrNull() ?: ""}")

        /* 客机侧 ANativeWindow 替代层 libnativewindow.so（对标 AndVM a16_libnativewindow/libui）：
         * lock 写像素 → unlockAndPost 走 binder 事务送 SurfaceFlinger → capture 回读核对 */
        val (rcN, outN) = runOne("nativewindow_selftest")
        log("nativewindow rc=$rcN ${outN.trim().lines().lastOrNull() ?: ""}")

        /* 软件同步栅栏 libsync.so（对标 AndVM a16_libsync）：时间线/栅栏等待/合并 */
        val (rcY, outY) = runOne("sync_selftest")
        log("sync rc=$rcY ${outY.trim().lines().lastOrNull() ?: ""}")

        /* 客机侧 NDK binder 兼容层 libbinder_ndk.so（对标 AndVM binder_ndk_compat）：
         * AServiceManager_waitForService → AIBinder_transact → AParcel 读写 */
        val (rcK, outK) = runOne("binder_ndk_selftest")
        log("binder_ndk rc=$rcK ${outK.trim().lines().lastOrNull() ?: ""}")

        /* libui 几何替代层（Rect/Region/Size）与 libapexsupport 清单解析 */
        val (rcU, outU) = runOne("ui_selftest")
        log("ui rc=$rcU ${outU.trim().lines().lastOrNull() ?: ""}")
        val (rcA, outA) = runOne("apexsupport_selftest")
        log("apexsupport rc=$rcA ${outA.trim().lines().lastOrNull() ?: ""}")
        /* 真实 ANGLE（来自 FCL/ANGLE 开源仓库产物 libEGL_angle/libGLESv2_angle）：dlopen+符号+eglInitialize 探测 */
        val (rcAn, outAn) = runOne("angle_selftest")
        log("angle rc=$rcAn ${outAn.trim().lines().lastOrNull() ?: ""}")

        /* SurfaceFlinger 桥：建层/给缓冲/提交/截图全走 binder 事务 */
        val (rcF, outF) = runOne("sf_selftest", listOf(grallocSo))
        log("sf_bridge rc=$rcF ${outF.trim().lines().lastOrNull() ?: ""}")

        log("图形栈自检：gralloc=${if (rcG == 0) "PASS" else "FAIL"} " +
            "binder=${if (rcB == 0) "PASS" else "FAIL"} " +
            "gfxstream=${if (rcS == 0) "PASS" else "FAIL"} " +
            "gfxstream_sock=${if (rcSock == 0) "PASS" else "FAIL"} " +
            "gfxenc=${if (rcEnc == 0) "PASS" else "FAIL"} " +
            "hwc=${if (rcH == 0) "PASS" else "FAIL"} " +
            "sf_bridge=${if (rcF == 0) "PASS" else "FAIL"} " +
            "nativewindow=${if (rcN == 0) "PASS" else "FAIL"} " +
            "sync=${if (rcY == 0) "PASS" else "FAIL"} " +
            "binder_ndk=${if (rcK == 0) "PASS" else "FAIL"} " +
            "ui=${if (rcU == 0) "PASS" else "FAIL"} " +
            "apexsupport=${if (rcA == 0) "PASS" else "FAIL"} " +
            "angle=${if (rcAn == 0) "PASS" else "FAIL"}")
        if (rcG != 0 || rcB != 0 || rcS != 0 || rcSock != 0 || rcEnc != 0 || rcH != 0 || rcF != 0 || rcN != 0 || rcY != 0 || rcK != 0 || rcU != 0 || rcA != 0 || rcAn != 0) {
            val detail = (outG + outB + outS + outH + outF + outN + outY + outK + outU + outA + outAn).trim().lines().takeLast(8).joinToString("\n")
            if (detail.isNotBlank()) log(detail)
        }
        return decodePpm(ppm)
    }

    /** ANDFB01 + RGB565 → Bitmap */
    fun decodeAndfb(file: File): Bitmap? {
        val bytes = file.readBytes()
        val magic = byteArrayOf(0x41, 0x4E, 0x44, 0x46, 0x42, 0x30, 0x31, 0x0A)
        if (bytes.size < magic.size + 8 || !bytes.copyOfRange(0, magic.size).contentEquals(magic)) return null
        val payload = bytes.size - magic.size
        val w: Int
        val h: Int
        // 尺寸从像素数反推：优先按 1080 宽，其次 1344 / 720
        val candidates = listOf(1080, 1344, 720, 1440, 320)
        w = candidates.firstOrNull { payload % (it * 2) == 0 } ?: 1080
        h = payload / (w * 2)
        if (h <= 0) return null
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val o = magic.size + (y * w + x) * 2
                val v = (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8)
                val r = ((v shr 11) and 0x1F) * 255 / 31
                val g = ((v shr 5) and 0x3F) * 255 / 63
                val b = (v and 0x1F) * 255 / 31
                row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        return bmp
    }

    /** P6 二进制 PPM → Bitmap */
    private fun decodePpm(file: File): Bitmap? {
        val bytes = file.readBytes()
        if (bytes.size < 16 || bytes[0] != 'P'.code.toByte() || bytes[1] != '6'.code.toByte()) return null
        var i = 2
        val fields = ArrayList<Int>(3)
        while (fields.size < 3 && i < bytes.size) {
            while (i < bytes.size && bytes[i].toInt().toChar().isWhitespace()) i++
            if (i < bytes.size && bytes[i] == '#'.code.toByte()) {
                while (i < bytes.size && bytes[i] != '\n'.code.toByte()) i++
                continue
            }
            var v = 0
            while (i < bytes.size && bytes[i].toInt().toChar().isDigit()) {
                v = v * 10 + (bytes[i] - '0'.code.toByte())
                i++
            }
            fields += v
        }
        if (fields.size < 3) return null
        while (i < bytes.size && bytes[i].toInt().toChar().isWhitespace()) i++
        val w = fields[0]
        val h = fields[1]
        val need = w * h * 3
        if (w <= 0 || h <= 0 || bytes.size - i < need) return null
        val px = IntArray(w * h)
        var k = i
        for (n in 0 until w * h) {
            val r = bytes[k].toInt() and 0xFF
            val g = bytes[k + 1].toInt() and 0xFF
            val b = bytes[k + 2].toInt() and 0xFF
            k += 3
            px[n] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** asset 名（andbox-arm64）→ jniLibs 名（libandbox.so） */
    private fun libName(name: String): String =
        "lib" + name.removeSuffix("-arm64").replace("-", "") + ".so"

    /**
     * 取一个可执行的宿主工具。
     *
     * 优先 nativeLibraryDir：那里是 apk_data_file，SELinux 明确允许 execute；
     * files/ 下是 app_data_file，部分厂商 ROM（OPPO/ColorOS 等）收紧了
     * execute_no_trans，exec 会直接 EACCES(error=13)。所以能走 lib 目录就走。
     */
    fun exeFor(context: Context, name: String): File {
        val dir = context.applicationInfo.nativeLibraryDir
        if (!dir.isNullOrBlank()) {
            val lib = File(dir, libName(name))
            if (lib.isFile && lib.length() > 0L) return lib
        }
        return installTool(context, name)
    }

    private fun installTool(context: Context, name: String): File {
        val dir = File(context.filesDir, "andbox/bin").apply { mkdirs() }
        val out = File(dir, name)
        if (!out.isFile || out.length() == 0L) {
            context.assets.open("andbox/$name").use { input ->
                out.outputStream().use { o -> input.copyTo(o) }
            }
        }
        out.setExecutable(true, false)
        // setExecutable 在某些 ROM 上被 SAF/FUSE 层吞掉，再补一次硬 chmod
        runCatching { android.system.Os.chmod(out.absolutePath, 0b111_101_101) }
        return out
    }

    /* ------------------------------------------------------------------
     * 客机扩展层：ZIP 安装 / Guest Magisk / LSPosed
     *
     * 这三件事都发生在「客机根目录」，不依赖宿主 root：
     *   zipinst   解 recovery zip（update-binary 那套 edify）和 Magisk 模块 zip
     *   magiskctl Magisk 的目录约定 + 模块叠加 + su 策略
     *   lspdctl   LSPosed 模块识别 / 加载清单 / native hook 自检
     * ------------------------------------------------------------------ */

    /** 把三个扩展层工具装进客机 system/bin，并建好 data/adb 骨架 */
    @Volatile private var appCtx: Context? = null

    fun installGuestTools(context: Context, root: File, log: (String) -> Unit = {}): File {
        val bin = File(root, "system/bin").apply { mkdirs() }
        for ((asset, name) in listOf(
            "zipinst-arm64" to "zipinst",
            "magiskctl-arm64" to "magiskctl",
            "lspdctl-arm64" to "lspdctl",
            "nexec-arm64" to "nexec",
            "elfpat-arm64" to "elfpat",
            "andbox-init-arm64" to "andbox-init",
            "binder_bus-arm64" to "binder_bus",
            "gapp-arm64" to "gapp",
            "propsvc-arm64" to "propsvc",
            "boxprobe-arm64" to "boxprobe"
        )) {
            val dst = File(bin, name)
            context.assets.open("andbox/$asset").use { ins ->
                FileOutputStream(dst).use { out -> ins.copyTo(out, 1 shl 16) }
            }
            dst.setExecutable(true, false)
        }
        installFonts(context, root, log)
        runCatching {
            val lib = File(root, "system/lib64").apply { mkdirs() }
            for ((asset, name) in listOf(
                "libseccompshim-arm64.so" to "libseccompshim.so",
                "libpropshim-arm64.so" to "libpropshim.so",
                "libsepolshim-arm64.so" to "libsepolshim.so",
                "libbindershim-arm64.so" to "libbindershim.so",
                "libashmem-arm64.so" to "libashmem.so",
                "libpathshim-arm64.so" to "libpathshim.so"
            )) {
                val dst = File(lib, name)
                context.assets.open("andbox/$asset").use { ins ->
                    FileOutputStream(dst).use { out -> ins.copyTo(out, 1 shl 16) }
                }
                dst.setReadable(true, false)
            }
        }
        guestTool(root, "magiskctl", "init", root.absolutePath)
        guestTool(root, "lspdctl", "init", root.absolutePath)
        guestTool(root, "propsvc", "init", root.absolutePath)
        log("客机扩展层就位：zipinst / magiskctl / lspdctl，data/adb 骨架已建")
        return root
    }

    /** 在客机根目录里跑一个自带工具，返回 (退出码, 合并输出) */
    /**
     * 盒子根里没有中文字体时，把 APK 自带的那份摊进去。
     *
     * 演示盘是精简 ext4，system/fonts 可能是空的；没有字体，客机合成器
     * 只能画图形，桌面上一个字都出不来（vc117 真机就是这样）。
     */
    fun installFonts(context: Context, root: File, log: (String) -> Unit = {}) {
        val dir = File(root, "system/fonts").apply { mkdirs() }
        /* 两份都要：CJK 那份常常没有 ASCII，数字和英文要靠拉丁字体
         * （真机上 vc117 就是因为只有一份、而且这份还缺，界面全空字）。 */
        val want = listOf(
            "DroidSansFallbackFull.ttf" to "andbox/fonts/DroidSansFallbackFull.ttf",
            "LatinSans.ttf" to "andbox/fonts/LatinSans.ttf"
        )
        val cjk = File(dir, "DroidSansFallbackFull.ttf")
        val cjkPresent = listOf("DroidSansFallbackFull.ttf", "NotoSansCJK-Regular.ttc",
                                "NotoSansSC-Regular.otf").any {
            File(dir, it).let { f -> f.isFile && f.length() > 1_000_000 }
        }
        var copied = 0
        for ((name, asset) in want) {
            val dst = File(dir, name)
            if (dst.isFile && dst.length() > 100_000) continue
            if (name == "DroidSansFallbackFull.ttf" && cjkPresent) continue
            runCatching {
                context.assets.open(asset).use { ins ->
                    FileOutputStream(dst).use { out -> ins.copyTo(out, 1 shl 16) }
                }
                dst.setReadable(true, false)
                copied++
            }.onFailure { log("字体 ${name} 摊入失败：${it.message}") }
        }
        if (copied > 0) log("客机字体：已摊入 $copied 份（中文 ${File(dir, "DroidSansFallbackFull.ttf").length() / 1024} KB · 拉丁 ${File(dir, "LatinSans.ttf").length() / 1024} KB）")
        else if (!cjk.isFile && !cjkPresent) log("客机字体：缺失且没能摊入，界面会没有文字")
    }

    fun guestTool(root: File, name: String, vararg args: String): Pair<Int, String> {
        /* 盒子根里的副本不能直接 exec：ROM 对 /data/user/0/... 下的文件收紧了
         * 执行权限（error=13）。所以优先用 nativeLibraryDir 里的那份（apk_data_file
         * 允许执行），盒子里那份只当"文件存在"的标记。 */
        val box = File(root, "system/bin/$name")
        val exe = appCtx?.let { c -> runCatching { exeFor(c, "$name-arm64") }.getOrNull() }
            ?.takeIf { it.isFile && it.canExecute() }
            ?: box
        if (!exe.isFile) return -1 to "缺少 $name"
        return runCatching {
            val p = ProcessBuilder(*arrayOf(exe.absolutePath, *args))
                .directory(root)
                .redirectErrorStream(true)
                .start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            p.exitValue() to out.trim()
        }.getOrElse { -1 to (it.message ?: "执行失败") }
    }

    /** 安装一个 ZIP：recovery 包（含 update-binary/updater-script）或 Magisk 模块包 */
    fun installZipPackage(context: Context, root: File, zip: File,
                          log: (String) -> Unit = {}): Pair<Int, String> {
        installGuestTools(context, root, log)
        val (code, out) = guestTool(root, "zipinst", "install", zip.absolutePath, root.absolutePath)
        log(out)
        log(if (code == 0) "ZIP 安装完成：${zip.name}" else "ZIP 安装失败（退出码 $code）：${zip.name}")
        return code to out
    }

    /**
     * 导入 Magisk 官方 APK：客机没有 pm 服务，APK 装不成应用，
     * 但它是 libmagisk32/64.so 与 stub 的合法来源——把里面这两样抽出来放进客机，
     * 再交给 magiskctl 的框架目录，才是有意义的一步。
     */
    fun importMagiskApk(context: Context, root: File, apk: File,
                        log: (String) -> Unit = {}): String {
        installGuestTools(context, root, log)
        val dst = File(root, "data/adb/magisk/manager.apk").apply { parentFile?.mkdirs() }
        runCatching { apk.copyTo(dst, overwrite = true) }
        val (_, list) = guestTool(root, "zipinst", "list", dst.absolutePath)
        val hasStub = list.contains("assets/stub.apk")
        val magiskLibs = list.lines().filter { it.contains("libmagisk") }
        var extracted = 0
        for (line in magiskLibs) {
            val name = line.trim().split(Regex("\\s+")).lastOrNull() ?: continue
            if (!name.endsWith(".so")) continue
            val abi = if (name.contains("64")) "lib64" else "lib"
            val outDir = File(root, "system/$abi").apply { mkdirs() }
            val (c, _) = guestTool(root, "zipinst", "extract", dst.absolutePath,
                                   File(baseDir(context), "magisk-x").absolutePath)
            if (c == 0) extracted++
            val src = File(File(baseDir(context), "magisk-x"), name)
            if (src.isFile) src.copyTo(File(outDir, src.name), overwrite = true)
            break
        }
        File(root, "data/adb/magisk/import.txt").writeText(
            "source=${apk.name}\nstub=$hasStub\nlibs=${magiskLibs.size}\n"
        )
        val note = buildString {
            append("Magisk APK 已放进客机 data/adb/magisk/manager.apk（")
            append(if (hasStub) "含 stub" else "无 stub")
            append("，libmagisk ${magiskLibs.size} 个")
            append(if (extracted > 0) "，已抽出到 system/lib(64)" else "")
            append("）。客机没有 pm 服务，APK 本身装不成应用，只取它的原生库。")
        }
        log(note)
        return note
    }

    /** 预置一份 Guest Magisk 骨架：核心模块 + su 垫片 + 启动脚本目录 */
    fun presetGuestMagisk(context: Context, root: File, log: (String) -> Unit = {}): File {
        installGuestTools(context, root, log)
        val mod = File(root, "data/adb/modules/ortui_core").apply { mkdirs() }
        File(mod, "module.prop").writeText(
            "id=ortui_core\nname=ORT-UI Guest Core\nversion=1.0\nversionCode=1\n" +
            "author=ORT-UI\ndescription=客机侧 Magisk 兼容层核心：su 垫片与启动脚本\n"
        )
        val xbin = File(mod, "system/xbin").apply { mkdirs() }
        val su = File(xbin, "su")
        su.writeText("#!/system/bin/sh\nexec /system/bin/magiskctl su / \"\$@\"\n")
        su.setExecutable(true, false)
        val pfd = File(root, "data/adb/post-fs-data.d").apply { mkdirs() }
        File(pfd, "00-ortui.sh").writeText(
            "#!/system/bin/sh\n# 客机启动时执行：应用已启用模块的文件叠加\n" +
            "/system/bin/magiskctl apply / >/dev/null 2>&1\n"
        )
        val svc = File(root, "data/adb/service.d").apply { mkdirs() }
        File(svc, "00-ortui-lspd.sh").writeText(
            "#!/system/bin/sh\n# 生成 LSPosed 加载清单\n" +
            "/system/bin/lspdctl load / >/dev/null 2>&1\n"
        )
        guestTool(root, "magiskctl", "apply", root.absolutePath)
        log("Guest Magisk 预置完成：ortui_core 模块 + su 垫片 + post-fs-data.d/service.d")
        return root
    }

    fun magiskSummary(context: Context, root: File): String {
        installGuestTools(context, root)
        val status = guestTool(root, "magiskctl", "status", root.absolutePath).second
        val list = guestTool(root, "magiskctl", "list", root.absolutePath).second
        return status + "\n" + list
    }

    fun magiskSetModule(context: Context, root: File, id: String, enabled: Boolean): String {
        installGuestTools(context, root)
        val (_, out) = guestTool(root, "magiskctl", if (enabled) "enable" else "disable",
                                 root.absolutePath, id)
        if (enabled) guestTool(root, "magiskctl", "apply", root.absolutePath)
        return out
    }

    fun lspdSummary(context: Context, root: File): String {
        installGuestTools(context, root)
        val list = guestTool(root, "lspdctl", "list", root.absolutePath).second
        guestTool(root, "lspdctl", "load", root.absolutePath)
        val loaded = File(root, "data/adb/lspd/loaded.txt")
        val body = if (loaded.isFile) loaded.readText().trim() else "(空)"
        return list + "\n加载清单：\n" + body
    }

    /** LSPosed 通道自检：内联 hook 装上、能拿到原函数、能还原 */
    fun lspdHookSelfTest(context: Context, root: File,
                         log: (String) -> Unit = {}): Boolean {
        installGuestTools(context, root, log)
        val (code, out) = guestTool(root, "lspdctl", "hooktest")
        log(out)
        return code == 0 && out.contains("PASS")
    }

    /** 保留一张 PNG 方便用户导出/分享 */
    fun savePng(context: Context, bmp: Bitmap, name: String): File {
        val f = File(baseDir(context), name)
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return f
    }

    fun loadFromFile(path: String): Bitmap? = BitmapFactory.decodeFile(path)
}