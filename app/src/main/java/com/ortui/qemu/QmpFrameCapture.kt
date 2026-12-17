// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.graphics.Bitmap
import java.io.File

/**
 * 与 VNC 并行的第三条取帧路：定时让 QEMU 把画面 `screendump` 成 PPM，再读回来。
 *
 * 为什么值得多这么一条：VNC 一旦在 RFB 握手（安全类型、编码协商）上被卡住，
 * 画面上就什么都没有；而这条路只依赖 QMP，QEMU 能启动就能出帧。它不替代 VNC
 * （全帧拷贝，帧率低、带宽高），而是和 VNC 同时跑，谁先出画面就先用谁。
 */
class QmpFrameCapture(
    private val qmp: QmpClient,
    private val file: File,
    private val intervalMs: Long = 200,
    private val onFrame: (Bitmap) -> Unit,
    private val onStopped: (String) -> Unit = {}
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        thread = Thread({
            var failures = 0
            var frames = 0
            while (running) {
                val began = System.currentTimeMillis()
                val result = qmp.screendump(file.absolutePath)
                if (result.isSuccess) {
                    val bytes = runCatching { file.readBytes() }.getOrNull()
                    val image = bytes?.let { PpmImage.parse(it) }
                    if (image != null) {
                        failures = 0
                        frames++
                        runCatching { onFrame(image.toArgb8888()) }
                    } else {
                        failures++
                    }
                } else {
                    failures++
                    if (failures >= 6) {
                        running = false
                        onStopped(result.exceptionOrNull()?.message ?: "QEMU 拒绝了 screendump")
                        break
                    }
                }
                // 帧率上限之外留一点空档，避免把 QMP 通道占满影响暂停/快照。
                val spent = System.currentTimeMillis() - began
                val sleep = intervalMs - spent
                if (sleep > 0) {
                    runCatching { Thread.sleep(sleep) }
                }
            }
            if (frames == 0 && running) {
                running = false
                onStopped("QMP 直采没有取到任何一帧")
            }
        }, "qmp-frame-capture").apply { isDaemon = true }
        thread?.start()
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }
}