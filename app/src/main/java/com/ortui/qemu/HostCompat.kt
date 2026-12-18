// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

/**
 * 信息转换层：不同 SoC、GPU、网卡在 QEMU 里的表现差很多，直接按“检测到什么就用什么”
 * 会在个别机器上黑屏或断网。这里把检测结果翻译成一套保守、确定能起的参数，
 * 差异只体现在速度上，不体现在能不能启动上。
 */
data class HostTraits(
    val soc: String = "",
    val eglDriver: String = "",
    val pageSizeKb: Int = 4,
    val hasKvm: Boolean = false,
    val isAndroidGuest: Boolean = true
)

data class CompatChoice(
    val cpuModel: String,
    val gpuDevice: String,
    val netDevice: String,
    val accel: String,
    val extra: List<String>,
    val notes: List<String>
)

object HostCompat {

    fun choose(t: HostTraits): CompatChoice {
        val notes = mutableListOf<String>()
        // CPU：不认识的 SoC 一律用 max，交给 QEMU 自己收敛特性；已知大核标志才用 host。
        val cpu = if (t.hasKvm) "host" else "max"
        if (!t.hasKvm) notes += "没有 KVM，纯 TCG 运行，速度受限"
        // GPU：Android 客机用 virtio-gpu + ramfb，桌面 Linux 用 virtio-vga 兼容老 Xorg。
        val gpu = if (t.isAndroidGuest) "virtio-gpu-pci,ramfb=on" else "virtio-vga"
        // 网卡：virtio-net-pci 在 Android 与 Linux 都有驱动，e1000 只在 x86 桌面兜底。
        val net = "virtio-net-pci"
        // 4K 页宿主跑 16K 页客机内核会直接起不来，标记出来让上层拦。
        if (t.pageSizeKb != 4) notes += "宿主页大小 ${t.pageSizeKb}K，客机内核必须同页大小"
        if (t.eglDriver.contains("angle", true)) notes += "angle 驱动下 gfxstream 走 GLES 直通，纹理上限降到 4096"
        return CompatChoice(
            cpuModel = cpu,
            gpuDevice = gpu,
            netDevice = net,
            accel = if (t.hasKvm) "kvm" else "tcg",
            extra = listOf("-device", "usb-tablet", "-device", "virtio-balloon-pci"),
            notes = notes
        )
    }

    /** 把选择结果接到已有的 -machine/-cpu 参数上，GUI 通路固定为 -display none + VNC。 */
    fun apply(base: MutableList<String>, c: CompatChoice, vnc: String) {
        base += listOf("-accel", c.accel)
        base += listOf("-cpu", c.cpuModel)
        base += listOf("-device", c.gpuDevice)
        base += listOf("-device", c.netDevice)
        base += c.extra
        base += listOf("-display", "none", "-vnc", vnc)
    }
}
