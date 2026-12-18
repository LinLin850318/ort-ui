// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * AVF / pKVM 能力探测。
 *
 * Android 13 起系统里有一套「受保护虚机」框架（android.system.virtualmachine），
 * 它把客机交给 hypervisor 而不是 TCG，性能接近原生。代价是调用方必须拿到
 * `android.permission.MANAGE_VIRTUAL_MACHINE`——这是 signature|privileged 权限，
 * 普通第三方应用装不上，只有系统签名或预置到 system 分区才拿得到。
 *
 * 所以这里不做「能不能用」的假设，而是把三件事分开测：系统版本够不够、API 在不在、
 * 权限给没给。三项都满足才算可用；缺哪一项就写清楚缺哪一项，避免界面上写一句
 * 含糊的「不支持」。
 */
object AvfProbe {

    data class State(
        val available: Boolean,
        val status: String,
        val detail: String
    )

    private const val PERMISSION = "android.permission.MANAGE_VIRTUAL_MACHINE"
    private const val API_CLASS = "android.system.virtualmachine.VirtualMachineManager"

    fun inspect(context: Context): State {
        val sdk = Build.VERSION.SDK_INT
        if (sdk < 33) {
            return State(false, "不可用", "Android $sdk 低于 13，系统没有 AVF 框架")
        }
        val apiPresent = runCatching { Class.forName(API_CLASS) }.isSuccess
        val granted = runCatching {
            context.packageManager.checkPermission(PERMISSION, context.packageName) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return when {
            !apiPresent -> State(
                false, "不可用",
                "系统未提供 android.system.virtualmachine（多为厂商裁剪或未开启 pKVM）"
            )
            !granted -> State(
                false, "需系统权限",
                "AVF API 存在，但 $PERMISSION 是系统签名权限；当前应用未持有，" +
                    "预置为系统应用或系统签名后可直接走 pKVM"
            )
            else -> State(true, "可用", "AVF / pKVM 就绪，客机可交给 hypervisor 运行")
        }
    }

    /** 一行摘要，给设备页用。 */
    fun summary(context: Context): String = inspect(context).let { "${it.status} · ${it.detail}" }
}