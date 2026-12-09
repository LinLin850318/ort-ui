package com.ortui.qemu

import android.app.ActivityManager
import android.content.Context
import com.ortui.data.AndroidBootPlanner
import com.ortui.data.BootImageException
import com.ortui.data.ImageFormat
import com.ortui.data.UnpackFormats
import com.ortui.model.PackageType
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
    val partitionDrives: List<AndroidBootPlanner.Partition> = emptyList(),
    val androidBoot: Boolean = false,
    val androidGsi: Boolean = false,
    val guestPageSize: Int = 4096,
    val experimentalNote: String = "",
    val extraArgs: List<String> = emptyList()
) {
    val isX86: Boolean get() = systemBinary.endsWith("x86_64")

    fun args(): List<String> = buildList {
        add("-machine"); add(machine)
        add("-cpu"); add(cpu)
        add("-smp"); add(cpus.toString())
        add("-m"); add(memoryMb.toString())
        add("-accel"); add("tcg")
        // Android 上没有可用的 GUI 后端；显式关掉本地显示，只保留 VNC。
        add("-display"); add("none")
        add("-vnc"); add("127.0.0.1:${vncDisplayForPort(vncPort)}")
        if (!isX86 && kernel == null) {
            // ARM virt 没有默认 BIOS，必须显式加载包内的 edk2 aarch64 固件，
            // 否则 CPU 从 0 地址执行空内存，VNC 会一直显示
            // "Display output is not active."。
            dataDir?.resolve("edk2-aarch64-code.fd")?.takeIf { it.isFile }?.let {
                add("-bios"); add(it.absolutePath)
            }
        }
        dataDir?.let { add("-L"); add(it.absolutePath) }
        disk?.let {
            // IDE/SATA on x86 so Windows installers see the disk without
            // virtio drivers; virtio-blk on the aarch64 virt machine.
            val iface = if (isX86) "ide" else "virtio"
            add("-drive")
            add("file=${it.absolutePath},if=$iface,format=$diskFormat,cache=writeback")
        }
        iso?.let {
            if (isX86) {
                add("-cdrom"); add(it.absolutePath)
            } else {
                // ARM virt 没有 IDE，-cdrom 会找不到总线。用 virtio-scsi 的光驱
                // 让固件和 Linux/Windows 安装器都能从 ISO 启动。
                add("-device"); add("virtio-scsi-pci")
                add("-drive"); add("if=none,id=cd0,media=cdrom,readonly=on,format=raw,file=${it.absolutePath}")
                add("-device"); add("scsi-cd,drive=cd0")
            }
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
        } else if (androidBoot && androidGsi) {
            // GSI 的 HWC/minigbm 需要一块已经存在的 DRM 显示；virtio-vga
            // 同时提供 VGA 兼容 surface 和 virtio-gpu，VNC 不会在 guest
            // 初始化 HWC 之前只显示 QEMU 的 640×480 占位图。
            add("-device"); add("virtio-vga")
        } else {
            // ramfb 让 UEFI 在加载 virtio-gpu 驱动前就能出画面，避免刚连上
            // VNC 时只看到 "Display output is not active."。
            add("-device"); add("virtio-gpu-pci,ramfb=on")
        }
        partitionDrives.forEachIndexed { index, part ->
            val id = "part$index"
            add("-drive")
            add("if=none,id=$id,format=${part.format},cache=writeback,file=${part.file.absolutePath}")
            // Android init 通过 virtio-blk 看到 /dev/vda、vdb…；serial 仅用于诊断。
            add("-device")
            add("virtio-blk-pci,drive=$id,serial=${part.name}")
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
        private val CONVERT_EXTENSIONS = setOf("vmdk", "vhd", "vdi", "qcow")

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
            // unpacked/ 是实际文件所在目录；只看顶层会漏掉 ISO/磁盘。
            val files = dir.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
            val iso = files.filter { UnpackFormats.isIso(it) }.maxByOrNull { it.length() }
            val diskCandidates = files.filter {
                it != iso && it.extension.lowercase(Locale.US) in DISK_EXTENSIONS
            }
            val rawDisk = diskCandidates.firstOrNull { candidate ->
                when (UnpackFormats.detect(candidate)) {
                    // qcow2 自身描述完整虚拟磁盘，直接交给 QEMU。
                    ImageFormat.QCOW2 -> true
                    // raw/img 只有在带 MBR/GPT 签名时才是完整磁盘；
                    // system.img/boot.img 这类分区镜像不能直接引导。
                    ImageFormat.RAW -> {
                        val ext = candidate.extension.lowercase(Locale.US)
                        ext !in setOf("img", "raw") || UnpackFormats.isWholeDisk(candidate)
                    }
                    // vmdk/vhd/vdi 等在下面转换成 qcow2 后再启动。
                    else -> candidate.extension.lowercase(Locale.US) in CONVERT_EXTENSIONS
                }
            } ?: File(dir, image.bootDisk).takeIf { candidate ->
                candidate.isFile &&
                    candidate != iso &&
                    candidate.extension.lowercase(Locale.US) in DISK_EXTENSIONS &&
                    (UnpackFormats.detect(candidate) == ImageFormat.QCOW2 ||
                        UnpackFormats.isWholeDisk(candidate))
            }

            val work = File(context.filesDir, "qemu-vm/${image.id}").apply { mkdirs() }
            val arm = image.arch.contains("arm", true) || image.arch.contains("aarch64", true)
            val packageType = PackageType.of(image.packageType)
            val bootPlan = if (iso == null && AndroidBootPlanner.canAttempt(files)) {
                try {
                    AndroidBootPlanner.plan(files, work, arm, packageType)
                } catch (e: BootImageException) {
                    throw QemuRuntimeException(e.message ?: "boot.img 不受支持")
                }
            } else null
            if (bootPlan != null) {
                val memoryMb = deviceMemoryMb(context).let { (it / 2).coerceIn(1536L, 4096L).toInt() }
                val cpus = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                return QemuConfig(
                    name = image.name,
                    systemBinary = if (arm) "qemu-system-aarch64" else "qemu-system-x86_64",
                    machine = if (arm) "virt,gic-version=3" else "pc",
                    cpu = "max",
                    memoryMb = memoryMb,
                    cpus = cpus,
                    vncPort = freePort(),
                    disk = null,
                    diskFormat = "raw",
                    iso = null,
                    // 直接 -kernel 不需要 UEFI，但 x86 仍需要 QEMU 的 BIOS/keymap
                    // 共享目录；ARM 也会从这里取 -L。
                    dataDir = QemuLocator.dataDir(context),
                    serialLog = File(work, "serial.log"),
                    bootFromCd = false,
                    kernel = bootPlan.kernel,
                    initrd = bootPlan.ramdisk,
                    kernelAppend = bootPlan.append,
                    partitionDrives = bootPlan.partitions,
                    androidBoot = true,
                    androidGsi = bootPlan.gsi,
                    guestPageSize = bootPlan.boot.pageSize,
                    experimentalNote = AndroidBootPlanner.summary(bootPlan) +
                        "；fstab: " + bootPlan.fstab.name
                )
            }
            var disk = rawDisk
            var format = "raw"
            if (rawDisk != null) {
                val detected = UnpackFormats.detect(rawDisk)
                when {
                    detected == ImageFormat.QCOW2 -> format = "qcow2"
                    rawDisk.extension.lowercase(Locale.US) in CONVERT_EXTENSIONS -> {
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
                    else -> format = "raw"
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
            if (disk == null && iso == null) {
                throw QemuRuntimeException(
                    "没有可启动的完整磁盘、ISO、或可配对的 boot.img+system/vendor 分区。" +
                        "Android 分区启动需要 boot.img（kernel+ramdisk）与至少一个 system/vendor 分区；" +
                        "GSI 还需要匹配的内核。super.img 请先导出分区。"
                )
            }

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
                bootFromCd = iso != null,
                experimentalNote = when {
                    image.kind == com.ortui.model.ImageKind.VENDOR -> "厂商全量包（实验性）"
                    image.kind == com.ortui.model.ImageKind.ANDROID_GSI -> "GSI（实验性）"
                    image.kind == com.ortui.model.ImageKind.ANDROID -> "Android 分区/完整磁盘（实验性）"
                    else -> ""
                }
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
