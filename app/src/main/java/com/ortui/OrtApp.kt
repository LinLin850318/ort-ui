// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui

import android.app.Application
import android.content.pm.ApplicationInfo
import com.ortui.data.UpdateStore
import com.ortui.data.CrashGuard
import com.ortui.data.DeviceCapabilities
import com.ortui.data.StorageGuard
import com.ortui.host.HostBridge
import com.ortui.native.BoxRuntime
import com.ortui.native.BoxStore
import com.ortui.native.DesktopRuntime
import com.ortui.native.EngineStore
import com.ortui.native.GuestArch
import com.ortui.native.GuestSessionService
import com.ortui.native.PerfProfile
import com.ortui.native.ProotRuntime
import com.ortui.native.RootfsStore
import com.ortui.native.WineStore
import com.ortui.native.ShellSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * YouGuest：把一套 Linux 用户空间跑在手机里。
 *
 * 执行层不是 QEMU：同构的 arm64 rootfs 由 PRoot 直接映射执行，指令不翻译。
 * 应用只守三样东西：rootfs 库、宿主桥、一条常驻 shell。
 */
class OrtApp : Application() {

    lateinit var rootfs: RootfsStore
        private set

    lateinit var caps: DeviceCapabilities
        private set

    lateinit var bridge: HostBridge
        private set

    /** 图形桌面的连接（自研 RFB 客户端），归应用所有，切页签不断线。 */
    lateinit var desktop: DesktopRuntime
        private set

    /** x86_64 / i386 客机用的指令转换引擎（用户态翻译，不是虚拟机）。 */
    lateinit var engines: EngineStore
        private set

    /** 应用容器：一个应用一个容器，可多开。 */
    lateinit var boxes: BoxStore
        private set

    lateinit var boxRuntime: BoxRuntime
        private set

    /** Wine 底座（Windows 应用链路）。 */
    lateinit var wine: WineStore
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 给需要长期跟着应用跑的协程（如监听容器输出）。 */
    fun applicationScopeRun(block: suspend () -> Unit) {
        appScope.launch { runCatching { block() } }
    }

    private val _session = MutableStateFlow<ShellSession?>(null)
    val session = _session.asStateFlow()

    /** 上次用的那套系统，下次打开自动接上。 */
    private val prefs by lazy { getSharedPreferences("ort-ui", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()

        // 有临时目录才起得来：PRoot 默认往 $TMPDIR 落临时文件，Android 上没有可写的 /tmp。
        ProotRuntime.tmpDir = File(cacheDir, "proot-tmp").apply { mkdirs() }
        // 内置 busybox：所有进客机的命令都先过它，客机自己的 /bin/sh 坏不坏都能进去。
        // 内置 busybox 要落到 files 目录再 chmod：nativeLibraryDir 里的 lib*.so 是 0644，
        // dlopen 能加载但 execve 会 EACCES（真机上那句 Permission denied 的来源）。
        runCatching { ProotRuntime.prepareShell(this) }
        CrashGuard.install(this)

        // 性能档位是持久化的（seccomp 能否用取决于这台机器的内核，测一次记一辈子）。
        PerfProfile.load(this)

        rootfs = RootfsStore(this)
        boxes = BoxStore(this)
        boxRuntime = BoxRuntime(this)
        wine = WineStore(this)
        engines = EngineStore(this)
        rootfs.engines = engines
        caps = DeviceCapabilities(this)
        bridge = HostBridge(this)
        desktop = DesktopRuntime(this)
        // 桥一启动就把地址与 token 写进客机的 /etc/youguest.env，客机里的 yg 立刻可用。
        bridge.onStarted = { status ->
            runCatching { rootfs.writeBridgeEnv(status.guestUrl, status.token) }
                .onFailure { CrashGuard.note(this, "bridge", "写 env 失败：${it.message}") }
        }
        // 端口被占时 start() 会自己退到随机端口；这里再兜一次底，别让桥彻底没起。
        runCatching { bridge.start(HostBridge.PORT) }
            .onFailure {
                CrashGuard.note(this, "bridge", "启动失败：${it.message}")
                runCatching { bridge.start(0) }
            }
        rootfs.reload()
        // reload 之前 entries 还是空的，所以这里再补一次，确保每套 rootfs 都有最新 token。
        runCatching { rootfs.writeBridgeEnv(bridge.status.guestUrl, bridge.status.token) }

        // 更新检查要知道当前网络：国外走 GitHub，国内走镜像/Gitee。
        UpdateStore.attach(this)
        appScope.launch { runCatching { StorageGuard.sweep(this@OrtApp) } }

        // 上次正在用哪套系统？自动接上，点开就是提示符。
        val last = prefs.getString("last-rootfs", null)
        val entry = rootfs.entries.value.firstOrNull { it.id == last }
            ?: rootfs.entries.value.firstOrNull()
        if (entry != null) {
            runCatching { startGuest(File(entry.dir)) }
        }
    }

    /** 这套 rootfs 需要哪种指令转换（arm64 返回 null）。 */
    fun engineNeededFor(dir: File): String? {
        val arch = GuestArch.of(dir)
        return if (GuestArch.needsTranslation(arch)) arch else null
    }

    /**
     * x86_64 客机用哪个引擎。
     *
     * 默认 Box64（热代码按块重编译，比逐条解释快一个量级）；用户也可以在上次失败后被记成 qemu。
     * 这里不做阻塞探测——探测会挂在 UI 线程上；改成"先上 Box64，真挂了自动退回 qemu 并记住"，
     * 见 [startGuest] 里的 onEnd 判断。
     */
    fun engineFor(dir: File, arch: String): File? {
        val qemu = engines.binary(arch)
        if (arch != GuestArch.X86_64) return qemu
        val box = engines.box64() ?: return qemu
        return if (prefs.getString("engine-x86_64", null) == "qemu") qemu else box
    }

    /**
     * 每套系统自己一条常驻 shell，互不影响。
     *
     * 以前全局只有一条：切到第二套系统就会把第一套的桌面进程一起带走（连它的 Xvfb 都算在
     * 那条会话的进程树里）。现在按目录名分别持有，切页只是换"前台看哪一条"。
     */
    private val guests = java.util.concurrent.ConcurrentHashMap<String, ShellSession>()

    /** 拿这套系统的会话；没有就起一条（不打断别的系统）。 */
    fun guestSessionFor(dir: File, focus: Boolean = false): ShellSession? {
        val key = dir.name
        guests[key]?.let { live ->
            if (live.running.value) {
                if (focus) attachSession(live)
                return live
            }
            guests.remove(key)
        }
        val fresh = buildSession(dir) ?: return null
        guests[key] = fresh
        // ProcessBuilder.start() 是同步的，在 UI 线程上起 proot 会直接卡住界面（切系统、
        // 点「打开桌面」时最明显）。这里换到后台线程起，会话对象立刻可用——还没 ready 之前
        // 发出去的命令会进队列，ShellSession 自己会在握手完成后补发。
        Thread({ runCatching { fresh.start() } }, "yg-guest-start").apply { isDaemon = true }.start()
        if (focus) attachSession(fresh)
        prefs.edit().putString("last-rootfs", dir.name).apply()
        runCatching { GuestSessionService.start(this, dir.name) }
        CrashGuard.note(this, "guest", "会话启动：${dir.name}")
        return fresh
    }

    /** 起一条客机 shell，并把它设为「终端」页当前看的那一条。 */
    fun startGuest(dir: File): ShellSession? = guestSessionFor(dir, focus = true)

    private fun buildSession(dir: File): ShellSession? {
        runCatching { ProotRuntime.prepareShell(this) }
        val exe = ProotRuntime.binary(this) ?: run {
            CrashGuard.note(this, "guest", "找不到 libproot.so，无法启动")
            return null
        }
        // 客机是 x86_64 就必须带引擎：没有引擎 exec 会直接 ENOEXEC，报错还很难懂。
        val needed = engineNeededFor(dir)
        val engine = needed?.let { arch -> engineFor(dir, arch) }
        if (needed != null && engine == null) {
            CrashGuard.note(this, "guest", "客机是 $needed，但指令转换引擎还没装")
            return null
        }
        val share = File(filesDir, "share").apply { mkdirs() }
        val fresh = ShellSession(dir, exe, share, engine)
        val startedAt = System.currentTimeMillis()
        val usedBox = EngineStore.isBox64(engine)
        fresh.onEnd = {
            guests.remove(dir.name)
            // 只有一条会话都不剩了才收前台服务，否则通知会被别的系统误收掉。
            if (guests.isEmpty()) runCatching { GuestSessionService.stop(this) }
            CrashGuard.note(this, "guest", "会话结束：${dir.name}")
            // Box64 在这套发行版上起不来（比如它依赖的 glibc 版本太新、或者 x86_64 库布局怪）：
            // 3 秒内非零退出就认定不兼容，退回 qemu-user 并记住，下次直接用兜底引擎。
            val code = fresh.exitCode.value
            val quickDeath = System.currentTimeMillis() - startedAt < 3000
            if (usedBox && quickDeath && (code == null || code != 0)) {
                prefs.edit().putString("engine-x86_64", "qemu").apply()
                CrashGuard.note(this, "engine", "Box64 启动失败（code=$code），已切回 qemu-user")
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching { startGuest(dir) }
                }
            }
        }
        return fresh
    }

    /**
     * 把某个容器的会话接到「终端」页看输出：只换引用，不停这个会话——
     * 容器的生命周期归「应用」页管，终端只是旁观，不能一进终端就把应用掐了。
     */
    fun attachSession(s: ShellSession) {
        if (_session.value === s) return
        _session.value = s
    }

    fun stopGuest() {
        _session.value?.stop()
        _session.value = null
        runCatching { GuestSessionService.stop(this) }
    }

    /**
     * 每套系统的桌面端口：5900 起顺号，记在 prefs 里，装第二套、删第一套都不会挪位。
     * 容器用的是 6000+，两边不打架。
     */
    fun deskPortOf(id: String): Int {
        val key = "desk-port-$id"
        val saved = prefs.getInt(key, 0)
        if (saved in 5900..5999) return saved
        // 已经分出去的号码不能再用（否则两套系统会往同一个端口起 VNC）。
        val used = prefs.all.mapNotNull { (k, v) ->
            if (k.startsWith("desk-port-") && v is Int) v else null
        }.toSet()
        val free = (5900..5999).firstOrNull { it !in used } ?: 5900
        prefs.edit().putInt(key, free).apply()
        return free
    }

    /** 调试期一个开关：是否允许在非 debuggable 包上跑（保留给后续灰度）。 */
    fun debuggable(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
}
