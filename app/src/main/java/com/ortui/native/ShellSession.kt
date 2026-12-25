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
 *
 * 三条硬性约定：
 * 1. 命令只在 [ready] 之后才写进管道——shell 还没起来就灌命令，前几行会被丢掉；
 * 2. 一条命令里的换行会被包成 `{ ... }` 块，保证多行脚本也是一个整体；
 * 3. 退出码一定回显，非零时单独标一行，不用人去猜。
 */
class ShellSession(
    private val root: File,
    private val exe: File,
    private val shareDir: File? = null,
    /** x86_64 客机用的指令转换引擎；null 表示原生 arm64。 */
    private val engine: File? = null,
    /** 额外绑定：容器引擎用它把每个应用自己的 /opt、/usr/local、/root、/tmp 挂进去。 */
    private val extraBinds: List<String> = emptyList()
) {

    data class Line(val text: String, val kind: Kind = Kind.OUT)

    enum class Kind { OUT, CMD, NOTE, ERR }

    private val _lines = MutableStateFlow<List<Line>>(emptyList())
    val lines = _lines.asStateFlow()

    private val _cwd = MutableStateFlow("/root")
    val cwd = _cwd.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()

    /** shell 是否已经能接收命令（收到过一次就绪标记）。 */
    private val _ready = MutableStateFlow(false)
    val ready = _ready.asStateFlow()

    private val _lastExit = MutableStateFlow<Int?>(null)
    val lastExit = _lastExit.asStateFlow()

    private val _exitCode = MutableStateFlow<Int?>(null)
    val exitCode = _exitCode.asStateFlow()

    /** 会话结束（无论是谁杀的）都会回调一次，用来收掉前台服务。 */
    var onEnd: (() -> Unit)? = null

    private var process: Process? = null
    private var writer: OutputStreamWriter? = null
    private val buffer = StringBuilder()
    private val queued = ArrayDeque<String>()

    fun start() {
        if (_running.value) return
        val builder = ProcessBuilder(
            listOf(exe.absolutePath) + ProotRuntime.command(root, extraBinds = extraBinds, shareDir = shareDir, engine = engine) +
                listOf("/bin/sh")
        )
        builder.environment().putAll(ProotRuntime.environment(engine = engine))
        builder.redirectErrorStream(true)
        val proc = builder.start()
        process = proc
        writer = OutputStreamWriter(proc.outputStream, Charsets.UTF_8)
        _running.value = true
        _ready.value = false
        _exitCode.value = null
        append(
            Line(
                when {
                    engine == null -> "PRoot · ${root.name} · 本机 arm64 直接执行，无指令翻译"
                    EngineStore.isBox64(engine) ->
                        "PRoot · ${root.name} · 客机是 x86_64，Box64 动态重编译成 arm64（热代码按块翻译并缓存）"
                    else -> "PRoot · ${root.name} · 客机是 x86_64，经 ${engine.name} 逐条翻译（较慢，可作为兼容兜底）"
                },
                Kind.NOTE
            )
        )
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
            _ready.value = false
            queued.clear()
            _exitCode.value = code
            append(Line("—— 客机会话已结束（退出码 $code）", Kind.NOTE))
            onEnd?.invoke()
        }.apply { isDaemon = true; start() }
        // 就绪握手 + 首屏环境：提示符清空，目录归位，别名可用。
        writeRaw(
            "export PS1=''; export PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin; " +
                "cd /root 2>/dev/null; printf '\\n__YG_READY__\\n'\n"
        )
    }

    /** 重启同一条会话（rootfs 不变，进程重建）。 */
    fun restart() {
        stop()
        start()
    }

    fun send(command: String) {
        val text = command.trim()
        if (text.isEmpty()) return
        if (!_running.value) {
            append(Line("会话没在跑，先启动。", Kind.NOTE))
            return
        }
        append(Line(text, Kind.CMD))
        if (!_ready.value) queued.addLast(text)
        // 多行命令包成一个块：中间的换行不能各自成句，否则 set -e 之类的语义会变。
        val body = if (text.contains('\n')) "{\n$text\n}" else text
        writeRaw(body + "\nprintf '\\n__YG__%s__%s__\\n' \"\$?\" \"\$PWD\"\n")
    }

    /** 直接把字节写进客机进程的 stdin（交互程序的输入用）。 */
    fun writeRaw(text: String) {
        val out = writer ?: return
        runCatching {
            out.write(text)
            out.flush()
        }
    }

    /** 向客机里正在跑的前台命令发 SIGINT：没有 pty，只能按名字找进程。 */
    fun interrupt() {
        val cmd = _lines.value.lastOrNull { it.kind == Kind.CMD }?.text?.trim().orEmpty()
        val name = cmd.substringBefore(' ').substringAfterLast('/')
        if (name.isNotBlank() && name.length > 1) {
            writeRaw("pkill -INT -f '$name' 2>/dev/null; true\n")
            append(Line("已向 $name 发 SIGINT", Kind.NOTE))
        } else {
            append(Line("没有可中断的前台命令", Kind.NOTE))
        }
    }

    fun stop() {
        runCatching { writer?.write("exit\n"); writer?.flush() }
        // 给 shell 200ms 自己收尾，然后强制结束，最后清掉可能残留的客机进程。
        val proc = process
        runCatching {
            if (proc != null && !proc.waitFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                proc.destroy()
            }
        }
        runCatching { proc?.destroyForcibly() }
        ProotRuntime.killStrays(root)
        process = null
        writer = null
        _running.value = false
        _ready.value = false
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
        val line = stripAnsi(raw).trimEnd()
        if (line.trim() == "__YG_READY__") {
            _ready.value = true
            queued.forEach { pending ->
                val body = if (pending.contains('\n')) "{\n$pending\n}" else pending
                writeRaw(body + "\nprintf '\\n__YG__%s__%s__\\n' \"\$?\" \"\$PWD\"\n")
            }
            queued.clear()
            return
        }
        if (line.startsWith("__YG__")) {
            val parts = line.removePrefix("__YG__").trim('_').split("__")
            val code = parts.getOrNull(0)?.toIntOrNull()
            _lastExit.value = code
            parts.getOrNull(1)?.takeIf { it.startsWith("/") }?.let { _cwd.value = it }
            if (code != null && code != 0) append(Line("退出码 $code", Kind.NOTE))
            return
        }
        if (line.isBlank()) return
        append(Line(line))
    }

    private fun append(line: Line) {
        // 只留最近 1500 行：终端滚太长的历史在手机上没有意义，还占内存。
        _lines.value = (_lines.value + line).takeLast(1500)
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
