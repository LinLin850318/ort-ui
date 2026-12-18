// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

/**
 * 三种跑系统的内核路线。前两种是现有能力，第三种是这轮新增的方案：
 *
 * - [QEMU_FULL]：QEMU 自带客机内核，设备全虚拟化，最通用，开销最大。
 * - [HOST_KERNEL]：共享宿主内核，用 namespace/cgroup 隔出容器，启动快，不能快照。
 * - [SPLIT_KERNEL]：「分裂内核」——客机不跑自己的内核，也不在用户态模拟 syscall，
 *   而是让客机用户空间直接落在宿主内核上，由一个带 eBPF 钩子的宿主侧模块提供机制
 *   （每个 VM 一份 cgroup、一份 binderfs、一份 device 白名单），设备通过 sidecar 进程
 *   直通（gfxstream 出图、AudioFlinger 转音频、Camera HAL 转相机）。
 *
 * 这一版 [SPLIT_KERNEL] 只产出「启动计划」对象与校验结果，真正执行需要
 * `ortui_split.ko` 与 sidecar 二进制；计划对象是它们的调用契约，有单测锁定。
 */
enum class KernelScheme(val label: String, val summary: String) {
    QEMU_FULL("独立内核引擎", "QEMU 全虚拟化，支持快照，开销高"),
    HOST_KERNEL("宿主内核引擎", "共享宿主内核，启动快，不支持快照"),
    SPLIT_KERNEL("分裂内核引擎", "客机用户空间直接跑在宿主内核上，机制由 ortui_split.ko 提供");

    val needsRunningKernel: Boolean get() = this == QEMU_FULL
    val supportsSnapshot: Boolean get() = this == QEMU_FULL
}

/** 一个方案要什么东西才能起：命令行、内核镜像、模块、副作用。 */
data class BootPlan(
    val scheme: KernelScheme,
    val argv: List<String>,
    val kernelImage: String?,
    val modules: List<String>,
    val mounts: List<String>,
    val notes: List<String>
) {
    val runnable: Boolean get() = notes.none { it.startsWith("阻塞：") }
}

object KernelPlanner {

    /** QEMU 全虚拟化：需要一份 Image.gz 和 virtio 全套设备。 */
    fun qemu(kernel: String?, disks: List<String>, memoryMb: Int, cpus: Int): BootPlan {
        if (kernel.isNullOrBlank()) {
            return BootPlan(
                KernelScheme.QEMU_FULL, emptyList(), null, emptyList(), emptyList(),
                listOf("阻塞：独立内核引擎需要一份客机内核（Image.gz / boot.img 里的 kernel）")
            )
        }
        val argv = mutableListOf(
            "-machine", "virt", "-cpu", "host", "-smp", "$cpus", "-m", "${memoryMb}M",
            "-kernel", kernel,
            "-append", "console=ttyAMA0 androidboot.hardware=ranchu androidboot.selinux=permissive"
        )
        disks.forEachIndexed { index, disk ->
            argv += listOf("-drive", "file=$disk,if=none,id=blk$index,format=raw")
            argv += listOf("-device", "virtio-blk-pci,drive=blk$index")
        }
        argv += listOf("-device", "virtio-gpu-pci", "-device", "virtio-net-pci", "-device", "virtio-balloon-pci")
        return BootPlan(KernelScheme.QEMU_FULL, argv, kernel, emptyList(), emptyList(), emptyList())
    }

    /** 宿主内核引擎：不传内核，靠 namespace 与 cgroup 起 rootfs。 */
    fun hostKernel(rootfs: String, memoryMb: Int, cpus: Int): BootPlan {
        val mounts = listOf(
            "cgroup2 /sys/fs/cgroup cgroup2 rw,nosuid,nodev,noexec,relatime",
            "binder $rootfs/dev/binder binder rw",
            "tmpfs $rootfs/tmp tmpfs rw,size=${memoryMb / 4}M"
        )
        val argv = listOf(
            "unshare", "--pid", "--mount", "--uts", "--ipc", "--net",
            "--cgroup", "--fork", "--mount-proc",
            "chroot", rootfs, "/init"
        )
        return BootPlan(
            KernelScheme.HOST_KERNEL, argv, null, emptyList(), mounts,
            listOf("cgroup cpu.max=${cpus}00000 100000", "ro 挂载 /system 与 /vendor")
        )
    }

    /**
     * 分裂内核：没有 `-kernel`，没有 QEMU。宿主模块按契约挂出设备节点，客机 init 直接 exec。
     * [moduleReady] 为 false 时计划仍然生成，但标记为阻塞，调用方据此禁用入口而不是假装能起。
     */
    fun splitKernel(rootfs: String, vmId: String, memoryMb: Int, cpus: Int, moduleReady: Boolean): BootPlan {
        val mounts = listOf(
            "cgroup2 /sys/fs/cgroup/ortui/$vmId cgroup2 rw,nosuid,nodev,noexec",
            "binderfs /dev/binderfs binder rw",
            "ortui_split /dev/ortui-gpu ortui_split rw",
            "ortui_split /dev/ortui-audio ortui_split rw",
            "ortui_split /dev/ortui-camera ortui_split rw"
        )
        val notes = mutableListOf(
            "cgroup memory.max=${memoryMb}M",
            "cgroup cpu.max=${cpus}00000 100000",
            "seccomp 白名单由 ortui_split.ko 注入，客机不能自行关闭",
            "sidecar: gfxstream / audio.primary.ortui / camera.ortui"
        )
        if (!moduleReady) notes += "阻塞：未检测到 ortui_split.ko，分裂内核引擎需要宿主模块"
        return BootPlan(
            KernelScheme.SPLIT_KERNEL,
            listOf("ortui-exec", "--vm", vmId, "--root", rootfs, "--init", "/init"),
            null,
            listOf("ortui_split.ko"),
            mounts,
            notes
        )
    }
}
