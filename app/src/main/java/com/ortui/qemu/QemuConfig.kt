// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.app.ActivityManager
import android.content.Context
import com.ortui.hal.DevicePolicy
import com.ortui.hal.GuestDevice
import com.ortui.hal.HalProtocol
import com.ortui.data.AndroidBootPlanner
import com.ortui.data.BootImageException
import com.ortui.data.ImageFormat
import com.ortui.data.OhosVirt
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
    /** 识别出的 PC 系统类型，只用于界面说明。 */
    val guestKind: PcGuestKind = PcGuestKind.OTHER,
    /** Windows 期望本地时间 RTC；Linux 默认 UTC。 */
    val rtcLocalTime: Boolean = false,
    /** 非空时界面在启动阶段显示（例如 Windows 的实验性提示）。 */
    val experimentalNote: String? = null,
    val extraArgs: List<String> = emptyList(),
    /** 大于 0 时把宿主 127.0.0.1:adbPort 转发到 guest 的 5555（adbd）。 */
    val adbPort: Int = 0,
    /** 非空时开一条 QMP 控制通道，暂停 / 继续 / 快照都走它。 */
    val qmpSocket: File? = null,
    /** 图形设备路线；AUTO 沿用按镜像类型自动挑选的历史行为。 */
    val gpuRoute: GpuRoute = GpuRoute.AUTO,
    /** 客机 HAL 桥：每个通道一条 virtio-serial 口，走应用自己开的 unix socket。 */
    val halPorts: List<HalPort> = emptyList(),
    /** 一台虚拟机的可调项（端口映射、共享目录、SELinux、分辨率…）。 */
    val tuning: VmTuning = VmTuning(),
    /** 设备权限策略：被拒绝的设备不挂 virtio-serial 口，客机看不到它。 */
    val policy: DevicePolicy = DevicePolicy()
) {
    val isX86: Boolean get() = systemBinary.endsWith("x86_64")

    fun args(): List<String> = buildList {
        // 界面里选过的路线优先；AUTO 表示沿用历史自动判定。
        val route = if (gpuRoute == GpuRoute.AUTO) GpuRoutePref.current else gpuRoute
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
            // ARM virt 的 UEFI 需要 code + 可写 vars 两块 pflash：只把 code 当 -bios
            // 加载时 EDK2 写不了 NVRAM，会停在启动早期，VNC 就是一片黑。
            val code = dataDir?.resolve("edk2-aarch64-code.fd")?.takeIf { it.isFile }
            val varsSrc = dataDir?.resolve("edk2-arm-vars.fd")?.takeIf { it.isFile }
            if (code != null && varsSrc != null) {
                val vars = dataDir.resolve("vars-aarch64.fd")
                if (!vars.isFile || vars.length() != varsSrc.length()) {
                    runCatching { varsSrc.copyTo(vars, overwrite = true) }
                }
                if (vars.isFile && vars.length() == code.length()) {
                    add("-drive"); add("if=pflash,format=raw,readonly=on,file=${code.absolutePath}")
                    add("-drive"); add("if=pflash,format=raw,file=${vars.absolutePath}")
                } else {
                    add("-bios"); add(code.absolutePath)
                }
            } else if (code != null) {
                add("-bios"); add(code.absolutePath)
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
        add("-netdev")
        add(buildString {
            append("user,id=net0")
            if (adbPort > 0) append(",hostfwd=tcp:127.0.0.1:$adbPort-:5555")
            tuning.portForwards
                .filter { it.hostPort != adbPort }
                .forEach { append("," + it.toHostFwd()) }
        })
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
            // 三条可选路线共用同一套显示通路（-display none + VNC + QMP 直采）：
            //  AUTO       历史行为，GSI 用 virtio-vga，其余 virtio-gpu-pci
            //  VIRTIO_GPU 统一走标准 virtio-gpu-pci，客机只看到 virtio-gpu
            //  VIRTIO_VGA 统一走 virtio-vga，同时提供 VGA 兼容面
            // ramfb 让 UEFI 在加载 virtio-gpu 驱动前就能出画面，避免刚连上
            // VNC 时只看到 "Display output is not active."。
            var device = when (route) {
                GpuRoute.VIRTIO_GPU -> "virtio-gpu-pci,ramfb=on"
                GpuRoute.VIRTIO_VGA -> "virtio-vga"
                GpuRoute.AUTO ->
                    if (androidBoot && androidGsi) "virtio-vga" else "virtio-gpu-pci,ramfb=on"
            }
            tuning.displaySize()?.let { (w, h) ->
                // virtio-gpu 支持固定 EDID 尺寸；客机据此选分辨率，不再被宿主机缩放。
                if (device.startsWith("virtio-gpu")) device += ",xres=$w,yres=$h"
            }
            add("-device"); add(device)
        }
        // DENY 的口连 -chardev 都不生成，避免客机枚举到一个永远连不上的端口。
        val usablePorts = halPorts.filter { port ->
            port.channel == HalProtocol.CH_CONTROL ||
                GuestDevice.ofChannel(port.channel)?.let { policy.allows(it) } != false
        }
        if (usablePorts.isNotEmpty()) {
            // 只用一个 virtio-serial 控制器，多口挂它的 .0 总线上；
            // QEMU 以客户端身份连应用开的 unix socket，应用没起来时管道直接关闭，不会阻塞启动。
            add("-device"); add("virtio-serial-pci,id=virtserial0")
            usablePorts.forEach { port ->
                val id = "hal${port.channel}"
                add("-chardev")
                add("socket,id=$id,path=${port.path.absolutePath},server=off")
                add("-device")
                add("virtserialport,id=vport${port.channel},chardev=$id,name=${port.name}")
            }
        }
        partitionDrives.forEachIndexed { index, part ->
            val id = "part$index"
            add("-drive")
            add("if=none,id=$id,format=${part.format},cache=writeback,file=${part.file.absolutePath}")
            // Android init 通过 virtio-blk 看到 /dev/vda、vdb…；serial 仅用于诊断。
            add("-device")
            add("virtio-blk-pci,drive=$id,serial=${part.name}")
        }
        addAll(tuning.shareArgs)
        kernel?.let {
            add("-kernel"); add(it.absolutePath)
            initrd?.let { ramdisk -> add("-initrd"); add(ramdisk.absolutePath) }
            val extra = tuning.appendExtra()
            val merged = listOfNotNull(kernelAppend, extra).joinToString(" ").trim()
            if (merged.isNotEmpty()) {
                add("-append"); add(merged)
            }
        }
        serialLog?.let {
            add("-serial"); add("file:${it.absolutePath}")
        }
        if (qmpSocket != null) {
            // QMP 用文件系统 unix socket：应用侧用 LocalSocket 连，能暂停、继续、存快照。
            add("-qmp"); add("unix:${qmpSocket.absolutePath},server=on,wait=off")
        } else {
            add("-monitor"); add("none")
        }
        addAll(extraArgs)
    }

    fun commandLine(): String = args().joinToString(" ") { if (' ' in it) "\"$it\"" else it }

    companion object {
        private val DISK_EXTENSIONS = setOf("qcow2", "img", "raw", "vmdk", "vhd", "vdi", "qcow")
        private val CONVERT_EXTENSIONS = setOf("vmdk", "vhd", "vdi", "qcow")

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
         * Builds a config for an imported image. Android boot.img + system/vendor
         * partitions get a direct kernel/ramdisk boot; ISO files are inspected
         * (ISO9660) so Windows installers get the right machine profile; disks
         * that QEMU cannot open directly are converted to qcow2 with the
         * bundled qemu-img; an ISO with no disk gets a fresh sparse qcow2
         * install target.
         */
        fun fromImage(context: Context, image: SystemImage): QemuConfig {
            val dir = File(image.dir)
            // unpacked/ 是实际文件所在目录；只看顶层会漏掉 ISO/磁盘。
            val bootFile = File(dir, image.bootDisk).takeIf { it.isFile }
            val files = (dir.walkTopDown().filter { it.isFile }.toList() + listOfNotNull(bootFile))
                .distinctBy { it.absolutePath }
                .sortedBy { it.path }

            val iso = files
                .filter { UnpackFormats.isIso(it) || PcDiskFormat.sniff(it) == "iso" }
                .maxByOrNull { it.length() }
            val isoInfo = iso?.let { runCatching { IsoInspector.inspect(it) }.getOrNull() }
            val windows = isoInfo?.guest == PcGuestKind.WINDOWS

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

            val diskCandidates = files.filter { file ->
                if (file == iso) return@filter false
                val sniffed = PcDiskFormat.sniff(file)
                PcDiskPlanner.isDiskExtension(file.extension) ||
                    file.extension.lowercase(Locale.US) in DISK_EXTENSIONS ||
                    (sniffed != null && sniffed in setOf("qcow2", "raw", "vpc", "vhdx", "vmdk", "vdi"))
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
                    else -> {
                        val sniffed = PcDiskFormat.sniff(candidate)
                        candidate.extension.lowercase(Locale.US) in CONVERT_EXTENSIONS ||
                            (sniffed != null && sniffed in setOf("vpc", "vhdx", "vmdk", "vdi"))
                    }
                }
            } ?: File(dir, image.bootDisk).takeIf { candidate ->
                candidate.isFile &&
                    candidate != iso &&
                    (PcDiskPlanner.isDiskExtension(candidate.extension) ||
                        candidate.extension.lowercase(Locale.US) in DISK_EXTENSIONS) &&
                    (UnpackFormats.detect(candidate) == ImageFormat.QCOW2 ||
                        UnpackFormats.isWholeDisk(candidate))
            }
            val diskFormatHint = rawDisk?.let {
                PcDiskFormat.sniff(it) ?: PcDiskPlanner.formatForExtension(it.extension)
            }

            val plan = PcDiskPlanner.plan(diskFormatHint, iso != null, windows)
            var disk = rawDisk
            var format = "raw"
            when (plan.action) {
                PcDiskAction.NO_DISK -> disk = null
                PcDiskAction.USE_AS_IS -> format = plan.diskFormat
                PcDiskAction.CONVERT_TO_QCOW2 -> {
                    val source = rawDisk ?: throw QemuRuntimeException(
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
            if (disk == null && iso == null) {
                throw QemuRuntimeException(
                    "没有可启动的完整磁盘、ISO、或可配对的 boot.img+system/vendor 分区。" +
                        "Android 分区启动需要 boot.img（kernel+ramdisk）与至少一个 system/vendor 分区；" +
                        "GSI 还需要匹配的内核。super.img 请先导出分区。"
                )
            }

            // OpenHarmony 标准系统：没有 boot.img，靠 kernel + rootfs 与 system/vendor 分区，
            // 设备模型必须与它 vendor 里的 HDF 描述一致（virtio-mmio + GICv3 + PL011）。
            val ohos = if (iso == null && bootPlan == null) OhosVirt.plan(files) else null
            if (ohos != null && ohos.ready) {
                val memoryMb = deviceMemoryMb(context).let { (it / 2).coerceIn(2048L, 4096L).toInt() }
                val cpus = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                return QemuConfig(
                    name = image.name,
                    systemBinary = "qemu-system-aarch64",
                    machine = "virt,gic-version=3",
                    cpu = "max",
                    memoryMb = memoryMb,
                    cpus = cpus,
                    vncPort = freePort(),
                    disk = null,
                    diskFormat = "raw",
                    iso = null,
                    dataDir = QemuLocator.dataDir(context),
                    serialLog = File(work, "serial.log"),
                    bootFromCd = false,
                    kernel = ohos.kernel,
                    initrd = ohos.ramdisk,
                    kernelAppend = ohos.append,
                    partitionDrives = ohos.partitions,
                    // virtio-net 用 user 模式：OHOS 的 HDF 里有 virtio-net 节点，缺了它
                    // 内核侧网卡根本不出现。
                    extraArgs = listOf(
                        "-netdev", "user,id=net0",
                        "-device", "virtio-net-pci,netdev=net0"
                    ),
                    experimentalNote = "OpenHarmony 标准系统 · virt 板级参数；HDF 来自你镜像里的 vendor 分区"
                )
            }

            // ARM64 PC 介质（Windows on ARM、Ubuntu/Debian 的 arm64 ISO）在 arm64 手机上
            // 原生运行，不再一律塞给 x86_64 去 TCG；没写 arm64 的才走 x86_64。
            val pcArm = image.arch.contains("arm", true) || image.arch.contains("aarch64", true)
            val minMemory = if (windows) 2048L else 1024L
            val memoryMb = deviceMemoryMb(context).let { (it / 3).coerceIn(minMemory, 4096L).toInt() }
            val cpus = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            return QemuConfig(
                name = image.name,
                systemBinary = if (pcArm) "qemu-system-aarch64" else "qemu-system-x86_64",
                machine = if (pcArm) "virt" else "pc",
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
                experimentalNote = when {
                    windows -> WINDOWS_EXPERIMENTAL_NOTE
                    image.kind == com.ortui.model.ImageKind.VENDOR -> "厂商全量包（实验性）"
                    image.kind == com.ortui.model.ImageKind.ANDROID_GSI -> "GSI（实验性）"
                    image.kind == com.ortui.model.ImageKind.ANDROID -> "Android 分区/完整磁盘（实验性）"
                    else -> null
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

/**
 * 图形设备路线。三条路线共用"QEMU 只开 VNC、画面由应用取走"的显示模型，
 * 区别只在客机看到的那块显示设备。
 */
enum class GpuRoute(val label: String, val note: String) {
    AUTO("自动", "GSI 用 virtio-vga，其余 virtio-gpu-pci"),
    VIRTIO_GPU("virtio-gpu", "标准 virtio-gpu-pci + ramfb，客机只看到 virtio-gpu"),
    VIRTIO_VGA("virtio-vga", "virtio-gpu 带 VGA 兼容面，老固件/老内核更稳")
}

