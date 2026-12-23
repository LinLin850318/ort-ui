// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.app.ActivityManager
import android.content.Context
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale

/**
 * 一台 PC 虚拟机的启动配置：机器、内存、CPU、磁盘、安装盘、VNC 端点、9p 共享目录。
 *
 * 这个应用只跑 PC 系统，所以这里没有 Android 分区、boot.img、GSI 之类的东西：
 * 要么是从 ISO 装系统，要么是一块已经装好的磁盘。
 *
 * 所有参数都围绕"没有 KVM 的手机上，把 TCG 榨到极限"来写：
 * MTTCG 多线程翻译、加大翻译块缓存、异步 IO 线程、writeback 缓存、
 * 内核随机数直通、9p 共享目录、绝对定位触摸板。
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
    /** Windows 用本地时间 RTC，Linux 用 UTC。 */
    val rtcLocalTime: Boolean = false,
    val extraArgs: List<String> = emptyList(),
    /** 非空时开一条 QMP 控制通道（暂停 / 继续 / 快照 / 直采画面）。 */
    val qmpSocket: File? = null,
    val gpuRoute: GpuRoute = GpuRoute.AUTO,
    /** virtio-9p 共享目录：客机挂载后能直接读写宿主这个文件夹。 */
    val shareDir: File? = null,
    /** 端口转发：宿主端口 → 客机端口，把客机里的服务开到手机上。 */
    val hostForwards: List<Pair<Int, Int>> = emptyList(),
    /** 显示分辨率覆盖；空则跟随窗口。 */
    val framebuffer: Pair<Int, Int>? = null,
    /** 运行时探测到有 virgl：走 virtio-gpu-gl，客机自己合成画面，省掉一层拷贝。 */
    val gl: Boolean = false,
    /** 块层支持 io_uring 时用它，装系统时队列深度比 threads 高。 */
    val ioUring: Boolean = false,
    val experimentalNote: String? = null
) {
    val isX86: Boolean get() = systemBinary.endsWith("x86_64")

    fun args(): List<String> = buildList {
        val route = if (gpuRoute == GpuRoute.AUTO) GpuRoutePref.current else gpuRoute
        // MTTCG：一个 vCPU 一条翻译线程；tb-size 加大，反复翻译同一段代码的次数明显下降。
        // 纯 TCG 下这两项是收益最大、零风险的一档。
        add("-accel"); add("tcg,thread=multi,tb-size=1024")
        add("-machine"); add(machine)
        add("-cpu"); add(cpu)
        add("-smp"); add(cpus.toString())
        add("-m"); add(memoryMb.toString())
        add("-no-user-config"); add("-nodefaults")
        // 手机上没 GUI 后端，只留 VNC；触摸/键鼠事件走同一套协议。
        add("-display"); add("none")
        add("-vnc"); add("127.0.0.1:${vncDisplayForPort(vncPort)}")
        if (!isX86) {
            // ARM virt 没有默认固件：edk2 的 code 与 vars 两块 pflash 都要挂，
            // 否则 UEFI 写不了 NVRAM，画面停在启动早期。
            val code = dataDir?.resolve("edk2-aarch64-code.fd")?.takeIf { it.isFile }
            val varsSrc = dataDir?.resolve("edk2-arm-vars.fd")?.takeIf { it.isFile }
            if (code != null && varsSrc != null) {
                val vars = dataDir.resolve("vars-aarch64.fd")
                if (!vars.isFile || vars.length() != varsSrc.length()) {
                    runCatching { varsSrc.copyTo(vars, overwrite = true) }
                }
                add("-drive"); add("if=pflash,format=raw,readonly=on,file=${code.absolutePath}")
                add("-drive"); add("if=pflash,format=raw,file=${vars.absolutePath}")
            } else if (code != null) {
                add("-bios"); add(code.absolutePath)
            }
        }
        dataDir?.let { add("-L"); add(it.absolutePath) }
        disk?.let {
            val iface = if (isX86) "ide" else "virtio"
            add("-drive")
            // aio=threads：块层读写各占线程，和 vCPU 线程并行，装系统时明显快。
            add(
                "file=${it.absolutePath},if=$iface,format=$diskFormat," +
                    "cache=writeback,aio=${if (ioUring) "io_uring" else "threads"},discard=unmap"
            )
        }
        iso?.let {
            if (isX86) {
                add("-drive"); add("if=none,id=cd0,media=cdrom,readonly=on,format=raw,file=${it.absolutePath}")
                add("-device"); add("ide-cd,drive=cd0")
            } else {
                add("-device"); add("virtio-scsi-pci")
                add("-drive"); add("if=none,id=cd0,media=cdrom,readonly=on,format=raw,file=${it.absolutePath}")
                add("-device"); add("scsi-cd,drive=cd0")
            }
        }
        // 默认"先硬盘后光驱"：空盘不可引导时固件自动落到安装盘，装完重启就直接进系统，
        // 不会出现"每次开机又进安装程序"的死循环；要重装时再把 bootFromCd 打开。
        add("-boot")
        add(if (bootFromCd) "order=dc,menu=off,reboot-timeout=0" else "order=cd,menu=off,reboot-timeout=0")
        val forward = hostForwards.joinToString("") { (host, guest) ->
            ",hostfwd=tcp:127.0.0.1:$host-:$guest"
        }
        add("-netdev"); add("user,id=net0$forward")
        add("-device"); add(if (isX86) "e1000,netdev=net0" else "virtio-net-pci,netdev=net0")
        // 绝对定位：VNC 上的触摸落到客机是点哪指哪，不是相对鼠标。
        add("-device"); add("qemu-xhci")
        add("-device"); add("usb-tablet")
        // 客机 /dev/random 由宿主喂，省掉熵不足导致的启动卡顿（现代 Linux 装机会等它）。
        add("-object"); add("rng-random,filename=/dev/urandom,id=rng0")
        add("-device"); add("virtio-rng-pci,rng=rng0")
        add("-rtc"); add(if (rtcLocalTime) "base=localtime,clock=host" else "base=utc,clock=host")
        if (isX86) {
            if (gl) {
                add("-device"); add("virtio-vga-gl")
            } else {
                add("-vga"); add("std")
            }
        } else {
            var device = when {
                gl -> "virtio-gpu-gl-pci"
                route == GpuRoute.VIRTIO_VGA -> "virtio-vga"
                else -> "virtio-gpu-pci,ramfb=on"
            }
            if (!gl) {
                val (w, h) = framebuffer ?: GpuRoutePref.framebuffer()
                device += ",xres=$w,yres=$h"
            }
            add("-device"); add(device)
        }
        // 9p：宿主与客机之间第三个数据通道（HTTP 宿主桥之外的文件级通道）。
        shareDir?.let { folder ->
            folder.mkdirs()
            add("-virtfs")
            add("local,path=${folder.absolutePath},mount_tag=youguest,security_model=none,multidevs=remap")
        }
        serialLog?.let {
            add("-serial"); add("file:${it.absolutePath}")
        }
        if (qmpSocket != null) {
            add("-qmp"); add("unix:${qmpSocket.absolutePath},server=on,wait=off")
        } else {
            add("-monitor"); add("none")
        }
        addAll(extraArgs)
    }

    fun commandLine(): String = args().joinToString(" ") { if (' ' in it) "\"$it\"" else it }

    companion object {
        private val DISK_EXTENSIONS = setOf("qcow2", "img", "raw", "vmdk", "vhd", "vhdx", "vdi", "qcow")
        private const val CONVERT_EXTENSIONS = "vmdk,vhd,vhdx,vdi,qcow"

        const val VNC_BASE_PORT = 5900
        const val VNC_MAX_DISPLAY = 99

        const val WINDOWS_NOTE = "Windows on TCG：装上后关掉动画与搜索索引会明显更快"
        const val LINUX_NOTE = "Linux on TCG：选轻量桌面（XFCE/LXQt）比 GNOME 流畅得多"

        fun vncDisplayForPort(port: Int): Int {
            val display = port - VNC_BASE_PORT
            require(display in 0..VNC_MAX_DISPLAY) {
                "VNC 端口必须在 $VNC_BASE_PORT..${VNC_BASE_PORT + VNC_MAX_DISPLAY} 之间：$port"
            }
            return display
        }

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

        fun deviceMemoryMb(context: Context): Long {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            return (info.totalMem / (1024 * 1024)).coerceAtLeast(1024)
        }

        /**
         * 从库里的一行记录生成启动配置：
         * ISO 装机 + 稀疏 qcow2 目标盘；已有磁盘则按格式直接开或先转 qcow2。
         */
        fun fromImage(context: Context, image: SystemImage): QemuConfig {
            val caps = QemuCapabilities.of(context)
            val dir = File(image.dir)
            val files = (dir.walkTopDown().filter { it.isFile }.toList())
                .distinctBy { it.absolutePath }
                .sortedBy { it.path }

            val iso = files
                .filter { PcDiskFormat.sniff(it) == "iso" || it.extension.equals("iso", true) }
                .maxByOrNull { it.length() }
            val isoInfo = iso?.let { runCatching { IsoInspector.inspect(it) }.getOrNull() }
            val windows = isoInfo?.guest == PcGuestKind.WINDOWS

            val work = File(context.filesDir, "qemu-vm/${image.id}").apply { mkdirs() }
            val arm = image.arch.contains("arm", true) || image.arch.contains("aarch64", true)

            val rawDisk = files.firstOrNull { candidate ->
                candidate != iso && run {
                    val ext = candidate.extension.lowercase(Locale.US)
                    ext in DISK_EXTENSIONS && (PcDiskFormat.sniff(candidate) != "iso")
                }
            } ?: File(dir, image.bootDisk).takeIf { it.isFile && it != iso }

            val diskHint = rawDisk?.let {
                PcDiskFormat.sniff(it) ?: PcDiskPlanner.formatForExtension(it.extension)
            }
            val plan = PcDiskPlanner.plan(diskHint, iso != null, windows)
            var disk = rawDisk
            var format = "raw"
            when (plan.action) {
                PcDiskAction.NO_DISK -> disk = null
                PcDiskAction.USE_AS_IS -> format = plan.diskFormat
                PcDiskAction.CONVERT_TO_QCOW2 -> {
                    val source = rawDisk ?: throw QemuRuntimeException("无法读取要转换的磁盘镜像：${image.bootDisk}")
                    val converted = File(work, "converted.qcow2")
                    if (!converted.isFile) {
                        QemuRuntime.run(context, "qemu-img", plan.convertArgs(source, converted), timeoutSeconds = 3600)
                    }
                    disk = converted
                    format = "qcow2"
                }
                PcDiskAction.CREATE_FRESH -> {
                    val fresh = File(work, "system.qcow2")
                    if (!fresh.isFile) {
                        QemuRuntime.run(context, "qemu-img", plan.createArgs(fresh), timeoutSeconds = 600)
                    }
                    disk = fresh
                    format = "qcow2"
                }
            }
            if (disk == null && iso == null) {
                throw QemuRuntimeException("这台虚拟机既没有安装盘也没有磁盘，先添加一个 ISO 或磁盘镜像。")
            }

            val memDefault = if (windows) 2048 else 1536
            val memoryMb = image.memoryMb.takeIf { it >= 512 }
                ?: deviceMemoryMb(context).let { (it / 2).coerceIn(memDefault.toLong(), 4096L).toInt() }
            val cpus = image.cpus.takeIf { it >= 1 }
                ?: Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

            return QemuConfig(
                name = image.name,
                systemBinary = if (arm) "qemu-system-aarch64" else "qemu-system-x86_64",
                machine = if (arm) "virt,gic-version=3,highmem=on" else "pc",
                cpu = "max",
                memoryMb = memoryMb,
                cpus = cpus,
                vncPort = freePort(),
                disk = disk,
                diskFormat = format,
                iso = iso,
                dataDir = null, // 调用方解包资源后填 QemuLocator.dataDir
                serialLog = File(work, "serial.log"),
                // 装了系统就从硬盘起：目标盘写进去超过 2 GB 就认为装过，
                // 否则 Windows 会每次开机又进安装程序，装完的系统再也进不去。
                bootFromCd = false,
                rtcLocalTime = windows,
                shareDir = File(context.filesDir, "share"),
                hostForwards = image.forwardsList(),
                framebuffer = image.resolutionPair(),
                gl = caps.gl,
                ioUring = caps.ioUring,
                experimentalNote = when {
                    windows -> WINDOWS_NOTE
                    image.kind == ImageKind.LINUX -> LINUX_NOTE
                    else -> null
                }
            )
        }
    }
}

/** 图形设备路线：QEMU 只开 VNC，画面由应用取走。 */
enum class GpuRoute(val label: String, val note: String) {
    AUTO("自动", "arm64 走 virtio-gpu-pci + ramfb"),
    VIRTIO_GPU("virtio-gpu", "标准 virtio-gpu-pci + ramfb，客机只看到 virtio-gpu"),
    VIRTIO_VGA("virtio-vga", "virtio-gpu 带 VGA 兼容面，老固件/老内核更稳")
}
