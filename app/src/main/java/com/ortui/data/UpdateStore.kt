// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * 更新状态：把"有没有新版本"这件事从界面里拎出来，页面上只读状态。
 *
 * 策略很简单，也够用：进程里只查一次，6 小时内不重复查（省流量、也不至于每次切页都转圈）；
 * 用户点「检查更新」则无视这个窗口，强制查。
 */
object UpdateStore {

    data class State(
        val checking: Boolean = false,
        val release: UpdateService.Release? = null,
        val error: String? = null,
        val checkedAt: Long = 0L
    ) {
        /** 服务端给的版本号比当前大才算"有新版本"。 */
        fun hasUpdate(currentCode: Int): Boolean =
            release != null && release.newerThan(currentCode)
    }

    /** 应用上下文：判断当前网络是国外（GitHub 优先）还是国内（镜像/Gitee 优先）。 */
    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private const val STALE_MS = 6 * 3600_000L

    suspend fun checkIfStale(currentCode: Int, force: Boolean = false) {
        val now = System.currentTimeMillis()
        val s = _state.value
        if (!force && s.checkedAt > 0 && now - s.checkedAt < STALE_MS) return
        if (s.checking) return
        check(currentCode)
    }

    suspend fun check(@Suppress("UNUSED_PARAMETER") currentCode: Int) {
        _state.value = _state.value.copy(checking = true, error = null)
        val result = withContext(Dispatchers.IO) { UpdateService.fetch(appContext) }
        _state.value = result.fold(
            onSuccess = { release ->
                State(checking = false, release = release, checkedAt = System.currentTimeMillis())
            },
            onFailure = { t ->
                State(
                    checking = false,
                    release = _state.value.release,
                    error = t.message ?: "检查更新失败",
                    checkedAt = System.currentTimeMillis()
                )
            }
        )
    }
}
