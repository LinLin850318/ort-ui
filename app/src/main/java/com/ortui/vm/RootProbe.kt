// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import java.io.File

/**
 * root 探测。三条独立证据，任一条成立即认为设备已 root：
 * 1. su 二进制在常见路径上存在且可执行；
 * 2. `which su` 能定位到它；
 * 3. `su -c id` 真的返回 uid=0（前两条只说明"有 su"，这条说明"授权生效"）。
 *
 * 全部通过注入的 lambda 执行，便于在单测里伪造，不会在 CI 上真去跑 su。
 */
data class RootState(
    val rooted: Boolean,
    val suPath: String? = null,
    val granted: Boolean = false,
    val evidence: List<String> = emptyList()
) {
    val summary: String
        get() = when {
            granted -> "已 root · su 授权生效"
            rooted -> "已 root · su 未授权"
            else -> "未 root"
        }
}

object RootProbe {

    val CANDIDATES = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/debug_ramdisk/su"
    )

    fun inspect(
        exists: (String) -> Boolean = { File(it).exists() },
        exec: (List<String>) -> String? = { run(it) },
        prop: (String) -> String? = { null }
    ): RootState {
        val evidence = mutableListOf<String>()
        val path = CANDIDATES.firstOrNull { exists(it) }
        if (path != null) evidence += "su 位于 $path"

        val which = exec(listOf("which", "su"))?.trim()?.takeIf { it.isNotEmpty() && !it.contains("not found") }
        if (which != null) evidence += "which su → ${which.lines().first()}"

        val tags = prop("ro.build.tags")
        if (tags != null && tags.contains("test-keys")) evidence += "ro.build.tags=$tags"

        val id = exec(listOf("su", "-c", "id"))?.trim()
        val granted = id != null && id.contains("uid=0")

        return RootState(
            rooted = path != null || which != null || granted,
            suPath = path ?: which?.lines()?.firstOrNull(),
            granted = granted,
            evidence = evidence
        )
    }

    private fun run(argv: List<String>): String? = runCatching {
        val p = ProcessBuilder(argv).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            return@runCatching null
        }
        out.takeIf { p.exitValue() == 0 }
    }.getOrNull()
}
