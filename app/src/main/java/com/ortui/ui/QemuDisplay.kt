package com.ortui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.ortui.qemu.FrameBuffer
import com.ortui.qemu.RfbClient
import com.ortui.qemu.VncScreen

/**
 * QEMU 的真实画面。
 *
 * QEMU 用 `-display none -vnc 127.0.0.1:<port>` 起，帧从本地 VNC 端口走 RFB
 * 协议取回来：RfbClient 在后台线程收 rect，写进 FrameBuffer，VncScreen 负责
 * 画与把触摸/按键转成 RFB 事件发回去。整条路和 AndVM 用的是同一套
 * （QEMU TCG + virtio-gpu + VNC），不经过自研演示系统。
 */
@Composable
fun QemuDisplay(port: Int, modifier: Modifier = Modifier) {
    val frame = remember(port) { FrameBuffer() }
    var status by remember(port) {
        mutableStateOf(if (port > 0) "连接 127.0.0.1:$port …" else "QEMU 没有给出画面端口")
    }
    var client by remember(port) { mutableStateOf<RfbClient?>(null) }
    var attempt by remember(port) { mutableStateOf(0) }

    DisposableEffect(port, attempt) {
        if (port <= 0) return@DisposableEffect onDispose { }
        val c = RfbClient("127.0.0.1", port)
        client = c
        c.start(object : RfbClient.Listener {
            override fun onFramebuffer(width: Int, height: Int) {
                frame.resize(width, height)
                status = "客机画面 ${width}×${height}"
            }

            override fun onPixels(x: Int, y: Int, width: Int, height: Int, argb: IntArray) {
                frame.update(x, y, width, height, argb)
            }

            override fun onCopyRect(x: Int, y: Int, width: Int, height: Int, srcX: Int, srcY: Int) {
                frame.copyRect(x, y, width, height, srcX, srcY)
            }

            override fun onDesktopSize(width: Int, height: Int) {
                frame.resize(width, height)
            }

            override fun onCursor(hotX: Int, hotY: Int, width: Int, height: Int, argb: IntArray) {
                frame.setCursor(hotX, hotY, width, height, argb)
            }

            override fun onDisconnected(reason: String) {
                status = "画面断开：$reason"
            }

            override fun onStatus(text: String) {
                status = text
            }
        })
        onDispose { c.stop(); client = null }
    }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        if (port > 0) {
            VncScreen(
                frame = frame,
                status = status,
                onPointer = { x, y, buttons -> client?.sendPointer(x, y, buttons) },
                onKey = { keysym, down -> client?.sendKey(keysym, down) },
                onDisconnect = { attempt++ },
                onFullscreen = { }
            )
        }
    }
}