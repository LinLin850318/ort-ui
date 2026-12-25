// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import com.ortui.OrtApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Wine 底座：让 Windows 的 exe 在 arm64 手机上跑起来的那套东西。
 *
 * 三段，缺一段都不动：
 * ```
 * exe（x86_64 PE） → Wine（amd64 用户空间） → Box64（x86_64 → arm64 重编译） → 本机 CPU
 * ```
 * 所以"装底座"实际做三件事：把**内置的 Box64** 拷进客机 `/usr/local/bin/box64`、
 * 在客机里用 `dpkg --add-architecture amd64` 把 amd64 的 wine 装上、跑一次 `wineboot` 验证。
 *
 * 诚实边界：这三段全是用户态翻译，能跑≠和真机一样快。2D 办公类（WPS、老版 AutoCAD）
 * 可以到"能干活"，三维建模那种会掉帧。界面上的状态与日志都按实际输出写，不美化。
 */
class WineStore(private val app: OrtApp) {

    private val _status = MutableStateFlow<Map<String, String>>(emptyMap())
    val status: StateFlow<Map<String, String>> = _status.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    private val sessions = HashMap<String, ShellSession>()

    fun stateOf(baseId: String): String = _status.value[baseId] ?: "未安装"

    private fun say(line: String) {
        _log.value = (_log.value + line).takeLast(300)
    }

    /**
     * 把内置 Box64 放进客机。文件名得改成 box64：`libbox64.so` 是我们为了让 Android 允许
     * 执行才那么叫的，客机里没必要留这个痕迹。
     */
    private fun stageBox64(base: File): Boolean {
        val src = app.engines.box64() ?: run {
            say("APK 里没有 box64 引擎，无法搭建 Wine 底座")
            return false
        }
        val dst = File(base, "usr/local/bin/box64")
        dst.parentFile?.mkdirs()
        val ok = runCatching {
            src.copyTo(dst, overwrite = true)
            dst.setExecutable(true, false)
            dst.length() > 4L * 1024 * 1024
        }.getOrDefault(false)
        say(if (ok) "box64 已放入客机（${dst.length() / 1024 / 1024} MB）" else "box64 拷贝失败")
        return ok
    }

    /** 装底座。返回会话，输出会持续进 [log]；结束时把状态写进 [status]。 */
    fun setup(baseId: String): ShellSession? {
        val busyNow = _busy.value
        if (busyNow != null) {
            say("已经在装另一套底座（$busyNow），等它完成")
            return null
        }
        val base = app.rootfs.dirOf(baseId)
        // 同 BoxRuntime：必须按 lstat/符号链接解析判，不能 exists()。
        if (!app.rootfs.hasRunnableShell(base)) {
            say("底座系统不可用：$baseId（没有能跑的 /bin/sh，先在「系统」页装好并自检通过）")
            return null
        }
        val exe = ProotRuntime.binary(app) ?: run {
            say("找不到 libproot.so")
            return null
        }
        if (!stageBox64(base)) return null

        _busy.value = baseId
        _status.value = _status.value + (baseId to "安装中")
        val session = ShellSession(
            root = base,
            exe = exe,
            shareDir = File(app.filesDir, "share").apply { mkdirs() }
        )
        session.onEnd = {
            sessions.remove(baseId)
            _busy.value = null
            val text = session.lines.value.joinToString("\n") { it.text }
            _status.value = _status.value + (baseId to when {
                text.contains("[yg-wine] == 底座就绪 ==") -> "可用"
                text.contains("这个系统没有 apt") -> "这套系统没有 apt（要 Debian/Ubuntu）"
                text.contains("跑不动") -> "装上了但起不来（缺 x86_64 库）"
                text.contains("还是没拿到 wine") -> "装不上（没取到 amd64 wine）"
                text.contains("缺 box64") -> "缺 box64 引擎"
                else -> "失败（看日志）"
            })
            say("底座流程结束：${_status.value[baseId]}")
        }
        session.start()
        sessions[baseId] = session
        // 输出镜像进日志：安装要几分钟，用户得看到它在动。
        app.applicationScopeRun {
            session.lines.collect { list ->
                list.takeLast(1).forEach { say(it.text) }
            }
        }
        session.send("/usr/local/bin/yg-wine setup; echo __YG_WINE_DONE__")
        say("开始装 Wine 底座（下载约 200–400 MB，慢是正常的）")
        return session
    }

    /**
     * 不看内存看磁盘：底座其实装在客机里（`/usr/local/share/yg-wine/status`），
     * 应用重启后这里读一眼就知道装没装过，不用再等一次 200 MB 的安装。
     */
    fun probe(baseId: String) {
        if (_status.value[baseId] == "安装中") return
        val base = app.rootfs.dirOf(baseId)
        if (!File(base, "bin/sh").exists()) return
        val f = File(base, "usr/local/share/yg-wine/status")
        val state = when {
            !f.isFile -> "未安装"
            f.readText().contains("ready") -> "可用"
            f.readText().contains("failed") -> "上次没装上"
            else -> "未安装"
        }
        _status.value = _status.value + (baseId to state)
    }

    fun attach(baseId: String): ShellSession? = sessions[baseId]

    fun stop(baseId: String) {
        sessions.remove(baseId)?.stop()
        _busy.value = null
    }
}
