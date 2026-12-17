// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

/**
 * Display fallback order for [QemuVncActivity]: native RFB -> self-written
 * WebView RFB -> noVNC. Pure Kotlin so the order, the terminal state and the
 * reason shown in the UI can be unit tested without an emulator.
 */
class VncDisplayFallback {

    enum class Path { NATIVE, WEB_CUSTOM, NOVNC }

    var path: Path = Path.NATIVE
        private set

    /** Text shown to the user when a path fails or a path is active. */
    var reason: String = ""
        private set

    /** The self-written WebView client announced that it is drawing. */
    var webReady: Boolean = false
        private set

    /** Native RFB failed; the self-written WebView client is next. */
    fun nativeFailed(reason: String): Path {
        if (path == Path.NATIVE) {
            path = Path.WEB_CUSTOM
            this.reason = reason
        }
        return path
    }

    fun nativeTimedOut(): Path = nativeFailed("原生 RFB 30s 内没有画面")

    fun webConnected() {
        if (path == Path.WEB_CUSTOM) {
            webReady = true
            reason = "自研 WebView RFB 已连接"
        }
    }

    /** Self-written WebView client failed; noVNC is next. */
    fun webFailed(reason: String): Path {
        when (path) {
            Path.WEB_CUSTOM -> {
                path = Path.NOVNC
                webReady = false
                this.reason = reason
            }
            Path.NOVNC -> this.reason = reason
            Path.NATIVE -> Unit
        }
        return path
    }

    /** The 20s WebView timer fired; a connected client is left alone. */
    fun webTimedOut(): Path {
        if (!webReady) webFailed("自研 WebView RFB 20s 内没有画面")
        return path
    }

    /** noVNC is the last path, so a failure only updates the reason. */
    fun noVncFailed(reason: String) {
        if (path == Path.NOVNC) this.reason = reason
    }
}
