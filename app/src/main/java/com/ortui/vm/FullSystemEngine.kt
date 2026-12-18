// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import com.ortui.hal.AccessMode
import com.ortui.hal.DevicePolicy
import com.ortui.hal.GuestDevice
import com.ortui.hal.HalProtocol

/**
 * 整机设备虚拟化引擎（Vega）：跑带 SurfaceFlinger 的完整 Android，画面走 VNC。
 *
 * 与 rootfs 引擎的区别是"整机"——客机有自己的内核、init、Zygote、SurfaceFlinger，
 * 宿主只提供 CPU 虚拟化（KVM）、virtio 设备与一条 VNC 通道。因此它必须 root：
 * 没有 root 就开不了 /dev/kvm、绑不了 guest 的磁盘、也起不了 QEMU 的 kvm 加速。
 *
 * 这个类只负责"设备面"的拼装：GPU/显示、virtio-serial 的 HAL 通道、
 * 共享目录、以及按策略裁剪通道。基础参数（内存、磁盘、外设）仍由 QemuConfig 给。
 */
data class EnginePlan(
    val args: List<String>,
    val blockers: List<String>,
    val display: String,
    val kvm: Boolean
) {
    val ready: Boolean get() = blockers.isEmpty()
}

object FullSystemEngine {

    const val NAME = "Vega"
    const val VNC_PORT = 5900

    /** 9p 共享目录在客机里的挂载点。 */
    const val SHARE_TAG = "ortshare"
    const val SHARE_MOUNT = "/mnt/ortui-share"

    fun plan(
        root: RootState,
        policy: DevicePolicy,
        kvm: Boolean = false,
        guestArch: String = System.getProperty("os.arch") ?: "aarch64",
        vncPort: Int = VNC_PORT
    ): EnginePlan {
        val args = mutableListOf<String>()
        val blockers = mutableListOf<String>()

        if (!root.rooted) {
            blockers += "整机引擎需要 root：KVM、客机磁盘与 QEMU 加速都依赖它"
        }

        val arm = guestArch == "aarch64" || guestArch == "arm64"
        if (kvm) {
            args += listOf("-accel", "kvm", "-cpu", "host")
        } else {
            // 没有 KVM 时 TCG 多线程是唯一能跑动 SurfaceFlinger 的退路。
            args += listOf("-accel", "tcg,thread=multi", "-cpu", "max")
        }

        args += listOf("-machine", if (arm) "virt,gic-version=max" else "q35")

        // virtio-gpu-gl 才能给 SurfaceFlinger 提供 GLES；ramfb 让 UEFI 早期就出画面。
        args += listOf(
            "-device",
            if (arm) "virtio-gpu-gl-pci,ramfb=on" else "virtio-vga-gl"
        )

        // 显示只走 VNC，宿主不开窗口：安卓上没有 X11/Wayland 可用。
        args += listOf("-display", "none", "-vnc", "127.0.0.1:$vncPort")

        // HAL 通道：按策略决定开哪些 virtio-serial 口。
        val open = policy.openChannels()
        if (open.isNotEmpty()) {
            args += listOf("-device", "virtio-serial-pci,id=virtserial0")
            open.forEach { ch ->
                val name = HalProtocol.channelName(ch)
                args += listOf(
                    "-chardev", "socket,path=/data/local/tmp/ortui-hal-$name.sock,server=on,wait=off,id=hal$ch",
                    "-device", "virtserialport,chardev=hal$ch,name=ortui-hal-$name,bus=virtserial0.0"
                )
            }
        }

        // 共享存储：给客机一块 9p，不塞进镜像，也就不会把镜像撑大。
        if (policy.allows(GuestDevice.STORAGE)) {
            args += listOf(
                "-virtfs",
                "local,path=/sdcard/ORT-UI Share,mount_tag=$SHARE_TAG,security_model=none,multidevs=remap"
            )
        }

        val display = "VNC 127.0.0.1:$vncPort · " +
            if (kvm) "KVM" else "TCG" + " · virtio-gpu-gl"

        return EnginePlan(args, blockers, display, kvm)
    }

    /** 策略里被拒绝的设备，要在启动前明确告诉用户，不要让它到客机里才发现。 */
    fun deniedNotice(policy: DevicePolicy): String? {
        val denied = GuestDevice.entries.filter { policy.mode(it) == AccessMode.DENY }.map { it.label }
        return if (denied.isEmpty()) null else "已拒绝：" + denied.joinToString("、")
    }
}
