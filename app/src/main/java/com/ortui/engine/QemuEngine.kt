// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.engine

import com.ortui.data.DeviceCapabilities
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage
import java.io.File
import java.util.Locale

/**
 * QEMU 引擎：仅当应用私有目录中存在 libqemu-system-*.so 时可用。
 * 命令按 aarch64 virt 机器生成，磁盘镜像通过 virtio-blk 挂载。
 */
class QemuEngine(private val caps: DeviceCapabilities) : VmEngine {

    override val name: String = "QEMU / TCG"

    fun binary(): File? = caps.qemuBinary()

    override fun isAvailable(): Boolean = binary() != null

    override fun supports(image: SystemImage): Boolean =
        isAvailable() && image.bootable && image.kind.runnable

    override fun command(image: SystemImage): String = args(image).joinToString(" ") { quote(it) }

    fun args(image: SystemImage): List<String> {
        val bin = binary()
        val dir = File(image.dir)
        val disk = File(dir, image.bootDisk).takeIf { it.exists() }
            ?: dir.walkTopDown().filter { it.isFile }.maxByOrNull { it.length() }
            ?: return emptyList()

        val memMb = (caps.totalRamBytes / (1024 * 1024) / 3)
            .coerceIn(1024L, 4096L)
            .toInt()
        val cpus = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

        val list = mutableListOf(bin?.absolutePath ?: "qemu-system-aarch64")
        val machine = if (image.arch == "x86_64") "q35" else "virt"
        list += listOf("-M", machine)
        list += listOf("-cpu", "max")
        list += listOf("-smp", cpus.toString())
        list += listOf("-m", memMb.toString())
        list += listOf(
            "-drive",
            "if=none,id=hd0,file=${disk.absolutePath},format=raw,cache=unsafe"
        )
        list += listOf("-device", "virtio-blk-device,drive=hd0")
        list += listOf("-netdev", "user,id=net0", "-device", "virtio-net-device,netdev=net0")
        list += listOf("-nographic", "-serial", "stdio", "-monitor", "none")

        val kernel = dir.walkTopDown().firstOrNull {
            val n = it.name.lowercase(Locale.US)
            n == "vmlinuz" || n == "bzimage" || n == "image" || n == "kernel"
        }
        val initrd = dir.walkTopDown().firstOrNull {
            val n = it.name.lowercase(Locale.US)
            n.startsWith("initrd") || n.startsWith("initramfs")
        }
        if (kernel != null) {
            list += listOf("-kernel", kernel.absolutePath)
            initrd?.let { list += listOf("-initrd", it.absolutePath) }
            val root = if (image.kind == ImageKind.LINUX) "root=/dev/vda" else "root=/dev/ram0"
            list += listOf("-append", "console=ttyAMA0 $root rw")
        }
        return list
    }

    override fun launch(
        image: SystemImage,
        onLine: (String) -> Unit,
        onExit: (Int) -> Unit
    ): VmSession {
        val args = args(image)
        val process = ProcessBuilder(args).redirectErrorStream(true).start()
        Thread {
            var code = 0
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line -> onLine(line) }
                }
                code = process.waitFor()
            } catch (_: Exception) {
                code = -1
            } finally {
                onExit(code)
            }
        }.apply { isDaemon = true }.start()

        return object : VmSession {
            override val running: Boolean get() = process.isAlive
            override fun stop() {
                process.destroy()
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }

    private fun quote(value: String): String =
        if (value.contains(' ')) "\"$value\"" else value
}
