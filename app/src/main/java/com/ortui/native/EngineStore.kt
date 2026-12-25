// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 指令转换引擎（x86_64 / i386 → arm64）。
 *
 * 这是"系统空间转换"的那一层：客机里的 ELF 是 x86_64 时，本机 CPU 不认识那些指令，
 * 必须有东西把 x86_64 用户态指令翻译成 arm64。这里用的是 **用户态** 翻译器
 * （qemu-user），它和"虚拟机"完全不是一回事：
 *
 * - 没有磁盘镜像、没有虚拟网卡/显卡、没有 BIOS，不接管系统；
 * - 它只是被 PRoot 用 `-q` 前缀到每条命令前面，像 `ld.so` 一样把一个进程的指令翻掉；
 * - 系统调用仍然直通宿主内核，路径仍由 PRoot 翻译；
 * - 画面依旧走我们自己的 RFB 链路，跟图形无关。
 *
 * 引擎来源：`tonistiigi/binfmt` 的 arm64 镜像里放着静态编译的 qemu-user（8 MB 一个），
 * 通过 [OciImage] 从 Docker Hub 拉下来、只留下要用的那一个。为什么不直接从发行版仓库装：
 * Alpine 的 qemu 包是 musl 动态链接的，在 Android（bionic）上根本起不来。
 *
 * 性能预期（要提前说清楚）：x86_64 在 arm64 上跑 TCG，启动和 IO 类操作大概慢 4–8 倍，
 * 编译、渲染这类纯计算慢 10–20 倍。日常命令、文本编辑、轻量桌面能接受。
 */
class EngineStore(private val context: Context) {

    companion object {
        const val IMAGE = "tonistiigi/binfmt:latest"
        private const val IMAGE_PATH = "usr/bin"

        /** 打包在 APK 里的高速引擎：Box64（x86_64 → arm64 动态重编译）。 */
        const val BOX64 = "libbox64.so"

        /** 哪个客机架构用哪个引擎可执行文件（保底那一套）。 */
        fun binaryName(arch: String): String? = when (arch) {
            GuestArch.X86_64 -> "qemu-x86_64"
            GuestArch.I386 -> "qemu-i386"
            else -> null
        }

        /** 引擎类型，决定要不要塞 Box64 专用的环境变量。 */
        fun isBox64(file: File?): Boolean = file != null && file.name.contains("box64")
    }

    private val dir = File(context.filesDir, "engines").apply { mkdirs() }

    fun dir(): File = dir

    /**
     * 内置的 Box64：它和 qemu-user 是同一层级的东西（用户态进程级翻译），区别在于它把 x86_64
     * 指令**动态重编译**成 arm64 机器码并缓存起来，而不是逐条解释。同一段循环跑第二遍时几乎只有
     * 寄存器搬运的成本，这是它能把"慢 10 倍"压到"慢 2 倍上下"的原因。
     *
     * 它不是虚拟机，也没有驱动：系统调用还是直通宿主内核，路径还是 PRoot 翻译，画面还是我们的 RFB。
     * 版本取自上游 ptitSeb/box64 v0.4.4，用 NDK 27 交叉编译到 arm64-v8a，只留 bionic 的
     * libc/libm/libdl 三个依赖（Android 上都有）。
     */
    fun box64(): File? {
        val f = File(context.applicationInfo.nativeLibraryDir, BOX64)
        return if (f.isFile && f.length() > 4L * 1024 * 1024) f else null
    }

    /**
     * 给某个架构挑引擎：x86_64 优先 Box64（快一个数量级），Box64 不在就退回 qemu-user；
     * i386 只有 qemu（Box64 只管 64 位）。
     */
    fun preferred(arch: String): File? = when (arch) {
        GuestArch.X86_64 -> box64() ?: binary(arch)
        else -> binary(arch)
    }

    /** 已装好的引擎可执行文件；没有或体积不对就返回 null。 */
    fun binary(arch: String): File? {
        val name = binaryName(arch) ?: return null
        val f = File(dir, name)
        return if (f.isFile && f.length() > 1L * 1024 * 1024) f else null
    }

    /** 界面用：已装了哪些引擎。 */
    fun installed(): List<String> = dir.listFiles()
        ?.filter { it.isFile && it.length() > 1L * 1024 * 1024 && it.canExecute() }
        ?.map { it.name }
        ?.sorted()
        .orEmpty()

    fun summary(): String {
        val parts = mutableListOf<String>()
        box64()?.let { parts += "box64 ${it.length() / 1024 / 1024}MB（内置·动态重编译）" }
        installed().filterNot { it.contains("box64") }.forEach { parts += it }
        return parts.joinToString(" · ").ifBlank { "未安装" }
    }

    /**
     * 确保某个架构的引擎在位：在就返回，不在就拉镜像、解出那一个文件。
     * 镜像 27 MB，只留 8 MB 的二进制，剩下的临时目录立刻删。
     */
    suspend fun ensure(arch: String, onStep: (String) -> Unit = {}): File = withContext(Dispatchers.IO) {
        binary(arch)?.let { return@withContext it }
        val name = binaryName(arch) ?: throw IllegalStateException(
            "$arch 没有可用的指令转换引擎（目前支持 x86_64 / i386）"
        )
        onStep("解析指令转换引擎镜像…")
        val plan = OciImage.resolve(IMAGE.substringBefore(':'), IMAGE.substringAfter(':'))
        val temp = File(context.cacheDir, "engine-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            OciImage.extract(plan, temp, onStep = onStep)
            val src = File(temp, "$IMAGE_PATH/$name")
            if (!src.isFile) throw IllegalStateException("引擎包里没有 $name")
            val machine = GuestArch.ofFile(src)
            if (machine != GuestArch.AARCH64) {
                throw IllegalStateException("引擎架构不对：$machine（需要 aarch64 才能在本机跑）")
            }
            src.parentFile?.let { /* 保持源目录不动，直接复制出去 */ }
            val dest = File(dir, name)
            val tmp = File(dir, "$name.part")
            src.copyTo(tmp, overwrite = true)
            runCatching { Os.chmod(tmp.absolutePath, 493) } // 0755
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            if (!dest.isFile || dest.length() < 1024 * 1024) {
                throw IllegalStateException("引擎落地失败（文件不完整）")
            }
            runCatching { Os.chmod(dest.absolutePath, 493) }
            onStep("引擎就绪：$name（${dest.length() / 1024 / 1024} MB）")
            dest
        } finally {
            runCatching { temp.deleteRecursively() }
        }
    }
}
