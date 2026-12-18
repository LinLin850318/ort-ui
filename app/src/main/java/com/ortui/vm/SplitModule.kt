// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

/**
 * GKI 支持表与模块装载流程。14–18(beta) 优先，10 在 phase 2 下放。
 * 这张表是硬事实来源：版本不匹配时 insmod 一定失败（vermagic 或符号 CRC 不符），
 * 所以在 APP 侧先拦，提示「内核 6.1，模块按 4.19 编的」比让用户看 dmesg 好。
 */
object SplitModule {

    const val DEVICE = "/dev/ortui_split"
    const val MODULE_NAME = "ortui_split.ko"
    const val HELPER_ASSET = "ortui/ortui-cg"
    const val HELPER_PATH = "/data/local/tmp/ortui-cg"

    data class Gki(val android: Int, val kernel: String, val beta: Boolean = false, val phase2: Boolean = false)

    /** 和 native/ortui_split/gki/versions.json 一一对应。 */
    val table: List<Gki> = listOf(
        Gki(14, "6.1"),
        Gki(15, "6.6"),
        Gki(16, "6.12"),
        Gki(17, "6.12"),
        Gki(18, "6.18", beta = true),
        Gki(10, "4.19", phase2 = true)
    )

    fun gkiFor(android: Int): Gki? = table.firstOrNull { it.android == android }

    /** 只比较 major.minor：GKI 的补充版本（6.1.75 之类）不影响 vermagic。 */
    fun kernelMatches(android: Int, kernelVersion: String): Boolean {
        val want = gkiFor(android)?.kernel ?: return false
        val got = kernelVersion.split('.').take(2).joinToString(".")
        return got == want
    }

    /**
     * 装载步骤。返回 null 表示当前特权不够（insmod 需要 CAP_SYS_MODULE，Shizuku 的 shell 身份不行）。
     * 第一步把助手脚本拷到 /data/local/tmp（模块默认从那里调），第二步 insmod。
     */
    fun loadCommands(level: PrivilegeLevel, moduleOnDisk: String): List<List<String>>? {
        if (!Privilege.canLoadModule(level)) return null
        val cp = listOf(
            Privilege.wrap(level, "cp $HELPER_PATH.tmp $HELPER_PATH")!!,
            Privilege.wrap(level, "chmod 755 $HELPER_PATH")!!
        )
        return cp + listOf(Privilege.wrap(level, "insmod $moduleOnDisk helper=$HELPER_PATH")!!)
    }

    /** 起 VM 时给模块的限额参数，单位与 C 侧 struct 一致。 */
    fun limits(vmId: Int, memoryMb: Int, cpus: Int, pids: Int = 512): LongArray =
        longArrayOf(memoryMb.toLong() * 1024 * 1024, cpus.toLong() * 100_000L, 100_000L, pids.toLong(), vmId.toLong())
}
