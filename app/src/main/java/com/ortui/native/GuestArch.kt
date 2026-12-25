// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import java.io.File

/**
 * 客机指令集识别：读 rootfs 里 `/bin/sh` 的 ELF 头里那两个字节。
 *
 * 为什么必须自己判：用户导入的 rootfs / 从镜像解出来的系统，架构不一定是 arm64。
 * 银河麒麟、统信 UOS 的公开镜像基本都是 amd64（他们的 arm64 版本要么不公开、要么只在
 * 整机上），这种系统在 arm64 手机上**必须**先过一层指令转换，否则 exec 直接 ENOEXEC。
 *
 * 判据只有 ELF header 的 e_machine：
 *   0xB7 = AArch64（原生）、0x3E = x86-64、0x03 = i386、0x28 = ARM、0xF3 = RISC-V。
 */
object GuestArch {

    const val AARCH64 = "aarch64"
    const val X86_64 = "x86_64"
    const val I386 = "i386"
    const val ARM = "arm"
    const val RISCV64 = "riscv64"
    const val UNKNOWN = "unknown"

    /** 宿主：Android 上这个应用只有 arm64-v8a 一种 ABI。 */
    fun host(): String = AARCH64

    /** 这套 rootfs 需要指令转换吗。 */
    fun needsTranslation(arch: String): Boolean = arch != AARCH64 && arch != UNKNOWN

    fun of(root: File): String {
        val candidates = listOf(
            "bin/sh", "usr/bin/sh", "bin/bash", "usr/bin/apt-get",
            "usr/bin/dnf", "usr/bin/apk", "usr/bin/pacman", "sbin/init", "usr/lib/systemd/systemd"
        )
        for (rel in candidates) {
            val f = File(root, rel)
            if (f.isFile) readElf(f)?.let { return it }
        }
        return UNKNOWN
    }

    fun ofFile(file: File): String? = readElf(file)

    private fun readElf(file: File): String? = runCatching {
        val buf = ByteArray(20)
        file.inputStream().use { input ->
            var read = 0
            while (read < buf.size) {
                val n = input.read(buf, read, buf.size - read)
                if (n <= 0) break
                read += n
            }
            if (read < 20) return null
        }
        if (buf[0] != 0x7F.toByte() || buf[1] != 'E'.code.toByte() ||
            buf[2] != 'L'.code.toByte() || buf[3] != 'F'.code.toByte()
        ) {
            return null
        }
        val little = buf[5] == 1.toByte()
        val machine = if (little) {
            (buf[18].toInt() and 0xFF) or ((buf[19].toInt() and 0xFF) shl 8)
        } else {
            ((buf[18].toInt() and 0xFF) shl 8) or (buf[19].toInt() and 0xFF)
        }
        when (machine) {
            0xB7 -> AARCH64
            0x3E -> X86_64
            0x03 -> I386
            0x28 -> ARM
            0xF3 -> RISCV64
            else -> UNKNOWN
        }
    }.getOrNull()

    /** 界面上给人看的名字。 */
    fun label(arch: String): String = when (arch) {
        AARCH64 -> "arm64 · 原生"
        X86_64 -> "x86_64 · 需指令转换"
        I386 -> "i386 · 需指令转换"
        ARM -> "armhf · 需指令转换"
        RISCV64 -> "riscv64 · 不支持"
        else -> "未知"
    }
}
