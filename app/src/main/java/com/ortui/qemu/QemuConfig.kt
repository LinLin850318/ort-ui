package com.ortui.qemu

import android.app.ActivityManager
import android.content.Context
import com.ortui.model.SystemImage
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale

/**
 * Everything needed to start one QEMU VM: which system binary, machine,
 * memory, disks, ISO and the local VNC endpoint.
 */
data class QemuConfig(
    val name: String,
    val systemBinary: String,
    val machine: String,
    val cpu: String,
    val memoryMb: Int,
    val cpus: Int,
    val vncPort: Int,
    val disk: File?,
    val diskFormat: String,
    val iso: File?,
    val dataDir: File?,
    val serialLog: File?,
    val bootFromCd: Boolean,
    val kernel: File? = null,
    val initrd: File? = null,
    val kernelAppend: String? = null,
    val extraArgs: List<String> = emptyList()
) {
    val isX86: Boolean get() = systemBinary.endsWith("x86_64")

    fun args(): List<String> = buildList {
        add("-machine"); add(machine)
        add("-cpu"); add(cpu)
        add("-smp"); add(cpus.toString())
        add("-m"); add(memoryMb.toString())
        add("-accel"); add("tcg")
        add("-vnc"); add("127.0.0.1:${vncDisplayForPort(vncPort)}")
        dataDir?.let { add("-L"); add(it.absolutePath) }
        disk?.let {
            // IDE/SATA on x86 so Windows installers see the disk without
            // virtio drivers; virtio-blk on the aarch64 virt machine.
            val iface = if (isX86) "ide" else "virtio"
            add("-drive")
            add("file=${it.absolutePath},if=$iface,format=$diskFormat,cache=writeback")
        }
        iso?.let {
            add("-cdrom"); add(it.absolutePath)
        }
        if (bootFromCd) {
            add("-boot"); add("d")
        }
        add("-netdev"); add("user,id=net0")
        add("-device")
        add(if (isX86) "e1000,netdev=net0" else "virtio-net-pci,netdev=net0")
        // Absolute pointer, so VNC touch maps 1:1 instead of being a relative mouse.
        add("-device"); add("qemu-xhci")
        add("-device"); add("usb-tablet")
        if (isX86) {
            add("-vga"); add("std")
        } else {
            add("-device"); add("virtio-gpu-pci")
        }
        kernel?.let {
            add("-kernel"); add(it.absolutePath)
            initrd?.let { ramdisk -> add("-initrd"); add(ramdisk.absolutePath) }
            kernelAppend?.let { append -> add("-append"); add(append) }
        }
        serialLog?.let {
            add("-serial"); add("file:${it.absolutePath}")
        }
        add("-monitor"); add("none")
        addAll(extraArgs)
    }

    fun commandLine(): String = args().joinToString(" ") { if (' ' in it) "\"$it\"" else it }

    companion object {
        private val DISK_EXTENSIONS = setOf("qcow2", "img", "raw", "vmdk", "vhd", "vdi", "qcow")

        const val VNC_BASE_PORT = 5900
        const val VNC_MAX_DISPLAY = 99

        /** QEMU 的 -vnc host:display 里是 display 号，真实 TCP 端口是 5900 + display。 */
        fun vncDisplayForPort(port: Int): Int {
            val display = port - VNC_BASE_PORT
            require(display in 0..VNC_MAX_DISPLAY) {
                "VNC 端口必须在 $VNC_BASE_PORT..${VNC_BASE_PORT + VNC_MAX_DISPLAY} 之间：$port"
            }
            return display
        }

        fun vncPortForDisplay(display: Int): Int {
            require(display in 0..VNC_MAX_DISPLAY) { "VNC display 必须在 0..$VNC_MAX_DISPLAY 之间：$display" }
            return VNC_BASE_PORT + display
        }

        /** 在 5900..5999 中找一个真正空闲的端口，保证 QEMU 监听端口与客户端连接端口一致。 */
        fun freePort(): Int {
            for (display in 0..VNC_MAX_DISPLAY) {
                val port = VNC_BASE_PORT + display
                if (isPortFree(port)) return port
            }
            throw IllegalStateException("没有空闲的 VNC 端口（$VNC_BASE_PORT..${VNC_BASE_PORT + VNC_MAX_DISPLAY}）")
        }

        private fun isPortFree(port: Int): Boolean = try {
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            }
            true
        } catch (_: Exception) {
            false
        }

        /**
         * Builds a config for an imported image. Disks that QEMU cannot open
         * directly are converted to qcow2 with the bundled qemu-img; an ISO with
         * no disk gets a fresh 16 GiB qcow2 install target.
         */
        fun fromImage(context: Context, image: SystemImage): QemuConfig {
            val dir = File(image.dir)
            val files = dir.listFiles().orEmpty().sortedBy { it.name }
            val iso = files.firstOrNull { it.extension.lowercase(Locale.US) == "iso" }
            val rawDisk = files.firstOrNull {
                it.extension.lowercase(Locale.US) in DISK_EXTENSIONS
            } ?: File(dir, image.bootDisk).takeIf {
                it.isFile && it.extension.lowercase(Locale.US) in DISK_EXTENSIONS
            }

            val work = File(context.filesDir, "qemu-vm/${image.id}").apply { mkdirs() }
            var disk = rawDisk
            var format = "raw"
            if (rawDisk != null) {
                when (rawDisk.extension.lowercase(Locale.US)) {
                    "qcow2", "qcow" -> format = "qcow2"
                    "raw", "img" -> format = "raw"
                    else -> {
                        val converted = File(work, "converted.qcow2")
                        if (!converted.isFile) {
                            QemuRuntime.run(
                                context, "qemu-img",
                                listOf(
                                    "convert", "-O", "qcow2",
                                    rawDisk.absolutePath, converted.absolutePath
                                ),
                                timeoutSeconds = 900
                            )
                        }
                        disk = converted
                        format = "qcow2"
                    }
                }
            }
            if (disk == null && iso != null) {
                val fresh = File(work, "system.qcow2")
                if (!fresh.isFile) {
                    QemuRuntime.run(
                        context, "qemu-img",
                        listOf("create", "-f", "qcow2", fresh.absolutePath, "16G")
                    )
                }
                disk = fresh
                format = "qcow2"
            }

            val arm = image.arch.contains("arm", true) || image.arch.contains("aarch64", true)
            val memoryMb = deviceMemoryMb(context).let { (it / 3).coerceIn(1024L, 4096L).toInt() }
            val cpus = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            return QemuConfig(
                name = image.name,
                systemBinary = if (arm) "qemu-system-aarch64" else "qemu-system-x86_64",
                machine = if (arm) "virt" else "pc",
                cpu = "max",
                memoryMb = memoryMb,
                cpus = cpus,
                vncPort = freePort(),
                disk = disk,
                diskFormat = format,
                iso = iso,
                dataDir = null, // filled by the caller once the assets are unpacked
                serialLog = File(work, "serial.log"),
                bootFromCd = iso != null
            )
        }

        private fun deviceMemoryMb(context: Context): Long {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            return (info.totalMem / (1024 * 1024)).coerceAtLeast(1024)
        }
    }
}
