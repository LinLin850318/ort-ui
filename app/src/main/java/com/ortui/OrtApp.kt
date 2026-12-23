// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui

import android.app.Application
import com.ortui.data.DeviceCapabilities
import com.ortui.data.ImageRepository
import com.ortui.data.StorageGuard
import com.ortui.host.HostBridge
import com.ortui.qemu.GpuRoutePref
import com.ortui.qemu.QemuSelfCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * YouGuest：把 PC 系统跑在手机的用户空间里。
 * 应用只守三样东西：镜像库、宿主能力、QEMU 运行时。
 */
class OrtApp : Application() {

    lateinit var repo: ImageRepository
        private set

    lateinit var caps: DeviceCapabilities
        private set

    /** 宿主桥只留一个实例：PC 页、宿主页、虚拟机窗口看到的是同一个端口和 token。 */
    lateinit var bridge: HostBridge
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        repo = ImageRepository(this)
        caps = DeviceCapabilities(this)
        bridge = HostBridge(this)
        GpuRoutePref.load(this)
        GpuRoutePref.saveFramebuffer(
            resources.displayMetrics.widthPixels,
            resources.displayMetrics.heightPixels
        )
        QemuSelfCheck.start(this)
        appScope.launch { runCatching { StorageGuard.sweep(this@OrtApp) } }
    }
}
