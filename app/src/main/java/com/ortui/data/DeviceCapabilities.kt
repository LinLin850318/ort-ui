// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import java.io.File

class DeviceCapabilities(private val context: Context) {

    val sdkInt: Int = Build.VERSION.SDK_INT
    val release: String = Build.VERSION.RELEASE ?: "?"
    val abis: List<String> = Build.SUPPORTED_ABIS.toList()
    val primaryAbi: String = abis.firstOrNull() ?: "unknown"
    val manufacturer: String = Build.MANUFACTURER ?: ""
    val model: String = Build.MODEL ?: ""

    val totalRamBytes: Long
        get() {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            return info.totalMem
        }

    val availableStorageBytes: Long
        get() = runCatching { StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(0L)

    val kvmAvailable: Boolean
        get() = runCatching {
            val dev = File("/dev/kvm")
            dev.exists() && dev.canRead()
        }.getOrDefault(false)

    val termuxInstalled: Boolean
        get() = runCatching {
            context.packageManager.getPackageInfo("com.termux", 0)
            true
        }.getOrDefault(false)

    fun qemuBinary(): File? {
        val dir = context.applicationInfo.nativeLibraryDir ?: return null
        val names = if (primaryAbi.startsWith("x86")) {
            listOf("libqemu-system-x86_64.so", "libqemu-system-aarch64.so")
        } else {
            listOf("libqemu-system-aarch64.so", "libqemu-system-x86_64.so")
        }
        return names.map { File(dir, it) }.firstOrNull { it.exists() }
    }

    val engineName: String
        get() = qemuBinary()?.name ?: "未安装"

    val engineReady: Boolean
        get() = qemuBinary() != null
}
