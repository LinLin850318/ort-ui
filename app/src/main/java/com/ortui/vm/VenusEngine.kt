// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import android.content.Context
import java.io.File

/**
 * Venus —— 用户态整机虚拟引擎。不开 QEMU、不要 root、不装内核模块：
 * 应用进程内直接解释执行 aarch64 指令，自己管一块客机物理内存，
 * svc 走宿主代跑（write/read/exit/brk/clock_gettime）。
 *
 * 这条线是给"没有 root 的设备"准备的：root 才有 /dev/kvm，才谈得上
 * virtio + UEFI/GSI 的硬件加速整机；没有 root 只能像 AndVM / VMOS 那样
 * 在用户态软件模拟一台机器。
 *
 * 现状与边界（不要当成已完成）：
 *  - 第 2 轮（vc42）补上：MMU（4KB 粒度、TTBR0/TTBR1、L0-L3、block/page 描述符）、
 *    系统寄存器 MRS/MSR（SCTLR/TTBR/TCR/MAIR/VBAR/ELR/SPSR/ESR/FAR/DAIF/CNTPCT…）、
 *    同步异常投递（data abort → VBAR_EL1+0x200，带 ELR/SPSR/FAR/ESR）、
 *    PL011 UART MMIO（0x09000000）。本机用真内核片段验证过：开 MMU 后走 UART 输出，
 *    VA 0x80000000→PA 0x200000 的重映射读回一致；未映射访问被异常向量接住。
 *  - 已实现 AArch64 整数子集：MOVZ/MOVN/MOVK、ADD/SUB（立即数与寄存器）、
 *    AND/ORR/EOR、CSEL、LDR/STR/LDP/STP（offset/post/pre-index）、ADR/ADRP、
 *    B/BL/B.cond/CBZ/CBNZ/BR/BLR/RET、SVC。已在本机跑通递归、字符串、
 *    静态链接 ELF 的真实编译产物。
 *  - 未实现：浮点/SIMD、EL0/EL1 切换、virtio-mmio 设备模型、GIC。
 *    因此它现在还跑不了带 Zygote / SurfaceFlinger 的完整 Android 镜像，
 *    只能跑静态链接的 aarch64 客机程序。
 */
object VenusEngine {

    const val LIBRARY = "libvenus.so"

    fun binary(context: Context): File = File(context.applicationInfo.nativeLibraryDir, LIBRARY)

    fun available(context: Context): Boolean = binary(context).let { it.isFile && it.canExecute() }

    fun command(
        binary: File,
        guest: File,
        trace: Boolean = false,
        vncPort: Int = 0,
        gpu: Pair<Int, Int>? = null
    ): List<String> = buildList {
        add(binary.absolutePath)
        add(guest.absolutePath)
        if (vncPort > 0) { add("--vnc"); add(vncPort.toString()) }
        if (gpu != null) { add("--gpu"); add("${gpu.first}x${gpu.second}") }
        if (trace) add("--trace")
    }

    /** KVM 能力握手：整机线要硬件虚拟化时先问一次（有 root + /dev/kvm 才有戏）。 */
    fun kvmProbe(context: Context, timeoutMs: Long = 4000): String = runCatching {
        val bin = binary(context)
        if (!bin.isFile) return "不可用：引擎库缺失"
        val proc = ProcessBuilder(bin.absolutePath, "--kvm-probe").redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().use { it.readText() }.trim()
        proc.waitFor()
        out.ifBlank { "不可用：无输出" }
    }.getOrElse { "不可用：${it.message ?: "启动失败"}" }

    /** Aurora 的画面端口：Venus 自己起 RFB，界面用 RfbClient 连 127.0.0.1:port。 */
    const val DEFAULT_GPU_WIDTH = 640
    const val DEFAULT_GPU_HEIGHT = 360

    /** 整机模式：直接引导 arm64 Linux/Android 内核 Image，DTB 由引擎自建（也可自带）。 */
    fun kernelCommand(
        binary: File,
        image: File,
        dtb: File? = null,
        disk: File? = null,
        memMb: Int = 512,
        trace: Boolean = false,
        vncPort: Int = 0,
        gpu: Pair<Int, Int>? = null
    ): List<String> = buildList {
        add(binary.absolutePath)
        add("--kernel")
        add(image.absolutePath)
        if (dtb != null) { add("--dtb"); add(dtb.absolutePath) }
        if (disk != null) { add("--disk"); add(disk.absolutePath) }
        add("--mem"); add(memMb.coerceIn(64, 4096).toString())
        if (vncPort > 0) { add("--vnc"); add(vncPort.toString()) }
        if (gpu != null) { add("--gpu"); add("${gpu.first}x${gpu.second}") }
        if (trace) add("--trace")
    }

    /**
     * 内核镜像校验：arm64 Image 头 64 字节，偏移 0x38 是 "ARM\x64" 魔数。
     * Android 的 boot.img 不是这种裸 Image，需要先解出 kernel。
     */
    fun imageProblem(image: File): String? {
        if (!image.isFile) return "文件不存在"
        if (image.length() < 0x40) return "文件小于 64 字节，可能只下载了一半"
        val head = ByteArray(0x40)
        image.inputStream().use { if (it.read(head) < 0x40) return "读不到 Image 头" }
        val ok = head[0x38] == 'A'.code.toByte() && head[0x39] == 'R'.code.toByte() &&
                head[0x3a] == 'M'.code.toByte() && head[0x3b] == 0x64.toByte()
        if (!ok) return "不是 arm64 裸内核 Image（缺 ARM 魔数，boot.img 请先解包）"
        return null
    }

    fun isKernelImage(file: File): Boolean = imageProblem(file) == null

    /** 客机镜像的最低校验：ELF64、小端、aarch64。下载不完整会在这里被挡下。 */
    fun isRunnableGuest(guest: File): Boolean = elfProblem(guest) == null

    fun elfProblem(guest: File): String? {
            if (!guest.isFile) return "文件不存在"
            if (guest.length() < 64) return "文件小于 64 字节，可能只下载了一半"
            val head = ByteArray(20)
            guest.inputStream().use { if (it.read(head) != 20) return "读不到 ELF 头" }
            if (!(head[0] == 0x7f.toByte() && head[1] == 'E'.code.toByte() &&
                    head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte())
            ) return "不是 ELF 文件"
            if (head[4].toInt() != 2) return "不是 64 位 ELF"
            if (head[5].toInt() != 1) return "不是小端 ELF"
            val machine = (head[18].toInt() and 0xff) or ((head[19].toInt() and 0xff) shl 8)
            if (machine != 183) return "不是 aarch64（e_machine=$machine）"
            return null
    }
}
