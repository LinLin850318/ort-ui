// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context
import java.io.File
import java.io.IOException

/** Starts and tracks one QEMU process (never loads QEMU into the app process). */
class QemuProcess(private val context: Context) {

    interface Listener {
        fun onLine(line: String)
        fun onExit(code: Int)
    }

    class Handle(
        val port: Int,
        private val process: Process,
        private val recent: ArrayDeque<String>
    ) {
        val running: Boolean get() = process.isAlive

        /** QEMU 已经退出时给出退出码，还活着返回 null。 */
        fun exitCode(): Int? = if (process.isAlive) null else runCatching { process.exitValue() }.getOrNull()

        /** 最近若干行输出：VNC 端口没起来时，原因基本都在这几行里。 */
        fun tail(n: Int = 12): List<String> = synchronized(recent) { recent.takeLast(n) }

        fun stop() {
            if (!process.isAlive) return
            process.destroy()
            if (process.isAlive) process.destroyForcibly()
        }
    }

    /**
     * 等 QEMU 真正在 [port] 上监听。进程起来不等于端口起来：QEMU 可能在固件、
     * 磁盘或参数上直接报错退出，这时客户端只会一直 "连接 127.0.0.1:5900 失败"。
     */
    /**
     * 清掉上一次没退干净的 QEMU。
     *
     * QEMU 崩在启动阶段时进程可能留成僵尸/孤儿继续占着 5900，下一次启动就会
     * 换到 5901，而界面和上次的端口提示还停在 5900——表现就是「5900 一直连不上」。
     * 这里只杀本应用 UID 下的 qemu-system-*，不动别人的进程。
     */
    fun reapOrphans() {
        val uid = android.os.Process.myUid()
        runCatching {
            File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == android.os.Process.myPid()) return@forEach
                val cmdline = runCatching {
                    File(dir, "cmdline").readBytes().toString(Charsets.UTF_8)
                }.getOrNull() ?: return@forEach
                if (!cmdline.contains("qemu-system")) return@forEach
                val owner: Int? = runCatching {
                    val line = File(dir, "status").readLines()
                        .firstOrNull { it.startsWith("Uid:") } ?: return@runCatching null
                    line.removePrefix("Uid:").trim().split("\t", " ").firstOrNull()?.toIntOrNull()
                }.getOrNull()
                if (owner != null && owner != uid) return@forEach
                android.os.Process.killProcess(pid)
            }
            Thread.sleep(150)
        }
    }

    fun awaitPort(handle: Handle, timeoutMs: Long = 12_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!handle.running) return false
            val ok = runCatching {
                java.net.Socket().use { s ->
                    s.connect(java.net.InetSocketAddress("127.0.0.1", handle.port), 300)
                }
                true
            }.getOrDefault(false)
            if (ok) return true
            Thread.sleep(120)
        }
        return false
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
        val recent = ArrayDeque<String>(64)
        Thread({
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(recent) {
                            if (recent.size >= 64) recent.removeFirst()
                            recent.addLast(line)
                        }
                        listener.onLine(line)
                    }
                }
            } catch (_: IOException) {
                // Process ended; the exit code is reported below.
            }
            listener.onExit(runCatching { process.waitFor() }.getOrDefault(-1))
        }, "qemu-process").apply { isDaemon = true }.start()
        return Handle(config.vncPort, process, recent)
    }
}
