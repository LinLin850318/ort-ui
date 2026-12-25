// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import com.ortui.OrtApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * 容器运行时：一个容器 = 一条常驻 PRoot 会话 + 一套自己的挂载 + 一个自己的显示号。
 *
 * 和"桌面"页的区别只在挂载：桌面用的是整套 rootfs；容器把 `/opt`、`/usr/local`、`/root`、`/tmp`
 * 换成这个容器自己的目录，所以两个容器同时开也不会抢同一个 X 显示、同一个 `/root/.config`。
 * 系统文件（`/usr`、`/lib`、`/etc`）仍然是共享只读的那一份——这也是一台真机上同时开 WPS 和
 * GIMP 的样子：程序各是各的，运行库就那么一套。
 */
class BoxRuntime(private val app: OrtApp) {

    private val sessions = HashMap<String, ShellSession>()
    private val _running = MutableStateFlow<Set<String>>(emptySet())
    val running: StateFlow<Set<String>> = _running.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    fun isRunning(id: String) = sessions.containsKey(id)

    fun clearLog() { _log.value = emptyList() }

    private fun say(line: String) {
        _log.value = (_log.value + line).takeLast(200)
    }

    /** 容器的挂载表：私有目录 + 客机音频套接字（声音还是共用一条输出）。 */
    private fun bindsFor(box: BoxStore.Box): List<String> {
        val dir = app.boxes.dirOf(box.id)
        val base = app.rootfs.dirOf(box.baseId)
        // 注意不要把 /usr/local 也换成私有目录：yg、yg-desktop、yg-box 就装在那儿，
        // 换掉等于把容器自己的工具箱藏了。应用本体放 /opt，prefix 安装的也放 /opt。
        val list = mutableListOf(
            "${dir.absolutePath}/opt:/opt",
            "${dir.absolutePath}/home:/root",
            "${dir.absolutePath}/tmp:/tmp",
            // Wine 前缀固定在容器里，显得像 C 盘；没有这个目录也无害。
            "${dir.absolutePath}/wine:/opt/wine-prefix"
        )
        // 手机上的共享目录：容器里能直接读到用户放进去的文件（导出、拷 exe 都走这里）。
        val share = File(app.filesDir, "share").apply { mkdirs() }
        list += "${share.absolutePath}:/mnt/yg-share"
        File(base, "tmp/yg-pulse.sock").takeIf { it.exists() }?.let {
            list += "${it.absolutePath}:/tmp/yg-pulse.sock"
        }
        return list
    }

    // ---- 端口与显示号的真实避让 ----
    // 只按索引避开"别的容器登记过的号"是不够的：容器是异步起的，Xvnc 起来要几百毫秒，
    // 上一台还没退干净时端口仍旧被占。这里直接去连一下，连得上就当它被占，换下一个号。

    private fun portBusy(port: Int): Boolean = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 200) }
        true
    }.getOrDefault(false)

    /** 给容器找一组真能用的（显示号, 端口）；冲突就顺延，并把新号码写回索引。 */
    private fun ensureFree(box: BoxStore.Box, base: File): BoxStore.Box {
        // 正在跑的容器登记过的端口也算占用——它可能刚起、还没来得及 listen。
        val runningPorts = sessions.keys.mapNotNull { id ->
            app.boxes.boxes.value.firstOrNull { it.id == id }?.rfbPort
        }.toSet()
        var port = box.rfbPort
        var n = 0
        while (n < 64 && (runningPorts.contains(port) || portBusy(port))) {
            port++
            n++
        }
        if (port == box.rfbPort) return box
        val moved = box.copy(rfbPort = port, display = 21 + (port - 6000))
        app.boxes.update(moved)
        say("端口 ${box.rfbPort} 被占，${box.name} 改到 :${moved.display} · ${moved.rfbPort}")
        return moved
    }

    /**
     * 起容器。`install = true` 表示这次是"装应用"，否则是"跑应用"。
     * 两条都走同一条会话——装完直接把程序拉起来，用户不用点第二次。
     */
    fun start(boxIn: BoxStore.Box, install: Boolean = false): ShellSession? {
        if (sessions.containsKey(boxIn.id)) return sessions[boxIn.id]
        val baseDir = app.rootfs.dirOf(boxIn.baseId)
        val box = ensureFree(boxIn, baseDir)
        val base = baseDir
        // 注意：不能用 File.exists() —— Alpine 的 /bin/sh 是指向 /bin/busybox 的绝对符号
        // 链接，在宿主上解析会跑到 Android 自己的 /bin 去，永远判 false（"底座系统不存在"）。
        if (!app.rootfs.hasRunnableShell(base)) {
            say("底座系统不可用：${box.baseId}（${base.name} 里没有能跑的 /bin/sh），先到「系统」页自检并修复/重装")
            return null
        }
        val exe = ProotRuntime.binary(app) ?: run {
            say("找不到 libproot.so")
            return null
        }
        val needed = app.engineNeededFor(base)
        val engine = needed?.let { arch -> app.engineFor(base, arch) }
        if (needed != null && engine == null) {
            say("这套底座的指令集是 $needed，但转换引擎没装")
            return null
        }
        val session = ShellSession(
            root = base,
            exe = exe,
            shareDir = File(app.filesDir, "share").apply { mkdirs() },
            engine = engine,
            extraBinds = bindsFor(box)
        )
        session.onEnd = {
            sessions.remove(box.id)
            _running.value = sessions.keys.toSet()
            // 一张卡片都没剩下、桌面也没在跑，才把前台服务收掉。
            if (sessions.isEmpty() && app.session.value?.running?.value != true) {
                runCatching { GuestSessionService.stop(app) }
            }
        }
        session.start()
        sessions[box.id] = session
        _running.value = sessions.keys.toSet()

        val dir = app.boxes.dirOf(box.id)
        if (install) {
            // 安装脚本放在 /opt 里（就是容器自己的 opt 目录），客机里看得见。
            val script = File(dir, "opt/install.sh")
            script.parentFile?.mkdirs()
            script.writeText(installScript(box))
            session.send(
                "export YG_BOX=${box.id} YG_BOX_WINE=/opt/wine-prefix YG_BOX_DISPLAY=${box.display} " +
                    "YG_BOX_PORT=${box.rfbPort}; sh /opt/install.sh; echo __YG_BOX_INSTALL_DONE__"
            )
        } else {
            session.send(
                "export YG_BOX=${box.id} YG_BOX_WINE=/opt/wine-prefix; " +
                    "/usr/local/bin/yg-box run ${box.display} ${box.rfbPort} ${shellQuote(box.command)}"
            )
        }
        // 容器同样要保活：屏幕一黑就冻住，等于白装。
        runCatching { GuestSessionService.start(app, "容器：${box.name}") }
        say("容器 ${box.name} 已启动（显示 :${box.display} · 端口 ${box.rfbPort}）")
        return session
    }

    /** 安装脚本 = 通用前奏（源、依赖）+ 模板自己的 install。 */
    private fun installScript(box: BoxStore.Box): String {
        val tpl = BoxStore.TEMPLATES.firstOrNull { it.id == box.template }
        val body = tpl?.install ?: "echo 空容器：你自己在终端里装东西"
        return """
            |#!/bin/sh
            |export PATH=/usr/local/bin:${'$'}PATH
            |# pkg_try：按包管理器挨个试包名，试到就停（各发行版叫法不一样）。
            |pkg_try() {
            |  for p in "${'$'}@"; do
            |    if command -v apk >/dev/null 2>&1; then apk add -q --no-cache "${'$'}p" >/dev/null 2>&1 && { echo "装好：${'$'}p"; return 0; }
            |    elif command -v apt-get >/dev/null 2>&1; then DEBIAN_FRONTEND=noninteractive apt-get -o APT::Sandbox::User=root install -y --no-install-recommends "${'$'}p" >/dev/null 2>&1 && { echo "装好：${'$'}p"; return 0; }
            |    elif command -v pacman >/dev/null 2>&1; then pacman -S --noconfirm --needed "${'$'}p" >/dev/null 2>&1 && { echo "装好：${'$'}p"; return 0; }
            |    elif command -v dnf >/dev/null 2>&1; then dnf install -y "${'$'}p" >/dev/null 2>&1 && { echo "装好：${'$'}p"; return 0; }
            |    elif command -v zypper >/dev/null 2>&1; then zypper --non-interactive install -y "${'$'}p" >/dev/null 2>&1 && { echo "装好：${'$'}p"; return 0; }
            |    fi
            |    echo "这个源里没有：${'$'}p"
            |  done
            |  return 1
            |}
            |echo "== 安装 ${box.name} =="
            |${box.extra.ifBlank { ":" }}
            |$body
            |""".trimMargin()
    }

    fun stop(box: BoxStore.Box) {
        val s = sessions.remove(box.id) ?: return
        runCatching { s.send("/usr/local/bin/yg-box stop ${box.display} ${box.rfbPort}") }
        runCatching { s.stop() }
        _running.value = sessions.keys.toSet()
        say("容器 ${box.name} 已停止")
    }

    fun stopAll() {
        sessions.keys.toList().forEach { id ->
            app.boxes.boxes.value.firstOrNull { it.id == id }?.let { stop(it) }
        }
    }

    fun sessionOf(id: String): ShellSession? = sessions[id]

    /**
     * 克隆一个容器：opt / home / wine 三份拷过去，端口显示号重新分配。
     * 用途很直接——同一套软件要开两份（两个文档、两个工程）时，不必再装一遍。
     */
    fun clone(src: BoxStore.Box, newName: String): BoxStore.Box? {
        if (isRunning(src.id)) {
            say("先停掉 ${src.name} 再克隆：运行中的目录拷出来是脏的")
            return null
        }
        val created = app.boxes.create(newName, src.kind, src.baseId, null)
        val updated = created.copy(
            template = src.template,
            command = src.command,
            stage = src.stage
        )
        app.boxes.update(updated)
        val from = app.boxes.dirOf(src.id)
        val to = app.boxes.dirOf(updated.id)
        var bytes = 0L
        listOf("opt", "home", "wine").forEach { sub ->
            bytes += copyTree(File(from, sub), File(to, sub))
        }
        say("已克隆 ${src.name} → ${newName}（${bytes / 1024 / 1024} MB，:${updated.display}）")
        return updated
    }

    private fun copyTree(from: File, to: File): Long {
        if (!from.exists()) return 0L
        if (from.isFile) {
            return runCatching {
                to.parentFile?.mkdirs()
                from.copyTo(to, overwrite = true)
                to.length()
            }.getOrDefault(0L)
        }
        to.mkdirs()
        var sum = 0L
        from.listFiles()?.forEach { child ->
            sum += copyTree(child, File(to, child.name))
        }
        return sum
    }

    /** 容器里这个程序在不在：给界面判断"装好了没"用，不猜。 */
    fun hasApp(box: BoxStore.Box): Boolean {
        val dir = app.boxes.dirOf(box.id)
        val exe = box.command.trim().substringBefore(' ').substringAfterLast('/')
        if (exe.isEmpty()) return false
        return File(dir, "opt/$exe").exists() ||
            File(dir, "usrlocal/bin/$exe").exists() ||
            (box.kind == BoxStore.Kind.WINDOWS && File(dir, "wine/drive_c").exists())
    }

    private fun shellQuote(text: String): String =
        "'" + text.replace("'", "'\\''") + "'"
}
