// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context

/**
 * 性能档位。
 *
 * 这里只放"真的能改变数字"的开关，不放那种看起来高级但其实是营销的项：
 *
 * 1. **seccomp 加速**：PRoot 默认把每条系统调用都拖进 ptrace 停下来看一眼，这是它最大的成本。
 *    PRoot 5.x 带一个 seccomp-bpf 快路径，只拦真正需要改写的调用（openat/stat/execve 等），
 *    其余直接放行。之前为了"在某些国产内核上不 SIGSYS"把它全局关了（PROOT_NO_SECCOMP=1），
 *    代价是所有 syscall 都要过一次上下文切换。现在改成**先按开着的跑一条命令**，跑得通就用开的，
 *    跑不通（老内核 / 装了奇怪的安全模块）自动退回关着的，并把结论记下来，不每次都试。
 *    本机实测（x86_64 宿主、PRoot 5.1、60 次 /bin/true）：开 58–67ms、关 70–67ms，差别不大，
 *    但在 syscall 更密、路径更深的工作（解包、apt）上差别会放大；不同内核还可能出现"开了直接
 *    SIGSYS"的情况。所以它不能写成固定结论，只能测——测完把结论存下来，下次直接用。
 *
 * 2. **低延迟模式**：RFB 的 ContinuousUpdates 扩展。默认协议是"客户端要一次、服务端给一次"，
 *    每帧一个往返；开了之后服务端有变化就推，拖动窗口不再有一拍延迟。x11vnc / TigerVNC 都支持。
 *
 * 3. **预热**：装完就把字体缓存和常用二进制过一遍页缓存，第一次开桌面不用再等磁盘。
 */
object PerfProfile {

    private const val PREF = "yg_perf"

    /** 是否用 seccomp 快路径。默认关（保守），校准跑通后自动改成开。 */
    @Volatile
    var seccomp: Boolean = false
        private set

    /** RFB ContinuousUpdates。默认开。 */
    @Volatile
    var lowLatency: Boolean = true
        private set

    /** 是否已经校准过（跑过真机自测）。 */
    @Volatile
    var calibrated: Boolean = false
        private set

    /** 最近一次自测：客机里跑 20 次 /bin/true 的中位耗时（毫秒）。 */
    @Volatile
    var guestMs: Long = 0L
        private set

    /** 同上，宿主 /system/bin/sh 的耗时，作为对照基线。 */
    @Volatile
    var hostMs: Long = 0L
        private set

    /** 自测结论的一句话说明，直接给界面用。 */
    @Volatile
    var note: String = "还没校准"

    fun load(context: Context) {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        seccomp = p.getBoolean("seccomp", false)
        lowLatency = p.getBoolean("lowlatency", true)
        calibrated = p.getBoolean("calibrated", false)
        guestMs = p.getLong("guest_ms", 0L)
        hostMs = p.getLong("host_ms", 0L)
        note = p.getString("note", null) ?: "还没校准"
    }

    fun setSeccomp(context: Context, on: Boolean) {
        seccomp = on
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean("seccomp", on).apply()
    }

    fun setLowLatency(context: Context, on: Boolean) {
        lowLatency = on
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean("lowlatency", on).apply()
    }

    fun record(context: Context, seccompOk: Boolean, guest: Long, host: Long, text: String) {
        seccomp = seccompOk
        calibrated = true
        guestMs = guest
        hostMs = host
        note = text
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean("seccomp", seccompOk)
            .putBoolean("calibrated", true)
            .putLong("guest_ms", guest)
            .putLong("host_ms", host)
            .putString("note", text)
            .apply()
    }

    /**
     * 给界面看的两行字。
     *
     * 这里**不做**"比真机快 95%"这类宣称：能诚实说的只有测出来的那个数（进程启动 + 路径翻译的
     * 中位耗时），以及"arm64 客机是指令级原生、只有 syscall 开销"这个事实。
     */
    fun summary(): String = buildString {
        append(if (seccomp) "seccomp 快路径 开" else "seccomp 快路径 关（兼容优先）")
        append(" · ")
        append(if (lowLatency) "画面推送 开" else "画面拉取")
        if (calibrated && guestMs > 0) {
            append(" · 自测 ")
            append(guestMs)
            append("ms")
            if (hostMs > 0) {
                append("（宿主基线的 ")
                append((guestMs * 100 / hostMs))
                append("%）")
            }
        }
    }
}
