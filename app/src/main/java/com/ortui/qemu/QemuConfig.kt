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
    val extraArgs: List<String> = emptyList(),
    /** 识别出的 PC 系统类型，只用于界面说明。 */
    val guestKind: PcGuestKind = PcGuestKind.OTHER,
    /** Windows 期望本地时间 RTC；Linux 默认 UTC。 */
    val rtcLocalTime: Boolean = false,
    /** 非空时界面在启动阶段显示（例如 Windows 的实验性提示）。 */
    val experimentalNote: String? = null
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
            if (rtcLocalTime) {
                add("-rtc"); add("base=localtime")
            }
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
        const val VNC_BASE_PORT = 5900
        const val VNC_MAX_DISPLAY = 99

        const val WINDOWS_EXPERIMENTAL_NOTE =
            "实验性：纯 TCG 软件模拟，较慢；不内置微软镜像，请自备 Windows ISO"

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
         * Builds a config for an imported image. ISO files are inspected
         * (ISO9660) so Windows installers get the right machine profile; disks
         * that QEMU cannot open directly are converted to qcow2 with the
         * bundled qemu-img; an ISO with no disk gets a fresh sparse qcow2
         * install target.
         */
        fun fromImage(context: Context, image: SystemImage): QemuConfig {
            val dir = File(image.dir)
            val bootFile = File(dir, image.bootDisk).takeIf { it.isFile }
            val files = (dir.listFiles().orEmpty().toList() + listOfNotNull(bootFile))
                .filter { it.isFile }
                .distinctBy { it.absolutePath }
                .sortedBy { it.name }

            val iso = files.firstOrNull {
                PcDiskFormat.sniff(it) == "iso" || it.extension.lowercase(Locale.US) == "iso"
            }
            val isoInfo = iso?.let { runCatching { IsoInspector.inspect(it) }.getOrNull() }
            val windows = isoInfo?.guest == PcGuestKind.WINDOWS

            val diskFile = files.firstOrNull { file ->
                if (file == iso) return@firstOrNull false
                val sniffed = PcDiskFormat.sniff(file)
                PcDiskPlanner.isDiskExtension(file.extension) ||
                    (sniffed != null && sniffed in setOf("qcow2", "raw", "vpc", "vhdx", "vmdk", "vdi"))
            }
            val diskFormatHint = diskFile?.let {
                PcDiskFormat.sniff(it) ?: PcDiskPlanner.formatForExtension(it.extension)
            }

            val work = File(context.filesDir, "qemu-vm/${image.id}").apply { mkdirs() }
            val plan = PcDiskPlanner.plan(diskFormatHint, iso != null, windows)
            var disk = diskFile
            var format = "raw"
            when (plan.action) {
                PcDiskAction.NO_DISK -> disk = null
                PcDiskAction.USE_AS_IS -> format = plan.diskFormat
                PcDiskAction.CONVERT_TO_QCOW2 -> {
                    val source = diskFile ?: throw QemuRuntimeException(
                        "无法读取要转换的磁盘镜像：${image.bootDisk}"
                    )
                    val converted = File(work, "converted.qcow2")
                    if (!converted.isFile) {
                        QemuRuntime.run(
                            context, "qemu-img",
                            plan.convertArgs(source, converted),
                            timeoutSeconds = 1800
                        )
                    }
                    disk = converted
                    format = "qcow2"
                }
                PcDiskAction.CREATE_FRESH -> {
                    val fresh = File(work, "system.qcow2")
                    if (!fresh.isFile) {
                        QemuRuntime.run(
                            context, "qemu-img",
                            plan.createArgs(fresh),
                            timeoutSeconds = 600
                        )
                    }
                    disk = fresh
                    format = "qcow2"
                }
            }

            // PC 光盘 / 虚拟磁盘（VHD、VHDX…）一律走 x86_64；只有 Android 风格的
            // 磁盘镜像才按记录里的架构走 aarch64 virt。
            val pcLike = iso != null || windows ||
                (diskFormatHint != null && diskFormatHint in setOf("vpc", "vhdx", "vmdk", "vdi"))
            val arm = !pcLike &&
                (image.arch.contains("arm", true) || image.arch.contains("aarch64", true))
            val minMemory = if (windows) 2048L else 1024L
            val memoryMb = deviceMemoryMb(context).let { (it / 3).coerceIn(minMemory, 4096L).toInt() }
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
                bootFromCd = iso != null,
                guestKind = isoInfo?.guest ?: PcGuestKind.OTHER,
                rtcLocalTime = windows,
                experimentalNote = if (windows) WINDOWS_EXPERIMENTAL_NOTE else null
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
