package com.ortui.engine

import com.ortui.model.SystemImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 演示引擎：不执行任何系统镜像，只按真实的启动顺序回放一份内核 / init 日志，
 * 用来验证控制台、状态机与停止流程。日志里明确标注这是模拟输出。
 */
class SimulatedEngine : VmEngine {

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
            onLine("[ort] 模拟运行：本次不执行真实镜像，仅回放启动日志。")
            for (line in lines) {
                if (!isActiveJob()) break
                onLine(line)
                delay(140)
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

    private fun isActiveJob(): Boolean = true

    private fun bootLog(image: SystemImage): List<String> = listOf(
        "QEMU emulator version 9.1.0 (demo replay)",
        "machine: virt, cpu: max, smp: 4, memory: 2048 MiB",
        "disk: ${image.bootDisk} (${image.arch})",
        "[    0.000000] Booting Linux on physical CPU 0x0000000000 [0x410fd034]",
        "[    0.000000] Linux version 6.6.30-android15-8 (demo@ort-ui)",
        "[    0.000000] Machine model: linux,dummy-virt",
        "[    0.000000] Memory: 2048MB available",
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
        "== 演示结束 ==",
        "把真实的 QEMU 二进制放到 nativeLibraryDir 后，同一套流程会启动真实镜像。"
    )
}
