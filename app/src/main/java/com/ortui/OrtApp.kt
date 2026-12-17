// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui

import android.app.Application
import com.ortui.data.ConfigRepository
import com.ortui.data.StorageGuard
import com.ortui.data.DeviceCapabilities
import com.ortui.data.RomRepository
import com.ortui.engine.ConsoleManager
import com.ortui.qemu.QemuSelfCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class OrtApp : Application() {

    lateinit var repo: RomRepository
        private set

    lateinit var caps: DeviceCapabilities
        private set

    lateinit var config: ConfigRepository
        private set

    lateinit var console: ConsoleManager
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        repo = RomRepository(this)
        caps = DeviceCapabilities(this)
        console = ConsoleManager(caps)
        config = ConfigRepository(this, appScope)
        config.init()
        com.ortui.qemu.GpuRoutePref.load(this)
        QemuSelfCheck.start(this)
        // Disk first: a leftover root or half-downloaded firmware is the 80–100 GB problem.
        appScope.launch { runCatching { StorageGuard.sweep(this@OrtApp, installedRoot = false) } }
    }
}
