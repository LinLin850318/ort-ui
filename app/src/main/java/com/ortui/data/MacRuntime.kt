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
