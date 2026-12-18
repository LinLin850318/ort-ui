// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

/**
 * 这台设备到底能跑哪条引擎。判断依据只有三样：有没有 root、有没有 Shizuku、
 * 内核模块在不在。别把「有 Shizuku」当成「有 root」——Shizuku 的进程是 shell(uid 2000)，
 * 它没有 CAP_SYS_MODULE，insmod 一定失败；它也没有 CAP_SYS_ADMIN，unshare/mount 一样不行。
 */
data class DevicePower(
    val root: Boolean,
    val shizuku: Boolean,
    val moduleLoaded: Boolean
)

data class EngineAvailability(
    val qemu: Boolean,
    val hostKernel: Boolean,
    val splitKernel: Boolean,
    val rootless: Boolean,
    val reason: Map<String, String>
)

object Capability {

    fun evaluate(p: DevicePower): EngineAvailability {
        // QEMU 纯用户态，任何权限都没有也能跑。
        val qemu = true
        // 容器引擎要 unshare(CLONE_NEWNS/NEWPID) 与 mount，shell 身份不够，必须有 root。
        val host = p.root
        // 分裂内核要内核模块，模块只能由真 root 装入。
        val split = p.root && p.moduleLoaded
        val reason = buildMap {
            put("rootless", "用户态路径虚拟化（ortshim），无需任何权限")
            put("qemu", "用户态 QEMU，无需特权")
            put(
                "host",
                if (host) "root 可用，可建 namespace 与 cgroup"
                else if (p.shizuku) "Shizuku 是 shell 身份，没有 CAP_SYS_ADMIN，不能 unshare/mount"
                else "需要 root"
            )
            put(
                "split",
                when {
                    split -> "模块已加载"
                    !p.root -> "insmod 需要 CAP_SYS_MODULE，Shizuku/无障碍都不够"
                    else -> "有 root 但模块未加载"
                }
            )
        }
        return EngineAvailability(qemu, host, split, rootless = true, reason)
    }

    /** 推荐先用哪条：能分裂就分裂，能容器就容器，否则 QEMU。 */
    fun preferred(a: EngineAvailability): KernelScheme = when {
        a.splitKernel -> KernelScheme.SPLIT_KERNEL
        a.hostKernel -> KernelScheme.HOST_KERNEL
        else -> KernelScheme.QEMU_FULL
    }

    /**
     * 只有 Shizuku 时还能干的事：装 APK、改设置、读日志、给权限。
     * 这些走 `sh -c`，由 Shizuku.newProcess 承载，不需要 root。
     */
    fun shellTasks(): List<String> = listOf(
        "pm install -r <apk>",
        "pm grant <pkg> <permission>",
        "settings put global <key> <value>",
        "logcat -d -t 500",
        "am start -n <pkg>/<activity>"
    )

    /** 只有 Shizuku 时明确做不到的事，避免用户在界面上反复点。 */
    fun blockedTasks(): List<String> = listOf(
        "insmod ortui_split.ko（要 CAP_SYS_MODULE）",
        "mount -t binder（要 CAP_SYS_ADMIN）",
        "unshare --mount/--pid（要 CAP_SYS_ADMIN）",
        "写 /sys/fs/cgroup/*（要 cgroup 委托，shell 没有）"
    )
}
