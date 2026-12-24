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

        /** 哪个客机架构用哪个引擎可执行文件。 */
        fun binaryName(arch: String): String? = when (arch) {
            GuestArch.X86_64 -> "qemu-x86_64"
            GuestArch.I386 -> "qemu-i386"
            else -> null
        }
    }

    private val dir = File(context.filesDir, "engines").apply { mkdirs() }

    fun dir(): File = dir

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

    fun summary(): String = installed().joinToString(" · ").ifBlank { "未安装" }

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
