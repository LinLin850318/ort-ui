// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import com.ortui.host.HostBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 全链路体检。
 *
 * 不做"应该没问题"的判断：一条脚本进客机里跑，把每一环的真值打回来，再在应用里翻译成
 * 通过/警告/失败，并给出下一步该做什么。这样用户看到的不是"黑屏"，而是
 * "x11vnc 没装：apk 源不通"。
 */
object GuestDiagnostics {

    enum class Level { PASS, WARN, FAIL, SKIP }

    data class Check(
        val id: String,
        val label: String,
        val level: Level,
        val detail: String,
        val fix: String? = null
    )

    data class Report(val checks: List<Check>, val raw: String) {
        val failed: Int get() = checks.count { it.level == Level.FAIL }
        val warned: Int get() = checks.count { it.level == Level.WARN }
        val ok: Boolean get() = failed == 0
        val headline: String get() = when {
            failed > 0 -> "$failed 项失败"
            warned > 0 -> "$warned 项要注意"
            else -> "全链路正常"
        }
    }

    /** 客机里跑的一条体检脚本：只读，不改任何东西。`§` 在这里等价于 shell 的 `$`。 */
    private val probeRaw = """
        p() { printf '%s=%s\n' "§1" "§2"; }
        p ARCH "§(uname -m 2>/dev/null)"
        p KERNEL "§(uname -r 2>/dev/null)"
        p SH "§(test -x /bin/sh && echo ok || echo no)"
        p SHELLLIB "§(test -x /ygsh/busybox && echo ok || echo no)"
        p APK "§(apk --version 2>/dev/null | head -1)"
        p PKG "§(if command -v apk >/dev/null 2>&1; then echo apk; elif command -v apt-get >/dev/null 2>&1; then echo apt; elif command -v pacman >/dev/null 2>&1; then echo pacman; elif command -v dnf >/dev/null 2>&1 || command -v yum >/dev/null 2>&1; then echo rpm; else echo none; fi)"
        p DNS "§(grep -m1 '^nameserver' /etc/resolv.conf 2>/dev/null)"
        p REPO "§(grep -m1 -v '^#' /etc/apk/repositories 2>/dev/null; grep -m1 '^deb ' /etc/apt/sources.list 2>/dev/null; grep -m1 -h '^deb ' /etc/apt/sources.list.d/*.list 2>/dev/null; grep -m1 '^URIs' /etc/apt/sources.list.d/ubuntu.sources 2>/dev/null; grep -m1 '^Server' /etc/pacman.d/mirrorlist 2>/dev/null; grep -m1 -h '^baseurl' /etc/yum.repos.d/*.repo 2>/dev/null)"
        p DISTRO "§(sed -n 's/^PRETTY_NAME=//p' /etc/os-release 2>/dev/null | tr -d '\"')"
        p YG "§(test -x /usr/local/bin/yg && echo ok || echo no)"
        p DESKTOP "§(test -f /etc/yg-desktop.conf && echo ok || echo no)"
        p XVFB "§(command -v Xvfb 2>/dev/null || echo none)"
        p X11VNC "§(command -v x11vnc 2>/dev/null || echo none)"
        p WM "§(command -v icewm-session 2>/dev/null || command -v icewm 2>/dev/null || command -v startfluxbox 2>/dev/null || command -v jwm 2>/dev/null || echo none)"
        p CURL "§(command -v curl 2>/dev/null || echo none)"
        p SPACE "§(df -h / 2>/dev/null | tail -1 | awk '{print §4}')"
        p WRITE "§( (echo x > /tmp/.yg-w 2>/dev/null && rm -f /tmp/.yg-w && echo ok) || echo no)"
        p BRIDGE "§(command -v curl >/dev/null 2>&1 && curl -fsS -m 2 "__URL__" 2>/dev/null || echo none)"
    """.trimIndent()

    private val probe: String get() = probeRaw.replace('§', '$')

    suspend fun run(
        context: Context,
        entry: RootfsStore.Entry?,
        bridge: HostBridge
    ): Report = withContext(Dispatchers.IO) {
        val checks = mutableListOf<Check>()
        val exe = ProotRuntime.binary(context)
        checks += if (exe == null) {
            Check("proot", "PRoot 二进制", Level.FAIL, "安装包里找不到 libproot.so", "重装 APK")
        } else {
            // 有执行位 ≠ 能跑。`--version` 一个字都打不出来，说明这个二进制在这台机器上
            // 根本 exec 不了（页大小/ABI/SELinux 都会这样），后面每条命令都会"静默无输出"。
            val ver = runCatching { ProotRuntime.version(context) }.getOrDefault("")
            // 0.0.7 的 version() 会带上 `｜exit=N`；只有真的 exit=0 且打出了版本号才算能跑。
            val runnable = !ver.startsWith("无输出") && !ver.startsWith("跑不起来") &&
                (ver.contains("exit=0") || ver.contains("help:"))
            Check(
                "proot", "PRoot 二进制",
                if (runnable) Level.PASS else Level.FAIL,
                if (runnable) "$ver · ${exe.length() / 1024} KB"
                else "有执行位但跑不出结果：$ver · ${exe.length() / 1024} KB",
                if (runnable) null else "卸载重装 APK；仍失败说明设备内核/安全策略拦了 ptrace，换一套内核再试"
            )
        }
        // 运行环境：ABI、页大小、exec 通路。这三样决定了"为什么同一个 APK 在别的机器上能跑"。
        val env = runCatching { ProotRuntime.diagnose(context) }.getOrDefault(emptyList())
        if (env.isNotEmpty()) {
            val head = env.take(3).joinToString(" · ")
            val shLine = env.firstOrNull { it.startsWith("/system/bin/sh") }
            checks += Check(
                "env", "运行环境",
                if (shLine == null || shLine.contains("exit=0")) Level.PASS else Level.FAIL,
                (head + (shLine?.let { " · $it" } ?: "")).take(220),
                if (shLine != null && !shLine.contains("exit=0")) "连 /system/bin/sh 都起不来，设备策略异常" else null
            )
        }
        checks += if (ProotRuntime.tmpDir == null) {
            Check("tmp", "PRoot 临时目录", Level.WARN, "没有设置 PROOT_TMP_DIR", "重启应用")
        } else {
            val dir = ProotRuntime.tmpDir!!
            Check(
                "tmp", "PRoot 临时目录",
                if (dir.isDirectory && dir.canWrite()) Level.PASS else Level.FAIL,
                dir.absolutePath
            )
        }

        val dir = entry?.let { File(it.dir) }
        if (dir == null || !dir.isDirectory) {
            checks += Check("rootfs", "用户空间", Level.SKIP, "还没装 rootfs", "到「系统」页装一套 Linux")
            return@withContext Report(checks, "")
        }
        checks += Check("rootfs", "用户空间", Level.PASS, "${entry.name} · ${RootfsStoreHealth.sizeText(dir)}")

        val raw = exe?.let {
            val health = bridge.status
            val url = if (health.running) "${health.guestUrl}/v1/health?token=${health.token}" else "http://127.0.0.1:1/"
            ProotRuntime.runScript(dir, it, probe.replace("__URL__", url), timeoutMs = 30_000)
        } ?: ""
        val map = parse(raw)
        if (map.isEmpty()) {
            // 一条都没解析出来 = 客机里的 shell 根本没启动。这时候把 proot 的原文摆出来，
            // 比给一排"WARN 没有输出"有用得多（用户能直接看着这段告诉我原因）。
            checks += Check(
                "proot-run", "PRoot 执行客机命令", Level.FAIL,
                raw.take(400).ifBlank { "没有任何输出，进程也没给退出码" },
                "把这段原文发我；同时确认「PRoot 二进制」是 PASS"
            )
        } else {
            checks += Check(
                "proot-run", "PRoot 执行客机命令", Level.PASS,
                "客机已回话（${map.size} 项探测有值）· 执行器：" +
                    if (map["SHELLLIB"] == "ok") "内置 busybox" else "客机 /bin/sh"
            )
        }

        fun v(key: String) = map[key]?.trim().orEmpty()

        // shell 本体能不能跑：比 /bin/sh 在不在更关键（符号链接在，目标没解出来一样白搭）。
        val shellIssue = RootfsCheck.shellIssue(dir)
        checks += if (shellIssue == null) {
            Check("shellfile", "shell 本体", Level.PASS, RootfsCheck.shellSummary(dir))
        } else {
            Check("shellfile", "shell 本体", Level.FAIL, shellIssue, "到「系统」页点「删除」后重装这一套")
        }
        // 内置 shell 执行器：这一项比"客机 /bin/sh"更靠前，因为它是进客机的入口。
        val probe = ProotRuntime.shellProbe
        checks += Check(
            "shellexec",
            "内置 shell 执行器",
            if (probe.startsWith("宿主 exec 成功")) Level.PASS else Level.FAIL,
            probe,
            "把这一行原文发我：宿主侧成功而客机侧失败，问题在内核/proot；两边都失败是文件权限"
        )
        checks += archCheck(v("ARCH"))
        checks += kernelCheck(v("KERNEL"))
        // 客机 /bin/sh 不可执行时不再判死：内置 busybox 已经接管执行，终端和 yg 都能用。
        val shellOk = v("SH") == "ok"
        val viaBuiltin = v("SHELLLIB") == "ok"
        checks += when {
            shellOk -> Check("shell", "客机 /bin/sh", Level.PASS, "/bin/sh 可执行")
            viaBuiltin -> Check(
                "shell", "客机 /bin/sh", Level.WARN,
                "客机 /bin/sh 不可执行，已由内置 busybox 接管（终端、yg 可用）",
                "点「修复」会重摆执行位；仍不行就重装这套系统"
            )
            else -> Check("shell", "客机 /bin/sh", Level.FAIL, "没有输出", "rootfs 解包不完整，重新安装")
        }
        checks += simple("write", "/tmp 可写", v("WRITE") == "ok", v("WRITE").ifBlank { "—" }, "PRoot 没有正确挂载，重启应用")
        checks += simple(
            "pkg", "包管理器",
            v("PKG").let { it == "apk" || it == "apt" || it == "pacman" || it == "rpm" },
            when (v("PKG")) {
                "apk" -> "apk（Alpine）· ${v("APK").ifBlank { "apk-tools" }}"
                "apt" -> "apt（Debian 系）" + v("DISTRO").let { if (it.isBlank()) "" else " · $it" }
                "pacman" -> "pacman（Arch 系）"
                "rpm" -> "dnf/rpm（Fedora/openEuler 系）"
                else -> "没有 apk / apt / pacman / dnf"
            },
            "这套 rootfs 装不了软件，换一套系统"
        )
        checks += simple(
            "dns", "DNS",
            v("DNS").contains("nameserver"),
            v("DNS").ifBlank { "没有 resolv.conf" },
            "到「系统」页点「修复」重写 DNS"
        )
        checks += simple(
            "repo", "软件源",
            v("REPO").contains("http"),
            v("REPO").ifBlank { "没有配置源" }.take(80),
            "到「系统」页点「修复」重写镜像"
        )
        checks += simple(
            "yg", "yg 工具",
            v("YG") == "ok",
            if (v("YG") == "ok") "在 /usr/local/bin/yg" else "缺失",
            "到「系统」页点「修复」重新写入"
        )

        // 宿主桥：从客机里真的发一次 HTTP，通了才算通。
        val bridgeText = v("BRIDGE")
        val bridgeOk = bridge.status.running && bridgeText.startsWith("{")
        checks += Check(
            "bridge", "宿主桥", if (bridgeOk) Level.PASS else Level.FAIL,
            when {
                !bridge.status.running -> "桥没在跑"
                bridgeText == "none" -> "客机里没有 curl（yg 会在首次使用时自动装）"
                bridgeText.isBlank() -> "客机里请求不到 ${bridge.status.guestUrl}"
                else -> "返回 ${bridgeText.take(60)}"
            },
            if (bridgeOk) null else "确认「宿主」页状态；客机里执行 yg ping 看细节"
        )

        // 桌面三件套：装了才要求全，没装就提示去装。
        val desktopInstalled = v("DESKTOP") == "ok"
        val xvfb = v("XVFB").ifBlank { "none" }
        val vnc = v("X11VNC").ifBlank { "none" }
        val wm = v("WM").ifBlank { "none" }
        val desktopLevel = when {
            desktopInstalled && xvfb != "none" && vnc != "none" -> Level.PASS
            desktopInstalled -> Level.WARN
            else -> Level.SKIP
        }
        checks += Check(
            "desktop", "图形桌面", desktopLevel,
            when {
                !desktopInstalled -> "还没装（在「桌面」页装一次）"
                xvfb == "none" -> "缺 Xvfb"
                vnc == "none" -> "缺 x11vnc"
                wm == "none" -> "有 X 但没有窗口管理器，只有 xterm"
                else -> "Xvfb + x11vnc + $wm"
            },
            if (desktopLevel == Level.PASS) null else "在「桌面」页点「安装桌面环境」"
        )

        val space = v("SPACE")
        checks += Check(
            "space", "根分区剩余",
            if (space.isBlank()) Level.WARN else Level.PASS,
            space.ifBlank { "读不到 df" },
            null
        )
        checks.sortBy { rank(it.level) }
        Report(checks, raw)
    }

    private fun parse(raw: String): Map<String, String> = raw.lineSequence()
        .mapNotNull { line ->
            val i = line.indexOf('=')
            if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1)
        }
        .toMap()

    private fun archCheck(arch: String): Check = when {
        arch == "aarch64" -> Check("arch", "指令集", Level.PASS, "aarch64 · 与手机同构，无指令翻译")
        arch.isBlank() -> Check("arch", "指令集", Level.WARN, "读不到 uname -m", "跑一条 yg ping 看客机能不能执行命令")
        arch.startsWith("arm") -> Check(
            "arch", "指令集", Level.FAIL,
            "$arch · 32 位用户空间跑不了 arm64 rootfs",
            "换 armhf rootfs，或用 arm64 的手机"
        )
        else -> Check("arch", "指令集", Level.FAIL, "$arch · 与手机不同构，PRoot 不能翻译指令", "这套 rootfs 不适合本机")
    }

    private fun kernelCheck(kernel: String): Check = when {
        kernel.isBlank() -> Check("kernel", "客机内核", Level.WARN, "读不到", null)
        else -> Check("kernel", "客机内核", Level.PASS, "$kernel（PRoot 报告的版本，实际用手机内核执行）")
    }

    private fun rank(level: Level) = when (level) {
        Level.FAIL -> 0
        Level.WARN -> 1
        Level.PASS -> 2
        Level.SKIP -> 3
    }

    private fun simple(id: String, label: String, ok: Boolean, detail: String, fix: String?) =
        Check(id, label, if (ok) Level.PASS else Level.WARN, detail, if (ok) null else fix)
}

/** 只放一个体积格式化，避免体检层去依赖 UI。 */
internal object RootfsStoreHealth {
    fun sizeText(dir: File): String {
        val bytes = runCatching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
        return when {
            bytes > 1L shl 30 -> "%.1f GB".format(bytes / 1073741824.0)
            else -> "${bytes / 1048576} MB"
        }
    }
}
