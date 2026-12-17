// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import android.content.Context
import java.io.File

/**
 * 无特权 rootfs 引擎（ortshim）。不开 QEMU、不要 root、不装模块：
 * 追踪子进程 syscall，把绝对路径按虚拟根重写，客机看到完整 rootfs，内核看到普通应用进程。
 *
 * 边界：只做路径虚拟化，不做设备虚拟化——图形、相机、声音仍走宿主 API，
 * 所以它适合跑 Linux ARM64 用户空间与命令行工具，不适合跑带 SurfaceFlinger 的完整 Android。
 */
object RootlessEngine {

    const val LIBRARY = "libortshim.so"

    /** jniLibs 里的二进制由系统解到 nativeLibraryDir，本身可执行，直接拿来用。 */
    fun binary(context: Context): File = File(context.applicationInfo.nativeLibraryDir, LIBRARY)

    fun available(context: Context): Boolean = binary(context).let { it.isFile && it.canExecute() }

    /** rootfs 至少要有一个 init 或 shell，否则起了也没意义。 */
    fun rootfsOk(dir: File): Boolean =
        File(dir, "bin/sh").exists() || File(dir, "system/bin/sh").exists() || File(dir, "init").exists()

    fun command(binary: File, rootfs: File, argv: List<String>): List<String> =
        listOf(binary.absolutePath, rootfs.absolutePath) + argv

    /** 起客机：默认 /init，没有就 /bin/sh。 */
    fun boot(rootfs: File): List<String> =
        if (File(rootfs, "init").exists()) listOf("/init") else listOf("/bin/sh")
}
