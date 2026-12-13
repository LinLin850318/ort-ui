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

    fun command(binary: File, guest: File, trace: Boolean = false): List<String> =
        buildList {
            add(binary.absolutePath)
            add(guest.absolutePath)
            if (trace) add("--trace")
        }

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
