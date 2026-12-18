// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.json.JSONObject
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/**
 * QMP 客户端：QEMU 的控制通道，走文件系统 unix socket。
 *
 * 为什么用它：暂停 / 继续 / 存快照 不是 VNC 能做到的，只有 QMP 能。协议很窄，一个 socket
 * 加一行 JSON 就够，不必引 QEMU 的库。
 *
 * 一条硬规矩：`savevm` 只对 qcow2 有效。raw 盘会返回 `Error: ...`，这里把 QEMU 的原话交给
 * 界面，不吞成"已保存"。
 */
class QmpClient(private val path: String) : Closeable {

    private var socket: LocalSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val buffer = StringBuilder()
    private var negotiated = false

    var greeting: String = ""
        private set

    fun connect(timeoutMs: Int = 3000): Boolean {
        val s = LocalSocket()
        val ok = runCatching {
            s.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
        }.isSuccess
        if (!ok) {
            runCatching { s.close() }
            return false
        }
        s.soTimeout = timeoutMs
        socket = s
        input = s.inputStream
        output = s.outputStream
        greeting = readLine().orEmpty()
        return greeting.contains("QMP")
    }

    /** 普通命令，返回 `return` 对象。QEMU 报错时抛 [QmpException]，消息原样来自 QEMU。 */
    @Synchronized
    fun command(execute: String, arguments: JSONObject? = null): JSONObject {
        val payload = JSONObject().put("execute", execute)
        if (arguments != null) payload.put("arguments", arguments)
        return dispatch(payload)
    }

    /** human-monitor-command 的字符串结果；失败时 QEMU 返回以 `Error:` 开头的文本。 */
    @Synchronized
    fun human(line: String): String {
        val result = dispatch(
            JSONObject()
                .put("execute", "human-monitor-command")
                .put("arguments", JSONObject().put("command-line", line))
        )
        return result.optString("return")
    }

    fun isConnected(): Boolean = runCatching { socket?.isConnected == true }.getOrDefault(false) && negotiated

    fun status(): String = runCatching { command("query-status").optString("status") }
        .getOrDefault("unknown")

    fun pause(): Boolean = runCatching { command("stop") }.isSuccess

    fun resume(): Boolean = runCatching { command("cont") }.isSuccess

    /** 存快照。成功返回 "ok"，失败返回 QEMU 的原话。 */
    fun saveSnapshot(name: String): Result<String> = runCatching {
        val reply = human("savevm $name")
        if (reply.startsWith("Error", true)) error(reply)
        "ok"
    }

    fun loadSnapshot(name: String): Result<String> = runCatching {
        val reply = human("loadvm $name")
        if (reply.startsWith("Error", true)) error(reply)
        "ok"
    }

    /**
     * 把当前显示内容抓成 PPM 文件（与 VNC 完全无关的一条独立取帧路）。
     *
     * 用 HMP 的 `screendump` 而不是 QMP 的 screendump，是因为 HMP 在所有 QEMU 版本
     * 上都接受纯文件路径，不需要 `{"format":"ppm"}` 这类版本相关参数。
     */
    @Synchronized
    fun screendump(path: String): Result<String> = runCatching {
        val reply = human("screendump \"$path\"")
        if (reply.startsWith("Error", true)) error(reply)
        "ok"
    }

    fun listsnapshots(): String = runCatching { human("info snapshots") }.getOrDefault("")

    fun blockDevices(): List<String> = runCatching {
        val arr = command("query-block").optJSONArray("device") ?: return emptyList()
        List(arr.length()) { i -> arr.optJSONObject(i)?.optString("device").orEmpty() }
    }.getOrDefault(emptyList())

    private fun dispatch(payload: JSONObject): JSONObject {
        ensureCapabilities()
        writeLine(payload.toString())
        while (true) {
            val line = readLine() ?: throw QmpException("控制通道断开")
            if (line.isBlank()) continue
            val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
            if (obj.has("event")) continue
            if (obj.has("error")) {
                val desc = obj.optJSONObject("error")?.optString("desc").orEmpty()
                throw QmpException(desc.ifBlank { "QEMU 拒绝了这条命令" })
            }
            val ret = obj.opt("return")
            return if (ret is JSONObject) ret else JSONObject().put("return", ret ?: "")
        }
    }

    private fun ensureCapabilities() {
        if (negotiated) return
        negotiated = true
        writeLine("""{"execute":"qmp_capabilities"}""")
        readLine()
    }

    private fun writeLine(line: String) {
        val out = output ?: throw QmpException("控制通道未连接")
        out.write((line + "\n").toByteArray())
        out.flush()
    }

    private fun readLine(): String? {
        val stream = input ?: return null
        while (true) {
            val nl = buffer.indexOf("\n")
            if (nl >= 0) {
                val line = buffer.substring(0, nl)
                buffer.delete(0, nl + 1)
                return line.trim()
            }
            val next = stream.read()
            if (next < 0) {
                if (buffer.isEmpty()) return null
                return buffer.toString().also { buffer.clear() }
            }
            buffer.append(next.toChar())
        }
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    class QmpException(message: String) : Exception(message)
}