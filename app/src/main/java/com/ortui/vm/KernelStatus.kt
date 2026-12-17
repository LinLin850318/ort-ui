// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import android.content.Context
import java.io.File

/** 宿主内核与分裂内核模块的现场状态：给管理页一张卡片，不让用户去翻 dmesg。 */
data class KernelState(
    val version: String,
    val gki: String,
    val pageKb: Int,
    val level: PrivilegeLevel,
    val moduleLoaded: Boolean,
    val note: String
) {
    val canInstall: Boolean get() = level == PrivilegeLevel.ROOT && !moduleLoaded
}

object KernelProbe {

    fun read(context: Context, level: PrivilegeLevel): KernelState {
        val version = runCatching {
            File("/proc/version").readText().trim()
        }.getOrDefault("")
        val api = androidRelease()
        val gki = when {
            api == null -> "未知 Android 版本"
            SplitModule.gkiFor(api) == null -> "Android $api 暂无 GKI 映射"
            SplitModule.kernelMatches(api, version) -> "GKI 匹配（Android $api）"
            else -> "不匹配：Android $api 需要 ${SplitModule.gkiFor(api)!!.kernel} 内核"
        }
        val page = runCatching<Int> {
            (android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) / 1024).toInt()
        }.getOrDefault(4)
        val loaded = File(SplitModule.DEVICE).exists()
        val note = when {
            loaded -> "模块已加载，可启用分裂内核引擎"
            level == PrivilegeLevel.NONE -> "没有 root 或 Shizuku，只能跑容器引擎"
            level == PrivilegeLevel.SHIZUKU -> "Shizuku 身份不能 insmod，需要 root 安装模块"
            else -> "未加载；点“安装模块”会把 ortui-cg 放到 /data/local/tmp 再 insmod"
        }
        return KernelState(version.ifBlank { "读不到 /proc/version" }, gki, page, level, loaded, note)
    }

    private fun androidRelease(): Int? = runCatching {
        val clazz = Class.forName("android.os.Build\$VERSION")
        (clazz.getField("RELEASE").get(null) as String).substringBefore('.').toIntOrNull()
    }.getOrNull()

    /** 安装：拷助手 → chmod → insmod。返回每一步的输出，失败也返回而不是抛。 */
    fun install(context: Context, moduleOnDisk: File): String {
        val level = PrivilegeLevel.ROOT
        val commands = SplitModule.loadCommands(level, moduleOnDisk.absolutePath)
            ?: return "需要 root 才能 insmod"
        if (!moduleOnDisk.exists()) {
            runCatching {
                context.assets.open("ortui/ortui_split-6.1.ko").use { input ->
                    moduleOnDisk.outputStream().use { input.copyTo(it) }
                }
            }.onFailure { return "模块写入失败：${it.message}" }
        }
        val helper = File(context.filesDir, "ortui-cg")
        if (!helper.exists()) {
            runCatching {
                context.assets.open(SplitModule.HELPER_ASSET).use { input ->
                    helper.outputStream().use { input.copyTo(it) }
                }
            }.onFailure { return "助手脚本写入失败：${it.message}" }
        }
        val log = StringBuilder()
        listOf(
            listOf("cp", helper.absolutePath, SplitModule.HELPER_PATH),
            listOf("chmod", "755", SplitModule.HELPER_PATH)
        ).forEach { argv ->
            log.append(run(argv)).append('\n')
        }
        log.append(run(listOf("insmod", moduleOnDisk.absolutePath, "helper=${SplitModule.HELPER_PATH}")))
        return log.toString().trim()
    }

    private fun run(argv: List<String>): String = runCatching {
        val process = ProcessBuilder(listOf("su", "-c", argv.joinToString(" ")))
            .redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText().trim()
        process.waitFor()
        out.ifBlank { "ok" }
    }.getOrElse { "失败：${it.message}" }
}
