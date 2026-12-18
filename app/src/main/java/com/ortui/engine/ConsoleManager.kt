// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.engine

import com.ortui.data.DeviceCapabilities
import com.ortui.model.DeviceProfile
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 控制台会话：跨页面保持运行，QEMU 不可用时自动降级到演示引擎。
 */
class ConsoleManager(private val caps: DeviceCapabilities) {

    data class State(
        val title: String = "未选择镜像",
        val subtitle: String = "从系统库或设备页启动一个镜像",
        val running: Boolean = false,
        val simulated: Boolean = true,
        val command: String = "",
        val canRestart: Boolean = false,
        val lines: List<String> = emptyList()
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val qemu: QemuEngine by lazy { QemuEngine(caps) }
    private var session: VmSession? = null
    private var lastImage: SystemImage? = null
    private var lastProfile: DeviceProfile? = null

    fun start(image: SystemImage, profile: DeviceProfile?) {
        stop()
        val qemuAvailable = qemu.isAvailable()
        val useQemu = qemuAvailable && image.bootable && image.kind != ImageKind.DEMO
        lastImage = image
        lastProfile = profile
        val engine: VmEngine = if (useQemu) qemu else SimulatedEngine(profile)
        val simulated = engine is SimulatedEngine
        val command = runCatching { engine.command(image) }.getOrDefault("")
        val header = buildList {
            add("[ort] 启动 ${engine.name}")
            if (!qemuAvailable) add("[ort] 未找到 libqemu-system-*.so，自动降级为演示引擎（模拟输出），不会崩溃。")
            if (profile != null) add("[ort] 模拟机型 ${profile.title} · ${profile.os} ${profile.osVersion}")
            add("[ort] 镜像 ${image.name} · ${image.kind.label} · ${image.bootDisk.ifBlank { "无主引导文件" }}")
            if (simulated) add("[ort] 以下为模拟输出，不执行真实系统镜像。")
        }
        _state.value = State(
            title = image.name,
            subtitle = if (simulated) "模拟运行 · ${profile?.title ?: "通用演示"}" else "QEMU 运行中",
            running = true,
            simulated = simulated,
            command = command,
            canRestart = true,
            lines = header
        )
        session = engine.launch(
            image,
            onLine = { line -> _state.update { it.copy(lines = (it.lines + line).takeLast(1500)) } },
            onExit = { code ->
                _state.update {
                    it.copy(running = false, subtitle = "已停止（退出码 $code）",
                        lines = (it.lines + "[ort] 进程结束，退出码 $code").takeLast(1500))
                }
            }
        )
    }

    fun restart() {
        val image = lastImage ?: return
        start(image, lastProfile)
    }

    fun stop() {
        session?.stop()
        session = null
        _state.update { it.copy(running = false, subtitle = "已停止") }
    }

    fun append(line: String) {
        _state.update { it.copy(lines = (it.lines + line).takeLast(1500)) }
    }

    fun showManualResult(text: String) {
        _state.update {
            it.copy(lines = (it.lines + "[ort] 手动验证：$text").takeLast(1500))
        }
    }
}
