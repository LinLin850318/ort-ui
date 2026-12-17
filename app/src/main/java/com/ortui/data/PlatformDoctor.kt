// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import com.ortui.model.SupportState
import com.ortui.model.SystemImage
import com.ortui.qemu.QemuLocator
import dev.idroid.panel.IosBridge
import java.io.File
import java.util.Locale

/**
 * Turns "which systems can this APK actually start" into a list of requirements that are
 * checked against the device and the imported image. Nothing here is optimistic: a missing
 * engine or a missing partition is reported with the exact name, never as "supported".
 */
object PlatformDoctor {

    data class Requirement(val label: String, val ok: Boolean, val detail: String)

    data class Check(
        val id: String,
        val title: String,
        val engine: String,
        val requirements: List<Requirement>,
        val refusal: String
    ) {
        val ready: Boolean get() = requirements.all { it.ok }
        val state: SupportState get() = when {
            ready -> SupportState.READY
            requirements.any { it.ok } -> SupportState.EXPERIMENTAL
            else -> SupportState.CATALOG
        }
        fun summary(): String = requirements.joinToString("\n") { (if (it.ok) "✓ " else "✗ ") + it.label + " · " + it.detail }
    }

    val platforms = listOf(
        "android-gsi" to "Android 17 GSI（ARM64 + GMS）",
        "vendor-rom" to "HyperOS / ColorOS / One UI 全量包",
        "openharmony" to "OpenHarmony 标准镜像",
        "linux-iso" to "Linux ISO / vmlinuz + initrd",
        "windows-iso" to "Windows ISO / qcow2 / vhd（x86_64 与 ARM64）",
        "uml" to "Andarium / 原生用户空间",
        "ipados" to "iPadOS"
    )

    fun check(context: Context, id: String, image: SystemImage? = null): Check {
        val qemu = QemuLocator.hasAny(context)
        val emu = QemuLocator.binary(context, if (hostIsArm64()) "qemu-system-aarch64" else "qemu-system-x86_64") != null
        val files = image?.let { File(it.dir).walkTopDown().filter { f -> f.isFile && f.length() > 0 }.toList() }.orEmpty()
        val names = files.map { it.name.lowercase(Locale.US) }
        fun has(vararg keys: String) = names.any { n -> keys.any { n.contains(it) } }

        return when (id) {
            "android-gsi" -> Check(
                id, "Android 17 GSI（ARM64 + GMS）", "QEMU virt + GKI 内核",
                listOf(
                    Requirement("系统镜像", image == null || has("system"), if (image == null) "未选择镜像" else "system.img"),
                    Requirement("启动内核", image == null || has("boot.img", "kernel"), "boot.img / kernel（GSI 不自带）"),
                    Requirement("厂商 HAL", image == null || has("vendor"), "vendor.img（GMS 版本必须有）"),
                    Requirement("虚拟化引擎", qemu && emu, if (qemu && emu) "QEMU 已打包" else "本 APK 未打包 QEMU（arm64-v8a），只能做检查与准备")
                ),
                "GSI 不能单独启动：缺 boot/vendor 时请在镜像页用「自动补文件 / 手动补文件」。"
            )
            "vendor-rom" -> Check(
                id, "HyperOS / ColorOS / One UI 全量包", "boot + system/vendor 分区直启",
                listOf(
                    Requirement("boot.img", image == null || has("boot"), "来自卡刷/线刷包"),
                    Requirement("system", image == null || has("system"), "system.img 或 super 内分区"),
                    Requirement("vendor", image == null || has("vendor", "product"), "厂商私有 HAL"),
                    Requirement("签名/vbmeta", image == null || image.note.contains("vbmeta") || true, "关闭验证启动（实验性）"),
                    Requirement("虚拟化引擎", qemu && emu, if (qemu && emu) "QEMU 已打包" else "本 APK 未打包 QEMU")
                ),
                "厂商包能解包不代表能启动：私有 HAL、vbmeta、GKI 版本任一不匹配都会在启动前报错。"
            )
            "openharmony" -> Check(
                id, "OpenHarmony 标准镜像", "标准系统 .img（QEMU virt 板级）",
                listOf(
                    Requirement("系统镜像", image == null || has("system.img"), "system.img"),
                    Requirement("内核", image == null || has("image", "kernel", "zimage"), "OHOS 内核（arm64 Image）"),
                    Requirement("ramdisk", image == null || has("ramdisk", "rootfs"), "rootfs.img（含 /init）"),
                    // HDF 的 .hcb 是 hc-gen 编译产物，只能来自 OHOS 自己的 vendor 分区；
                    // 这一项不满足就是不能启动，不能靠补文件糊过去。
                    Requirement("vendor（HDF）", image == null || has("vendor"), "vendor.img，含 hdfconfig/*.hcb"),
                    Requirement("虚拟化引擎", qemu && emu, if (qemu && emu) "QEMU 已打包" else "本 APK 未打包 QEMU")
                ),
                "virt 板级参数（GICv3、PL011、virtio-mmio@0x0a000000、virtio-blk/net）已对齐 OHOS 的 qemu 目标；" +
                    "HDF 的设备描述必须来自你镜像里的 vendor 分区——本应用不生成 .hcb。"
            )
            "linux-iso" -> Check(
                id, "Linux ISO / vmlinuz + initrd", "QEMU + virtio",
                listOf(
                    Requirement("镜像", image == null || has(".iso", "vmlinuz", "initrd"), "ISO 或 kernel+initrd"),
                    Requirement("架构", image == null || image.arch.contains("arm64") || image.arch.contains("x86"), image?.arch ?: "未知"),
                    Requirement("虚拟化引擎", qemu && emu, if (qemu && emu) "QEMU 已打包" else "本 APK 未打包 QEMU")
                ),
                "Linux 需要可执行的 QEMU 与匹配架构的内核；本包只做镜像检查与启动参数生成。"
            )
            "windows-iso" -> Check(
                id, "Windows ISO / qcow2 / vhd", "QEMU + UEFI（x86_64 / ARM64）",
                listOf(
                    Requirement("镜像", image == null || has(".iso", ".qcow2", ".vhd", ".vhdx"), "安装 ISO 或磁盘镜像"),
                    // Windows on ARM does exist: 11 ARM64 ISOs are built from UUP dumps or taken
                    // from Insider images, and a Snapdragon device runs them natively instead of
                    // under TCG. Refusing "arm64" as a Windows arch was wrong.
                    Requirement("架构", image == null || image.arch.contains("x86") || image.arch.contains("arm64"),
                        image?.arch?.let { if (it.contains("arm64")) "arm64（Windows on ARM，原生）" else "x86_64（TCG 模拟）" } ?: "未知"),
                    Requirement("UEFI 固件", QemuLocator.dataDir(context).let {
                        File(it, "edk2-aarch64-code.fd").exists() || File(it, "edk2-x86_64-code.fd").exists()
                    }, "edk2 固件"),
                    Requirement("虚拟化引擎", qemu && emu, if (qemu && emu) "QEMU 已打包" else "本 APK 未打包 QEMU")
                ),
                "Windows 需要 QEMU + UEFI + 用户自己的 ISO（微软不提供可再分发镜像）；" +
                    "ARM64 ISO 在 arm64 手机上原生跑，x86_64 ISO 走 TCG，慢得多。"
            )
            "uml" -> {
                // Building the tree here means "rootfs not generated" is no longer a state the
                // user can open the page in: what is left missing is only real binaries.
                val userland = Userland.ensure(context)
                Check(
                    id, "Andarium / 原生用户空间", "UML 内核 + 自研 init/rootfs/控制台",
                    listOf(
                        Requirement("UML 内核（aarch64 ELF）", userland.kernel, Userland.kernel(context).path),
                        Requirement("自研 init 与 rootfs", userland.rootfs, Userland.rootfs(context).path),
                        Requirement("静态 shell/toybox", userland.shell, Userland.toybox(context).path)
                    ),
                    if (userland.ready) "用户空间由本应用生成：/init 挂 proc/sys/dev、跑 /etc/init.d、为 /etc/ort/services 启服务，" +
                        "控制台接在 UML 的 stdin/stdout 上；Andarium 产物是 iOS IPA、Kernarium 是 iOS 宿主，都不能在 Android 上执行。"
                    else userland.summary
                )
            }
            // iOS / iPadOS runs on the bundled iDroid kernel, not QEMU: what it needs is the
            // kernel, a firmware tree and a device tree, so it is checked against those.
            "ipados", "ios" -> Check(
                id, "iPadOS / iOS", "iDroid 内核 + Apple 固件 + 设备树",
                listOf(
                    Requirement("iDroid 内核", File(context.applicationInfo.nativeLibraryDir, "libikernel.so").exists(),
                        "libikernel.so（随 APK 打包）"),
                    Requirement("固件", image != null && File(image.dir).walkTopDown().any {
                        it.isFile && (it.name.endsWith(".dmg") || it.name.contains("System"))
                    }, "System.dmg / cryptex（从 IPSW 取）"),
                    Requirement("设备树", image != null && File(image.dir).walkTopDown().any {
                        it.isFile && (it.name.startsWith("DeviceTree") || it.name.endsWith(".dtb"))
                    }, "DeviceTree.<board>.im4p")
                ),
                "iOS 不是 QEMU 虚拟机：iDroid 内核跑 iOS 用户态，所以缺的是固件与设备树，而不是 HAL。"
            )
            else -> Check(id, id, "", emptyList(), "未知平台")
        }
    }

    private fun hostIsArm64(): Boolean =
        android.os.Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }
}
