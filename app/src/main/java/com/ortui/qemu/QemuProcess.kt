package com.ortui.qemu

import android.content.Context
import java.io.IOException

/** Starts and tracks one QEMU process (never loads QEMU into the app process). */
class QemuProcess(private val context: Context) {

    interface Listener {
        fun onLine(line: String)
        fun onExit(code: Int)
    }

    class Handle(val port: Int, private val process: Process) {
        val running: Boolean get() = process.isAlive

        fun stop() {
            if (!process.isAlive) return
            process.destroy()
            if (process.isAlive) process.destroyForcibly()
        }
    }

    fun start(config: QemuConfig, listener: Listener): Handle {
        val exe = QemuLocator.binary(context, config.systemBinary)
            ?: throw QemuRuntimeException(
                "APK 缺少 ${config.systemBinary}（ABI ${QemuRuntime.primaryAbi}）"
            )
        if (!config.isX86 && config.kernel == null &&
            config.dataDir?.resolve("edk2-aarch64-code.fd")?.isFile != true
        ) {
            throw QemuRuntimeException(
                "ARM64 虚拟机缺少 UEFI 固件 edk2-aarch64-code.fd，可能是 APK 打包不完整"
            )
        }
        val libs = QemuLocator.libraries(context)
        QemuRuntime.requirePageSizeCompatible(context, libs)
        val command = listOf(exe.absolutePath) + config.args()
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        builder.environment()["LD_LIBRARY_PATH"] = libs.absolutePath
        val process = try {
            builder.start()
        } catch (e: IOException) {
            throw QemuRuntimeException("无法启动 QEMU：${e.message}", e)
        }
        Thread({
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach(listener::onLine)
                }
            } catch (_: IOException) {
                // Process ended; the exit code is reported below.
            }
            listener.onExit(runCatching { process.waitFor() }.getOrDefault(-1))
        }, "qemu-process").apply { isDaemon = true }.start()
        return Handle(config.vncPort, process)
    }
}
