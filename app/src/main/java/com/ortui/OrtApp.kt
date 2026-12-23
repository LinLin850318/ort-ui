// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui

import android.app.Application
import com.ortui.data.DeviceCapabilities
import com.ortui.data.StorageGuard
import com.ortui.host.HostBridge
import com.ortui.native.ProotRuntime
import com.ortui.native.RootfsStore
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
 * 执行层不再是 QEMU：同构的 arm64 rootfs 由 PRoot 直接映射执行，指令不翻译。
 * 应用只守三样东西：rootfs 库、宿主桥、一条常驻 shell。
 */
class OrtApp : Application() {

    lateinit var rootfs: RootfsStore
        private set

    lateinit var caps: DeviceCapabilities
        private set

    lateinit var bridge: HostBridge
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _session = MutableStateFlow<ShellSession?>(null)
    val session = _session.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        rootfs = RootfsStore(this)
        caps = DeviceCapabilities(this)
        bridge = HostBridge(this)
        rootfs.reload()
        appScope.launch { runCatching { StorageGuard.sweep(this@OrtApp) } }
    }

    /** 起一条客机 shell；已经有一条在跑时先停掉旧的，避免两条抢同一个 rootfs。 */
    fun startGuest(dir: File): ShellSession? {
        val exe = ProotRuntime.binary(this) ?: return null
        _session.value?.stop()
        val fresh = ShellSession(dir, exe).also { it.start() }
        _session.value = fresh
        return fresh
    }

    fun stopGuest() {
        _session.value?.stop()
        _session.value = null
    }
}
