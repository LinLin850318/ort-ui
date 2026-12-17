// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import java.io.File

/** 宿主 → 虚拟机的 TCP 端口映射。 */
data class PortForward(val hostPort: Int, val guestPort: Int) {
    init {
        require(hostPort in 1..65535) { "宿主端口越界：$hostPort" }
        require(guestPort in 1..65535) { "虚拟机端口越界：$guestPort" }
    }

    fun toHostFwd(): String = "hostfwd=tcp:127.0.0.1:$hostPort-:$guestPort"
}

enum class SelinuxMode(val arg: String?) {
    DEFAULT(null),
    PERMISSIVE("androidboot.selinux=permissive"),
    ENFORCING("androidboot.selinux=enforcing")
}

/**
 * 一台虚拟机的可调项，全部落成 QEMU 命令行或客机属性覆盖。
 *
 * 能直接生效的：端口映射（slirp hostfwd）、共享文件夹（virtio-9p）、SELinux（内核命令行）、
 * 分辨率（virtio-gpu 的 xres/yres）。
 * 需要客机配合的：build.prop 覆盖（含 DPI）、图形驱动选择、精简组件、通知/剪贴板映射——
 * 这些记在配置里，由客机侧 init 或 HAL 模块读取执行，不在宿主端假装生效。
 */
data class VmTuning(
    val buildProps: Map<String, String> = emptyMap(),
    val portForwards: List<PortForward> = emptyList(),
    val sharedFolder: File? = null,
    val selinux: SelinuxMode = SelinuxMode.DEFAULT,
    val glesDriver: String = "auto",
    val dpi: Int? = null,
    val resolution: Pair<Int, Int>? = null,
    val engine: VmEngine = VmEngine.SAFE,
    val clipboardSync: Boolean = true,
    val notifyMirror: Boolean = false,
    val networkEnabled: Boolean = true,
    val proxy: String? = null,
    val gestureBarExpanded: Boolean = false,
    val statusBarHeightDp: Int? = null
) {

    /** virtio-9p 共享目录：客机挂载 /sdcard/ORT-UI Share。 */
    val shareArgs: List<String>
        get() {
            val folder = sharedFolder ?: return emptyList()
            return listOf(
                "-virtfs",
                "local,path=${folder.absolutePath},mount_tag=ortui_share,security_model=none,multidevs=remap"
            )
        }

    /** 追加到 `-append` 的内核参数。 */
    fun appendExtra(): String? {
        val parts = mutableListOf<String>()
        selinux.arg?.let { parts += it }
        if (!networkEnabled) parts += "androidboot.ortui.network=off"
        if (parts.isEmpty()) return null
        return parts.joinToString(" ")
    }

    /** virtio-gpu 的分辨率参数；不设置时返回 null，沿用默认。 */
    fun displaySize(): Pair<Int, Int>? = resolution?.let { (w, h) ->
        if (w < 320 || h < 240 || w > 7680 || h > 4320) null else w to h
    }

    /** 需要客机读取的属性覆盖，写成 `key=value` 一行一个，便于和 build.prop 对齐。 */
    fun buildPropOverrides(): Map<String, String> {
        val map = buildProps.toMutableMap()
        dpi?.let { map["ro.sf.lcd_density"] = it.toString() }
        if (glesDriver != "auto") map["ro.hardware.egl"] = glesDriver
        if (!networkEnabled) map["ortui.network"] = "off"
        proxy?.takeIf { it.isNotBlank() }?.let { map["ortui.proxy"] = it }
        if (clipboardSync) map["ortui.clipboard"] = "1"
        if (notifyMirror) map["ortui.notify"] = "1"
        if (gestureBarExpanded) map["ortui.gesture.inset"] = "expanded"
        statusBarHeightDp?.let { map["ortui.statusbar.height"] = it.toString() }
        return map
    }

    companion object {
        fun parseConfig(text: String): Map<String, String> =
            text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
                .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
    }
}

enum class VmEngine(val label: String) {
    /** 独立内核引擎：QEMU 全虚拟化，支持快照，开销高。 */
    SAFE("独立内核引擎"),

    /** 宿主内核引擎：共享宿主内核，启动快，不支持快照。 */
    HOST_KERNEL("宿主内核引擎")
}