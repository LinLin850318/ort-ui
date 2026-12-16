package com.ortui.engine

import android.content.Context
import com.ortui.data.DeviceCapabilities
import com.ortui.model.DeviceProfile
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage
import com.ortui.qemu.QemuConfig
import com.ortui.qemu.QemuProcess
import com.ortui.qemu.QemuRuntimeException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 控制台会话：跨页面保持运行，QEMU 不可用时自动降级到演示引擎。
 */
class ConsoleManager(private val caps: DeviceCapabilities, private val context: Context) {

    data class State(
        val title: String = "未选择镜像",
        val subtitle: String = "从系统库或设备页启动一个镜像",
        val running: Boolean = false,
        val simulated: Boolean = true,
        val command: String = "",
        val canRestart: Boolean = false,
        /** 非 0 时 QEMU 的本地 VNC 端口，界面据此接真实画面。 */
        val vncPort: Int = 0,
        val lines: List<String> = emptyList()
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val qemu: QemuEngine by lazy { QemuEngine(caps) }
    private val process by lazy { QemuProcess(context) }
    private var session: VmSession? = null
    private var lastImage: SystemImage? = null
    private var lastProfile: DeviceProfile? = null

    fun start(image: SystemImage, profile: DeviceProfile?) {
        stop()
        val qemuAvailable = qemu.isAvailable()
        val useQemu = qemuAvailable && image.bootable && image.kind != ImageKind.DEMO
        lastImage = image
        lastProfile = profile
        if (useQemu) {
            startQemu(image, profile)
            return
        }
        val engine: VmEngine = SimulatedEngine(profile)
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

    /**
     * 真启动：按镜像现场的 boot.img / 磁盘 / ISO 生成 QEMU 参数，起进程，
     * 把 VNC 端口交给界面。画面走本机 127.0.0.1，不经过任何转发。
     */
    private fun startQemu(image: SystemImage, profile: DeviceProfile?) {
        lastImage = image
        lastProfile = profile
        val cfg = runCatching { QemuConfig.fromImage(context, image) }
        if (cfg.isFailure) {
            val why = cfg.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } ?: "未知错误"
            _state.value = State(
                title = image.name,
                subtitle = "QEMU 配置失败",
                running = false,
                simulated = false,
                lines = listOf("[ort] 启动 QEMU 失败：$why")
            )
            return
        }
        val config = cfg.getOrThrow()
        val head = buildList {
            add("[ort] 启动 QEMU / ${config.systemBinary}")
            add("[ort] 机型 ${config.machine} · ${config.cpus} 核 · ${config.memoryMb} MB")
            config.kernel?.let { add("[ort] 内核 ${it.name}") }
            config.initrd?.let { add("[ort] ramdisk ${it.name}") }
            config.disk?.let { add("[ort] 磁盘 ${it.name}（${config.diskFormat}）") }
            add("[ort] 画面 127.0.0.1:${config.vncPort}")
            if (profile != null) add("[ort] 模拟机型 ${profile.title} · ${profile.os} ${profile.osVersion}")
        }
        _state.value = State(
            title = image.name,
            subtitle = "QEMU 运行中 · 等待客机出画面",
            running = true,
            simulated = false,
            command = (listOf(config.systemBinary) + config.args())
                .joinToString(" ") { if (it.contains(' ')) "\"$it\"" else it },
            canRestart = true,
            vncPort = config.vncPort,
            lines = head
        )
        val handle = try {
            process.start(config, object : QemuProcess.Listener {
                override fun onLine(line: String) = append(line)
                override fun onExit(code: Int) {
                    _state.update {
                        it.copy(running = false, subtitle = "已停止（退出码 $code）", vncPort = 0,
                            lines = (it.lines + "[ort] QEMU 退出，退出码 $code").takeLast(1500))
                    }
                }
            })
        } catch (e: QemuRuntimeException) {
            _state.update {
                it.copy(running = false, subtitle = "QEMU 起不来",
                    lines = (it.lines + "[ort] ${e.message}").takeLast(1500))
            }
            return
        } catch (e: Throwable) {
            _state.update {
                it.copy(running = false, subtitle = "QEMU 起不来",
                    lines = (it.lines + "[ort] ${e.message ?: e.javaClass.simpleName}").takeLast(1500))
            }
            return
        }
        session = object : VmSession {
            override val running: Boolean get() = handle.exitCode() == null
            override fun stop() = handle.stop()
        }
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
