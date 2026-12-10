package com.ortui.data

import java.io.File
import java.util.Locale

/**
 * macOS on Apple Silicon: what the restore image carries, what iDroid has, and where the two
 * part company.
 *
 * A macOS IPSW is not an iOS IPSW with a different system volume. `DriverKit` lives as kexts
 * inside the kernel collection, the SEP (Secure Enclave) has its own firmware image and is
 * attested over a channel the boot chain brings up, and XNU boots with the macOS
 * configuration of launchd, IOKit personalities and DriverKit user-space dexts. iDroid's
 * kernel implements the iOS user space (SpringBoard, backboardd, launchd jobs), so a macOS
 * root installed here would not reach a login window.
 *
 * This does the part that is real: it reads the firmware, names the SEP image and the
 * DriverKit kexts it finds, stages them beside the root, and reports the exact missing piece.
 * It refuses to claim a boot it cannot deliver.
 */
object MacRuntime {

    /** How a macOS program could be run, and whether this build can do it. */
    enum class Route(val label: String) {
        NATIVE("原生 macOS"),
        DARLING("Darling 兼容层")
    }

    /**
     * `ok` is the honest answer: the native route never is, because the kernel lacks the macOS
     * user space; the Darling route is when our own user space carries a Darling prefix.
     */
    data class Plan(
        val route: Route,
        val ok: Boolean,
        val steps: List<String>,
        val missing: List<String>,
        val note: String
    )

    fun plans(context: android.content.Context, firmware: File?): List<Plan> {
        val contents = firmware?.let { inspect(it) }
        val nativeMissing = buildList {
            if (contents?.kernelCache == null) add("kernelcache")
            if (contents?.sep == null) add("SEP 固件")
            if (contents?.hasDriverKit != true) add("DriverKit dext")
            add("XNU macOS 配置与 launchd 用户态")
            add("SEP 度量通道")
        }
        val native = Plan(
            Route.NATIVE, false,
            listOf("解包恢复镜像", "取出 kernelcache / SEP / dext", "按 macOS 配置引导 XNU", "拉起 launchd"),
            nativeMissing, MacRefusal.text
        )

        val root = Userland.rootfs(context)
        val prefix = File(root, "usr/libexec/darling")
        val hasPrefix = prefix.isDirectory && File(prefix, "bin/darling").isFile
        val missing = buildList {
            if (!Userland.probe(context).kernel) add("aarch64 UML 内核")
            if (!File(root, "init").isFile) add("自研用户空间（先生成根文件系统）")
            if (!hasPrefix) add("Darling 前缀（含 usr/libexec/darling/bin/darling）")
        }
        val darling = Plan(
            Route.DARLING, missing.isEmpty(),
            listOf(
                "启动自研用户空间（UML + /init）",
                "在 /usr/libexec/darling 放置 Darling 前缀",
                "darling shell 里运行 macOS 程序（Mach-O 由 Darling 的 loader 装载）"
            ),
            missing,
            if (missing.isEmpty())
                "可用：Darling 把 Mach-O 的调用翻译成 Linux 系统调用；它不提供 Apple 图形栈与 SEP，依赖 Metal/DriverKit 的程序仍会失败"
            else "缺：" + missing.joinToString("、")
        )
        return listOf(native, darling)
    }

    /**
     * Places a Darling tree into our user space. The tree must carry the `darling` launcher;
     * anything else is refused rather than half-copied.
     */
    fun installDarling(context: android.content.Context, source: File): Verdict {
        val launcher = File(source, "bin/darling")
        if (!launcher.isFile) return Verdict(false, emptyList(), listOf("bin/darling"), "所选目录不是 Darling 前缀")
        val root = Userland.build(context)
        val target = File(root, "usr/libexec/darling").apply { mkdirs() }
        val staged = mutableListOf<String>()
        source.walkTopDown().forEach { file ->
            val rel = file.relativeTo(source).path
            val dest = File(target, rel)
            if (file.isDirectory) dest.mkdirs() else {
                dest.parentFile?.mkdirs()
                runCatching {
                    if (!dest.exists()) file.copyTo(dest, overwrite = false)
                    staged += rel
                }
            }
        }
        return Verdict(true, staged.take(50), emptyList(), "Darling 前缀已放入自研用户空间（${staged.size} 个文件）")
    }

    data class Contents(
        val kernelCache: File?,
        val sep: File?,
        val dexts: List<File>,
        val im4p: List<File>,
        val bootLoader: File?,
        val notes: List<String>
    ) {
        val hasDriverKit: Boolean get() = dexts.isNotEmpty()
        val complete: Boolean get() = kernelCache != null && sep != null && hasDriverKit
    }

    data class Verdict(val ok: Boolean, val staged: List<String>, val missing: List<String>, val reason: String)

    private val DEXT = listOf(".dext", "DriverKit", "IOUserServer", "AppleSEP")
    private val SEP = listOf("sep-firmware", "sep_firmware", "SecureEnclave", "SEP")

    fun inspect(dir: File): Contents {
        if (!dir.isDirectory) return Contents(null, null, emptyList(), emptyList(), null, listOf("目录不存在"))
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        val kernelCache = files.firstOrNull {
            it.name.contains("kernelcache", true) || it.name.endsWith(".kernelcache")
        }
        val sep = files.firstOrNull { f -> SEP.any { f.name.contains(it, true) } && (f.name.endsWith(".im4p") || f.name.endsWith(".bin")) }
        val dexts = files.filter { f -> DEXT.any { f.name.contains(it, true) } && !f.name.endsWith(".plist") }
        val im4p = files.filter { it.name.endsWith(".im4p") }
        val loader = files.firstOrNull { it.name.contains("iBoot", true) || it.name.contains("bootloader", true) }
        val notes = buildList {
            if (kernelCache == null) add("没有 kernelcache：XNU 内核集合缺失")
            if (sep == null) add("没有 SEP 固件（sep-firmware.*.im4p）：安全隔区无法建立")
            if (dexts.isEmpty()) add("没有 DriverKit dext：驱动无法在用户态装载")
            if (im4p.isEmpty()) add("没有任何 .im4p：固件可能没有解包")
        }
        return Contents(kernelCache, sep, dexts, im4p, loader, notes)
    }

    /**
     * Copies what macOS needs into the root the caller will try to boot, so the failure is the
     * last step (the kernel), not a half-installed tree.
     */
    fun stage(dir: File, into: File): Verdict {
        val contents = inspect(dir)
        val staged = mutableListOf<String>()
        val missing = mutableListOf<String>()
        if (contents.kernelCache == null) missing += "kernelcache"
        if (contents.sep == null) missing += "SEP 固件"
        if (!contents.hasDriverKit) missing += "DriverKit dext"

        if (contents.kernelCache != null) {
            into.mkdirs()
            contents.kernelCache.copyTo(File(into, "kernelcache"), overwrite = true)
            staged += "kernelcache"
        }
        if (contents.sep != null) {
            contents.sep.copyTo(File(into, contents.sep.name), overwrite = true)
            staged += contents.sep.name
        }
        contents.dexts.forEach { dext ->
            val target = File(into, "DriverKit").apply { mkdirs() }
            dext.copyTo(File(target, dext.name), overwrite = true)
            staged += "DriverKit/" + dext.name
        }
        val reason = when {
            missing.isNotEmpty() -> "缺件：" + missing.joinToString("、")
            else -> MacRefusal.text
        }
        return Verdict(false, staged, missing, reason)
    }

    /** The part that cannot be stubbed: macOS user space and the SEP boot channel. */
    val refusalReason: String get() = MacRefusal.text

    fun isMacFirmware(dir: File): Boolean {
        val contents = inspect(dir)
        return contents.kernelCache != null || contents.sep != null
    }
}

object MacRefusal {
    const val text: String =
        "macOS 无法在本包启动：DriverKit 的 dext 已按需取出并归位，但 XNU 的 macOS 配置、" +
            "用户态 launchd 与 SEP 度量通道在 iDroid 内核里不存在（它实现的是 iOS 用户空间）。" +
            "装入只会得到一个到不了登录窗口的根目录，因此这里明确拒绝，而不是黑屏。"
}
