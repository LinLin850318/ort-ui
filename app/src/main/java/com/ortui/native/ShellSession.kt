// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStreamWriter

/**
 * 一条常驻的客机 shell。
 *
 * 没有 pty 可用（Android 的 ProcessBuilder 不给终端），所以这里用"标记回显"的方式拿
 * 退出码和当前目录：每条命令后面自动串一段 `printf`，读输出时把标记切掉。对用户来说
 * 和终端没区别，而且不需要自己实现一个完整终端模拟器。
 */
class ShellSession(
    private val root: File,
    private val exe: File,
    private val shareDir: File? = null
) {

    data class Line(val text: String, val kind: Kind = Kind.OUT)

    enum class Kind { OUT, CMD, NOTE }

    private val _lines = MutableStateFlow<List<Line>>(emptyList())
    val lines = _lines.asStateFlow()

    private val _cwd = MutableStateFlow("/root")
    val cwd = _cwd.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()

    private val _exitCode = MutableStateFlow<Int?>(null)
    val exitCode = _exitCode.asStateFlow()

    private var process: Process? = null
    private var writer: OutputStreamWriter? = null
    private val buffer = StringBuilder()

    fun start() {
        if (_running.value) return
        val builder = ProcessBuilder(
            listOf(exe.absolutePath) + ProotRuntime.command(root, shareDir = shareDir) + listOf("/bin/sh")
        )
        builder.environment().putAll(ProotRuntime.environment())
        builder.redirectErrorStream(true)
        val proc = builder.start()
        process = proc
        writer = OutputStreamWriter(proc.outputStream, Charsets.UTF_8)
        _running.value = true
        _exitCode.value = null
        append(Line("PRoot · ${root.name} · 本机 arm64 直接执行，无指令翻译", Kind.NOTE))
        Thread {
            runCatching {
                proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    val chunk = CharArray(4096)
                    while (true) {
                        val n = reader.read(chunk)
                        if (n <= 0) break
                        consume(String(chunk, 0, n))
                    }
                }
            }
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            _running.value = false
            _exitCode.value = code
            append(Line("—— 客机会话已结束（退出码 $code）", Kind.NOTE))
        }.apply { isDaemon = true; start() }
        // 让提示符立刻显示当前目录，并顺手把常见环境准备好。
        send("cd /root 2>/dev/null; export PS1=''; true")
    }

    fun send(command: String) {
        val out = writer ?: return
        val text = command.trim()
        if (text.isEmpty()) return
        append(Line(text, Kind.CMD))
        runCatching {
            out.write(text + "; printf '\\n__YG__%s__%s\\n' \"\$?\" \"\$PWD\"\n")
            out.flush()
        }
    }

    fun interrupt() {
        runCatching { process?.destroy() }
        _running.value = false
    }

    fun stop() {
        runCatching { writer?.write("exit\n"); writer?.flush() }
        runCatching { process?.destroy() }
        process = null
        writer = null
        _running.value = false
    }

    fun clear() {
        _lines.value = emptyList()
    }

    private fun consume(text: String) {
        buffer.append(text)
        while (true) {
            val nl = buffer.indexOf("\n")
            if (nl < 0) break
            val raw = buffer.substring(0, nl)
            buffer.delete(0, nl + 1)
            handleLine(raw)
        }
    }

    private fun handleLine(raw: String) {
        val line = stripAnsi(raw)
        if (line.startsWith("__YG__")) {
            val parts = line.removePrefix("__YG__").split("__")
            parts.getOrNull(1)?.takeIf { it.startsWith("/") }?.let { path ->
                _cwd.value = path
            }
            return
        }
        if (line.isBlank()) return
        append(Line(line))
    }

    private fun append(line: Line) {
        // 只留最近 800 行：终端滚太长的历史在手机上没有意义，还占内存。
        _lines.value = (_lines.value + line).takeLast(800)
    }

    private fun stripAnsi(text: String): String =
        text.replace(Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]"), "")
            .replace(Regex("\u001B\\][^\u0007]*\u0007"), "")

    companion object {
        /** 自检：能不能真的跑起一条命令。 */
        suspend fun selfCheck(root: File, exe: File): Pair<Boolean, String> = withContext(Dispatchers.IO) {
            runCatching {
                val builder = ProcessBuilder(
                    listOf(exe.absolutePath) + ProotRuntime.command(root) +
                        listOf("/bin/sh", "-c", "uname -m; echo OK")
                )
                builder.environment().putAll(ProotRuntime.environment())
                builder.redirectErrorStream(true)
                val p = builder.start()
                val text = p.inputStream.bufferedReader().readText().trim()
                val done = p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)
                if (!done) {
                    p.destroyForcibly()
                    false to "shell 启动超时"
                } else if (text.contains("OK")) {
                    true to text.replace("\n", " · ")
                } else {
                    false to text.take(200).ifBlank { "没有输出（退出码 ${p.exitValue()}）" }
                }
            }.getOrElse { false to (it.message ?: it.javaClass.simpleName) }
        }
    }
}
