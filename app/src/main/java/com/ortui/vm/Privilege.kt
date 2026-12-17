// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

/**
 * 特权来源：安装分裂内核模块、挂 binderfs、写 cgroup 都要 root 级权限。
 * 优先 Shizuku（用户授权、可撤销），退到 root（su），都没有就只能跑容器引擎。
 */
enum class PrivilegeLevel { SHIZUKU, ROOT, NONE }

object Privilege {

    /** 决定走哪条。两个都可用时选 Shizuku：它按应用授权，比常驻 su 更可控。 */
    fun choose(shizukuAlive: Boolean, rootAlive: Boolean): PrivilegeLevel = when {
        shizukuAlive -> PrivilegeLevel.SHIZUKU
        rootAlive -> PrivilegeLevel.ROOT
        else -> PrivilegeLevel.NONE
    }

    /**
     * 纯函数，方便单测：把要执行的命令包成对应特权通道的 argv。
     * Shizuku 侧走 `Shizuku.newProcess`，root 侧走 `su -c`，都没有返回 null。
     */
    fun wrap(level: PrivilegeLevel, command: String): List<String>? = when (level) {
        PrivilegeLevel.ROOT -> listOf("su", "-c", command)
        PrivilegeLevel.SHIZUKU -> listOf("sh", "-c", command) // 由 Shizuku.newProcess 承载
        PrivilegeLevel.NONE -> null
    }

    /** 应用能否把模块装进内核：需要 root（Shizuku 的 shell uid 不行，insmod 要 CAP_SYS_MODULE）。 */
    fun canLoadModule(level: PrivilegeLevel): Boolean = level == PrivilegeLevel.ROOT

    /** 挂 binderfs / 建 cgroup 子树只需 CAP_SYS_ADMIN，Shizuku 的 shell 身份够。 */
    fun canMountBinderfs(level: PrivilegeLevel): Boolean = level != PrivilegeLevel.NONE
}
