package com.ortui

import android.app.Application
import com.ortui.data.DeviceCapabilities
import com.ortui.data.RomRepository
import com.ortui.qemu.QemuSelfCheck

class OrtApp : Application() {

    lateinit var repo: RomRepository
        private set

    lateinit var caps: DeviceCapabilities
        private set

    override fun onCreate() {
        super.onCreate()
        repo = RomRepository(this)
        caps = DeviceCapabilities(this)
        QemuSelfCheck.start(this)
    }
}
