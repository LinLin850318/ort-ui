// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import com.ortui.OrtApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 桌面连接的生命周期归应用所有，不归页面所有：切到别的页签、去后台再回来，
 * 画面不该断。所以 RfbClient 挂在这里，页面只负责显示与输入。
 */
class DesktopRuntime(private val app: OrtApp) {

    private val _client = MutableStateFlow<RfbClient?>(null)
    val client: StateFlow<RfbClient?> = _client.asStateFlow()

    /** 客机声音的出口，生命周期跟桌面一致（切页、去后台都不断）。 */
    private val _audio = MutableStateFlow<GuestAudio?>(null)
    val audio: StateFlow<GuestAudio?> = _audio.asStateFlow()

    /**
     * 当前要连哪个端口。桌面是 5900；应用容器各自占一个（6000 起）。
     * 应用页点「打开画面」时把它改掉，桌面页按这个值连。
     */
    @Volatile var activePort: Int = 5900

    /** 连到客机的 x11vnc。已连上就直接复用，正在连的也不重复建。 */
    fun connect(port: Int = activePort): RfbClient {
        val current = _client.value
        if (current != null && port != current.port) {
            // 换了容器：旧连接先收掉，否则会拿旧画面当新容器的画面。
            current.close()
            _client.value = null
        }
        if (current != null) {
            when (current.state.value) {
                is RfbClient.State.Live, RfbClient.State.Connecting -> return current
                else -> current.close()
            }
        }
        // 低延迟：服务端有变化就推，不用每帧一问一答。服务端不认这条扩展时客户端会自己降级重连。
        val fresh = RfbClient("127.0.0.1", port, lowLatency = PerfProfile.lowLatency).also {
            // 客机里复制了东西：顺手同步到手机剪贴板，粘到别的应用里就能用。
            it.onServerCut = { text -> app.bridge.pushClipboard(text) }
            it.connect()
        }
        _client.value = fresh
        // 音频跟着桌面走：客机里 yg-desktop 已经把 PulseAudio 的 monitor 推到 4713。
        _audio.value?.stop()
        _audio.value = GuestAudio().also { it.start() }
        return fresh
    }

    fun disconnect() {
        _client.value?.close()
        _client.value = null
        _audio.value?.stop()
        _audio.value = null
    }
}
