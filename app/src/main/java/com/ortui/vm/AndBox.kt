// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import android.content.Context
import java.io.File

/**
 * 容器式运行时的入口（对应 AndVM 那条路线）。
 *
 * 不模拟 CPU、不加载固件：把包里的 /system 当盒子根，用 [andbox] 这个 ptrace 沙盒
 * 改写成宿主目录后直接执行 guest 的 ELF。这里只负责把二进制落地、建盒子、跑自检；
 * 真正的 guest init 起来之后由 guest 自己拉服务。
 */
object AndBox {

    private const val ASSET_PREFIX = "andbox"

    private fun binDir(context: Context): File =
        File(context.filesDir, "andbox/bin").apply { mkdirs() }

    /** 盒子根：guest 看到的 / 就是它。 */
    fun boxRoot(context: Context): File =
        File(context.filesDir, "andbox/box").apply { mkdirs() }

    /** asset 名 → jniLibs 名：andbox-arm64 → libandbox.so */
    private fun libName(name: String): String =
        "lib" + name.removeSuffix("-arm64").replace("-", "") + ".so"

    /**
     * 优先用 nativeLibraryDir 里的副本：那个目录是 apk_data_file，SELinux 允许
     * execute；files/ 是 app_data_file，OPPO/ColorOS 一类 ROM 上 exec 直接
     * EACCES(error=13)，这正是"路径沙盒/容器 init/HAL 桩 全部 Permission denied"
     * 的原因。
     */
    private fun install(context: Context, name: String): File {
        val libDir = context.applicationInfo.nativeLibraryDir
        if (!libDir.isNullOrBlank()) {
            val lib = File(libDir, libName(name))
            if (lib.isFile && lib.length() > 0L) return lib
        }
        val out = File(binDir(context), name)
        if (!out.isFile || out.length() == 0L) {
            context.assets.open("$ASSET_PREFIX/$name").use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
        out.setExecutable(true, false)
        runCatching { android.system.Os.chmod(out.absolutePath, 0b111_101_101) }
        return out
    }

    /** 把 guest 的 /system 指到盒子，返回可执行的 andbox 路径。 */
    fun prepare(context: Context): File {
        val tool = install(context, "andbox-arm64")
        val root = boxRoot(context)
        File(root, "system/bin").mkdirs()
        File(root, "data").mkdirs()
        File(root, "vendor").mkdirs()
        File(root, "apex").mkdirs()
        // guest 的 bionic 一定会 mmap /dev/__properties__，宿主 /dev 不可写，
        // 由路径改写落到盒子，这里先把合法头部生成出来。
        val prop = install(context, "propsetup-arm64")
        if (!File(root, "dev/__properties__/properties_serial").isFile) {
            runCatching { ProcessBuilder(prop.absolutePath, root.absolutePath).start().waitFor() }
        }
        runCatching {
            val sp = install(context, "sepolicy-arm64")
            if (!File(root, "system/etc/selinux/plat_file_contexts").isFile)
                ProcessBuilder(sp.absolutePath, root.absolutePath).start().waitFor()
        }
        val fb = install(context, "fbtool-arm64")
        if (!File(root, "dev/graphics/fb0").isFile) {
            runCatching {
                ProcessBuilder(fb.absolutePath, "init", root.absolutePath, "720", "1280")
                    .start().waitFor()
            }
        }
        return tool
    }

    /** binder 中继：guest 侧 libbinder 的出口，起在盒子目录下。 */
    fun binderSocket(context: Context): File {
        val dir = File(context.filesDir, "andbox").apply { mkdirs() }
        return File(dir, "binder.sock")
    }

    /** guest 的 libbinder 用这个 so 顶掉 ioctl，走我们自己的中继。 */
    fun binderShim(context: Context): File = install(context, "libbindershim-arm64.so")

    /** SurfaceFlinger 事务代理的 socket，guest 侧的 QUEUE_BUFFER 走这里。 */
    fun surfaceSocket(context: Context): File =
        File(context.filesDir, "andbox/surface.sock")

    /** 把容器需要的那几个用户态组件铺进盒子（ashmem、binder shim）。 */
    private fun installRuntime(context: Context): File {
        val root = boxRoot(context)
        val libs = File(root, "system/lib64").apply { mkdirs() }
        runCatching {
            install(context, "libashmem-arm64.so").copyTo(File(libs, "libashmem.so"), true)
        }
        runCatching {
            install(context, "libbindershim-arm64.so").copyTo(File(libs, "libbindershim.so"), true)
        }
        // libhardware 的替身：hw_get_module 一律返回可用桩，避免 guest 因缺 vendor 库退出
        runCatching {
            install(context, "libhwl-arm64.so").copyTo(File(libs, "libhwl.so"), true)
        }
        File(root, "dev/socket").mkdirs()
        return root
    }

    /**
     * 直接从 system.img 里把某个前缀解到盒子里，不需要先整包导入。
     * 支持 Android sparse 与 ext4；返回一行结论。
     */
    /** 读 1024 处的魔数判断是 EROFS 还是 ext4/sparse */
    private fun isErofs(image: File): Boolean = runCatching {
        image.inputStream().use { ins ->
            val head = ByteArray(1028)
            if (ins.read(head) < 1028) return@use false
            val m = ((head[1024].toInt() and 0xFF)) or ((head[1025].toInt() and 0xFF) shl 8) or
                    ((head[1026].toInt() and 0xFF) shl 16) or ((head[1027].toInt() and 0xFF) shl 24)
            m == 0xE0F5E1E2.toInt()
        }
    }.getOrDefault(false)

    fun extractImage(context: Context, image: File, prefix: String = "/system", guestDest: String = "/system"): String =
        runCatching {
            prepare(context)
            installRuntime(context)
            val root = boxRoot(context)
            val dest = File(root, guestDest.removePrefix("/")).apply { mkdirs() }
            val erofs = isErofs(image)
            val tool = install(context, if (erofs) "erofs-arm64" else "imgfs-arm64")
            val argv = if (erofs)
                arrayOf(tool.absolutePath, "extract", image.absolutePath, dest.absolutePath, "--keep-mode")
            else
                arrayOf(tool.absolutePath, "extract", image.absolutePath, prefix, dest.absolutePath, "--all")
            val proc = ProcessBuilder(*argv).redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().readText().trim()
            val code = proc.waitFor()
            if (code == 0) text.ifEmpty { "已解出 $prefix" } else "解包失败 $code · ${text.takeLast(80)}"
        }.getOrElse { "解包失败 · ${it.message}" }

    /**
     * HAL 桩：先建 sysfs/vintf 节点，再把标准 HAL 名字注册到 binder 中继。
     * 返回注册数量，供界面显示。
     */
    fun halStubs(context: Context, startServe: Boolean = false): String = runCatching {
        prepare(context)
        installRuntime(context)
        val root = boxRoot(context)
        val stub = install(context, "halstub-arm64")
        ProcessBuilder(stub.absolutePath, "prepare", root.absolutePath)
            .redirectErrorStream(true).start().waitFor()
        val count = ProcessBuilder(stub.absolutePath, "list")
            .redirectErrorStream(true).start()
            .inputStream.bufferedReader().readText().lines().count { it.isNotBlank() }
        if (startServe) {
            val relay = install(context, "binder-proxy-arm64")
            val sock = binderSocket(context)
            runCatching { File(sock.absolutePath).delete() }
            ProcessBuilder(relay.absolutePath, "serve", sock.absolutePath)
                .redirectErrorStream(true).start()
            Thread.sleep(400)
            ProcessBuilder(stub.absolutePath, "serve", root.absolutePath, sock.absolutePath)
                .redirectErrorStream(true).start()
        }
        "HAL 桩 $count 项"
    }.getOrElse { "HAL 桩失败 · ${it.message}" }

    /**
     * 起 guest 的 init：解析包里的 init.rc（没有就按已知二进制自动建服务表），
     * 按 class 拉起 servicemanager / surfaceflinger / zygote 等。
     * seconds 是观察窗口，到点就停，返回一行可读结论。
     */
    fun initBox(context: Context, seconds: Long = 6): String = runCatching {
        prepare(context)
        installRuntime(context)
        bootstrapLinker(context)
        val root = boxRoot(context)
        val init = install(context, "andbox-init-arm64")
        val report = File(context.filesDir, "andbox/init.log")
        val proc = ProcessBuilder(
            init.absolutePath, root.absolutePath,
            "--andbox", install(context, "andbox-arm64").absolutePath,
            "--report", report.absolutePath
        ).redirectErrorStream(true).start()
        val log = StringBuilder()
        val reader = Thread {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(log) { if (log.length < 4000) log.appendLine(line) }
                }
            }
        }
        reader.start()
        val done = proc.waitFor(seconds, java.util.concurrent.TimeUnit.SECONDS)
        if (!done) proc.destroy()
        reader.join(500)
        val text = synchronized(log) { log.toString() }
        val started = Regex("首轮拉起 (\\d+) 个服务").find(text)?.groupValues?.get(1)
        val missing = Regex("盒子里没有可启动").containsMatchIn(text)
        when {
            missing -> "无系统服务可拉（包内 system/bin 空）"
            started != null && started != "0" -> "已拉起 $started 个服务"
            text.contains("解析") -> "init.rc 已解析，无服务启动"
            else -> "init 未产出日志 · ${text.takeLast(60).replace('\n', ' ')}"
        }
    }.getOrElse { "init 失败 · ${it.message}" }

    /** 显示通路自检：fb0 能建、能导成 PPM，说明 guest 画的东西宿主看得见。 */
    fun displayTest(context: Context): String = runCatching {
        prepare(context)
        val root = boxRoot(context)
        val out = File(context.cacheDir, "andbox-frame.ppm")
        val fb = File(binDir(context), "fbtool-arm64")
        val code = ProcessBuilder(fb.absolutePath, "dump", root.absolutePath, out.absolutePath)
            .redirectErrorStream(true).start().waitFor()
        if (code == 0 && out.length() > 1024) "图形 OK ${out.length() / 1024}KB" else "图形失败 $code"
    }.getOrElse { "图形失败 · ${it.message}" }

    /**
     * guest 的动态程序要靠盒子里的 linker 拉起。宿主自带的 /system/bin/linker64
     * 与 libc 是所有 Android 都有的，先复制进去做种子，之后导入的包里自带的会覆盖它。
     */
    fun bootstrapLinker(context: Context): Boolean = runCatching {
        val root = boxRoot(context)
        val pairs = listOf(
            "/system/bin/linker64" to "system/bin/linker64",
            "/apex/com.android.runtime/bin/linker64" to "system/bin/linker64",
            "/system/lib64/libc.so" to "system/lib64/libc.so",
            "/system/lib64/libdl.so" to "system/lib64/libdl.so",
            "/system/lib64/libm.so" to "system/lib64/libm.so"
        )
        var ok = false
        for ((src, dst) in pairs) {
            val from = File(src)
            if (!from.isFile) continue
            val to = File(root, dst)
            to.parentFile?.mkdirs()
            if (!to.isFile) { from.copyTo(to, overwrite = true); to.setExecutable(true, false) }
            ok = ok || dst.endsWith("linker64")
        }
        ok
    }.getOrDefault(false)

    /** 把一个宿主上的目录/文件装进盒子的对应位置（软链不跨设备，直接拷贝）。 */
    fun mount(context: Context, host: File, guestPath: String): Boolean = runCatching {
        val target = File(boxRoot(context), guestPath.removePrefix("/"))
        target.parentFile?.mkdirs()
        if (host.isDirectory) host.copyRecursively(target, overwrite = true)
        else host.copyTo(target, overwrite = true)
        true
    }.getOrDefault(false)

    /** 动态链接用例：guest 二进制的 PT_INTERP 是 /system/bin/linker64，宿主没有。 */
    private fun runDyn(context: Context): String = runCatching {
        val tool = prepare(context)
        val root = boxRoot(context)
        if (!bootstrapLinker(context)) return@runCatching "无 linker 种子"
        val exe = File(root, "system/bin/dynhello")
        if (!exe.isFile) {
            context.assets.open("$ASSET_PREFIX/hello-dyn-arm64").use { input ->
                exe.outputStream().use { output -> input.copyTo(output) }
            }
            exe.setExecutable(true, false)
        }
        val proc = ProcessBuilder(tool.absolutePath, root.absolutePath, "/system/bin/dynhello")
            .redirectErrorStream(true)
            .start()
        val text = proc.inputStream.bufferedReader().readText().trim()
        val code = proc.waitFor()
        if (text.contains("DYN-OK")) "动态 OK" else "动态失败 $code · ${text.take(80)}"
    }.getOrElse { "动态失败 · ${it.message}" }

    /**
     * 自检：盒子内只有 <root>/system/bin/hello，宿主没有这个路径。
     * 能打印 ANDBOX-OK 就说明路径改写与执行链路成立。
     */
    fun selfTest(context: Context): String {
        val tool = prepare(context)
        val root = boxRoot(context)
        val hello = File(root, "system/bin/hello")
        if (!hello.isFile) {
            context.assets.open("$ASSET_PREFIX/hello-arm64").use { input ->
                hello.outputStream().use { output -> input.copyTo(output) }
            }
            hello.setExecutable(true, false)
        }
        return runCatching {
            val proc = ProcessBuilder(tool.absolutePath, root.absolutePath, "/system/bin/hello")
                .redirectErrorStream(true)
                .start()
            val text = proc.inputStream.bufferedReader().readText().trim()
            val code = proc.waitFor()
            val stat = if (text.contains("ANDBOX-OK")) "静态 OK" else "静态失败 $code · ${text.take(60)}"
            val bs = binderSocket(context)
            "$stat · ${runDyn(context)} · ${displayTest(context)} · binder ${bs.absolutePath}"
        }.getOrElse { "失败 · ${it.message}" }
    }
}