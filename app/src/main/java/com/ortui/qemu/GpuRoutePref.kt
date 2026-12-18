// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context

/**
 * 图形路线的落盘位置。
 *
 * 为什么不用普通字段：路线要在"启动虚拟机之前"选好（QEMU 的 -device 一旦启动就改不了），
 * 选择发生在启动页，读取发生在 QemuConfig.args()，两者不在同一个界面栈里。
 */
object GpuRoutePref {
    private const val FILE = "ort-ui"
    private const val KEY = "gpu_route"

    /** 进程内的当前值；[load] 之前就是 AUTO，测试里不需要 Context。 */
    @Volatile
    var current: GpuRoute = GpuRoute.AUTO
        private set

    fun load(context: Context) {
        val raw = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)
        current = GpuRoute.entries.firstOrNull { it.name == raw } ?: GpuRoute.AUTO
    }

    fun save(context: Context, route: GpuRoute) {
        current = route
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, route.name).apply()
    }

    /** 测试/无 Context 场景直接设值。 */
    fun set(route: GpuRoute) {
        current = route
    }
}
