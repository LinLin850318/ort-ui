// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.engine

import com.ortui.model.DeviceProfile
import com.ortui.model.SystemImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 演示引擎：不执行任何系统镜像，只按真实启动顺序回放一份日志。
 * 按所选机型配置输出对应厂商的启动阶段；所有日志明确标注「模拟输出」。
 */
class SimulatedEngine(private val profile: DeviceProfile? = null) : VmEngine {

    override val name: String = "演示引擎（模拟输出）"

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    override fun isAvailable(): Boolean = true

    override fun supports(image: SystemImage): Boolean = true

    override fun command(image: SystemImage): String =
        "# 演示模式不启动真实进程\nqemu-system-aarch64 -M virt -cpu max -m 2048 -drive file=${image.bootDisk}"

    override fun launch(
        image: SystemImage,
        onLine: (String) -> Unit,
        onExit: (Int) -> Unit
    ): VmSession {
        val lines = bootLog(image)
        val job: Job = scope.launch {
            onLine("[ort] 模拟输出：${profile?.title ?: image.name}，本次不执行真实镜像，仅回放启动日志。")
            for (line in lines) {
                if (!isActive) break
                onLine(line)
                delay(120)
            }
            onExit(0)
        }
        return object : VmSession {
            override val running: Boolean get() = job.isActive
            override fun stop() {
                job.cancel()
                onExit(0)
            }
        }
    }

    private fun bootLog(image: SystemImage): List<String> {
        val family = profile?.family.orEmpty()
        val os = profile?.os.orEmpty()
        return when {
            family.contains("openharmony") || os.contains("openharmony", true) ->
                openHarmonyLog()
            family.contains("oppo") || family.contains("oneplus") || family.contains("realme") ||
                os.contains("coloros", true) || os.contains("realme", true) -> colorOsLog()
            family.contains("xiaomi") || family.contains("redmi") || os.contains("hyperos", true) ||
                os.contains("miui", true) -> hyperOsLog()
            else -> genericLog(image)
        }
    }

    private fun deviceLine(): String {
        val p = profile ?: return "通用演示设备"
        return "${p.title}（${p.os}${if (p.osVersion.isNotBlank() && p.osVersion != "*") " " + p.osVersion else ""}${if (p.soc.isNotBlank() && p.soc != "*") " · " + p.soc else ""}）"
    }

    private fun hyperOsLog(): List<String> = listOf(
        "[    0.000000] Linux version 6.6.30-android17-8 (demo@ort-ui) #1 SMP PREEMPT",
        "[    0.000000] Machine model: qcom,sm8950 (模拟)",
        "[    0.212100] virtio_blk virtio1: [vda] 4194304 512-byte logical blocks",
        "[    0.431000] EXT4-fs (vda): mounted filesystem with ordered data mode",
        "[    0.604719] Run /init as init process",
        "[    0.910000] init: init first stage started!",
        "[    0.980000] init: Loading SELinux policy",
        "[    1.102000] bootloader: 解锁状态 unlocked=yes（模拟，非真实读取）",
        "[    1.230000] HyperOS: init first stage · 澎湃 OS 启动",
        "[    1.510000] HyperOS: mount system / vendor / product",
        "[    1.820000] HyperOS: start miui-daemon / powerkeeper",
        "[    2.010000] servicemanager: Xiaomi service manager started",
        "[    2.240000] xiaomi: MiPush / 小米账号服务（模拟）",
        "[    2.510000] xiaomi: 小爱同学 / 相册 AI 服务（模拟）",
        "[    2.880000] mount: Magisk overlay 挂载 /system（模拟，非真实 root）",
        "[    3.050000] zygote: LSPosed hook 已加载（模拟）",
        "[    3.420000] ActivityManager: System ready",
        "[    3.900000] ort-ui: console link established",
        "",
        "== 模拟演示结束 ==",
        "真实运行需要设备上存在 libqemu-system-*.so；本页面仅验证控制台与状态机。"
    )

    private fun colorOsLog(): List<String> = listOf(
        "[    0.000000] Linux version 6.6.30-android17-8 (demo@ort-ui) #1 SMP PREEMPT",
        "[    0.000000] Machine model: qcom,sm8950 (模拟)",
        "[    0.198000] virtio_blk virtio1: [vda] 4194304 512-byte logical blocks",
        "[    0.402000] EXT4-fs (vda): mounted filesystem with ordered data mode",
        "[    0.604719] Run /init as init process",
        "[    0.880000] init: init first stage started!",
        "[    0.950000] init: Loading SELinux policy",
        "[    1.020000] bootloader: unlock state verified（模拟）",
        "[    1.180000] ColorOS: boot stage 1 · OPPO/OnePlus/realme 启动",
        "[    1.450000] ColorOS: mount /my_product /my_heytap /my_stock",
        "[    1.760000] heytap: HeyTap 云服务 / 应用市场（模拟）",
        "[    2.020000] oplus: OPPO 系统服务 / 电池健康（模拟）",
        "[    2.300000] oplus: Breeno 语音助手（模拟）",
        "[    2.610000] mount: Magisk overlay 挂载 /system（模拟，非真实 root）",
        "[    2.840000] zygote: LSPosed hook 已加载（模拟）",
        "[    3.200000] ActivityManager: System ready",
        "[    3.750000] ort-ui: console link established",
        "",
        "== 模拟演示结束 ==",
        "真实运行需要设备上存在 libqemu-system-*.so；本页面仅验证控制台与状态机。"
    )

    private fun openHarmonyLog(): List<String> = listOf(
        "[    0.000000] OpenHarmony kernel 6.6 (demo@ort-ui)",
        "[    0.000000] Machine model: rockchip,rk3568 (模拟)",
        "[    0.180000] virtio_blk virtio1: [vda] 4194304 512-byte logical blocks",
        "[    0.400000] mmc: OpenHarmony system image mounted",
        "[    0.520000] init: OpenHarmony init started",
        "[    0.760000] init: parse /system/etc/init.cfg",
        "[    1.020000] foundation: sa_profile 加载",
        "[    1.280000] hdf: device host started",
        "[    1.540000] graphic: display composer ready",
        "[    1.820000] hdc: USB 调试服务 started",
        "[    2.100000] arkui: window manager started",
        "[    2.460000] ability: ability manager ready",
        "[    2.900000] System ready",
        "[    3.400000] ort-ui: console link established",
        "",
        "== 模拟演示结束 ==",
        "OpenHarmony 标准系统镜像（.img/.bin）需要匹配的内核与设备树；本页面仅回放启动日志。"
    )

    private fun genericLog(image: SystemImage): List<String> = listOf(
        "[    0.000000] Linux version 6.6.30-android17-8 (demo@ort-ui)",
        "[    0.000000] Machine model: linux,dummy-virt",
        "[    0.412110] virtio_blk virtio1: [vda] 2097152 512-byte logical blocks",
        "[    0.518332] EXT4-fs (vda): mounted filesystem with ordered data mode",
        "[    0.604719] Run /init as init process",
        "[    1.002254] init: init first stage started!",
        "[    1.118840] init: Loading SELinux policy",
        "[    1.450213] init: Starting service 'ueventd'...",
        "[    1.712004] init: Starting service 'logd'...",
        "[    2.201810] servicemanager: servicemanager started",
        "[    2.884512] SurfaceFlinger: boot animation started",
        "[    3.512700] system_server: Entered the Android system server",
        "[    4.108911] ActivityManager: System ready",
        "[    4.660402] ort-ui: console link established",
        "",
        "== 模拟演示结束 ==",
        "把真实的 QEMU 二进制放到 nativeLibraryDir 后，同一套流程会启动真实镜像。"
    )
}
