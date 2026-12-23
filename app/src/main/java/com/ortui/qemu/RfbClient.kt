// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Minimal RFB 3.8 client: None authentication, a fixed 32-bit pixel format,
 * raw and CopyRect encodings, desktop resize and automatic reconnect.
 * Runs on its own thread; callbacks arrive on that thread.
 */
class RfbClient(
    private val host: String,
    private val port: Int
) {
    interface Listener {
        fun onFramebuffer(width: Int, height: Int)
        fun onPixels(x: Int, y: Int, width: Int, height: Int, argb: IntArray)
        fun onCopyRect(x: Int, y: Int, width: Int, height: Int, srcX: Int, srcY: Int)
        fun onDesktopSize(width: Int, height: Int)
        fun onDisconnected(reason: String)
        fun onStatus(text: String) {}

        /** Local cursor shape; width or height 0 hides it. */
        fun onCursor(hotX: Int, hotY: Int, width: Int, height: Int, argb: IntArray) {}

        /** 客机剪贴板变化（ServerCutText）。 */
        fun onClipboard(text: String) {}
    }

    @Volatile
    private var running = false
    @Volatile
    private var width = 0
    @Volatile
    private var height = 0
    private var socket: Socket? = null
    private var output: DataOutputStream? = null
    private val writeLock = Any()
    private var thread: Thread? = null

    fun start(listener: Listener) {
        if (running) return
        running = true
        thread = Thread({ loop(listener) }, "rfb-client").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        closeSocket()
        thread?.interrupt()
    }

    fun sendPointer(x: Int, y: Int, buttons: Int) {
        write(RfbProtocol.pointerMessage(x, y, buttons))
    }

    /** 把宿主剪贴板推给客机（需要客机装了 guest agent 才会真的落到它的剪贴板）。 */
    fun sendClipboard(text: String) {
        if (text.isEmpty() || text.length > 1 shl 20) return
        write(RfbProtocol.cutTextMessage(text))
    }

    fun sendKey(keysym: Int, down: Boolean) {
        write(RfbProtocol.keyMessage(keysym, down))
    }

    private fun write(message: ByteArray) {
        val out = output ?: return
        synchronized(writeLock) {
            try {
                out.write(message)
                out.flush()
            } catch (_: IOException) {
                // The reader loop notices the broken socket.
            }
        }
    }

    private fun loop(listener: Listener) {
        var delay = 500L
        while (running) {
            try {
                session(listener)
                delay = 500L
            } catch (t: Throwable) {
                if (!running) break
                listener.onDisconnected(t.message ?: t.javaClass.simpleName)
                try {
                    Thread.sleep(delay)
                } catch (_: InterruptedException) {
                    break
                }
                delay = (delay * 2).coerceAtMost(5000)
            } finally {
                closeSocket()
            }
        }
    }

    private fun session(listener: Listener) {
        listener.onStatus("连接 127.0.0.1:$port …")
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 3000)
        s.tcpNoDelay = true
        socket = s
        val input = DataInputStream(BufferedInputStream(s.getInputStream()))
        val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
        output = out

        val greeting = ByteArray(12)
        input.readFully(greeting)
        val greetingText = String(greeting, Charsets.US_ASCII)
        if (!greetingText.startsWith("RFB ")) {
            throw IOException("not an RFB server: $greetingText")
        }
        out.write(RfbProtocol.VERSION.toByteArray(Charsets.US_ASCII))
        out.flush()

        val securityCount = input.readUnsignedByte()
        if (securityCount == 0) {
            throw IOException("RFB: ${readReason(input)}")
        }
        val securityTypes = ByteArray(securityCount)
        input.readFully(securityTypes)
        if (!securityTypes.contains(1.toByte())) {
            throw IOException(
                "RFB: only None auth is supported, server offered ${securityTypes.toList()}"
            )
        }
        out.writeByte(1)
        out.flush()
        if (input.readInt() != 0) {
            throw IOException("RFB auth failed: ${readReason(input)}")
        }

        out.writeByte(1) // shared session
        out.flush()

        width = input.readUnsignedShort()
        height = input.readUnsignedShort()
        input.readFully(ByteArray(16)) // server pixel format
        val nameLength = input.readInt()
        if (nameLength > 0) {
            input.readFully(ByteArray(nameLength))
        }

        out.write(RfbProtocol.setPixelFormatMessage())
        out.write(
            RfbProtocol.setEncodingsMessage(
                intArrayOf(
                    0, 1, -223,
                    RfbProtocol.ENCODING_CURSOR_SHAPE, RfbProtocol.ENCODING_XCURSOR
                )
            )
        )
        out.flush()
        listener.onFramebuffer(width, height)
        listener.onStatus("已连接 127.0.0.1:$port")
        requestUpdate(out, incremental = false)

        while (running) {
            when (val message = RfbProtocol.readServerMessage(input)) {
                is RfbProtocol.ServerMessage.Update -> {
                    for (rect in message.rects) {
                        when (rect) {
                            is RfbProtocol.Rect.Pixels ->
                                listener.onPixels(
                                    rect.x, rect.y, rect.width, rect.height, rect.argb
                                )
                            is RfbProtocol.Rect.Copy ->
                                listener.onCopyRect(
                                    rect.x, rect.y, rect.width, rect.height,
                                    rect.srcX, rect.srcY
                                )
                            is RfbProtocol.Rect.DesktopSize -> {
                                width = rect.width
                                height = rect.height
                                listener.onDesktopSize(rect.width, rect.height)
                            }
                            is RfbProtocol.Rect.Cursor -> listener.onCursor(
                                rect.hotX, rect.hotY, rect.width, rect.height, rect.argb
                            )
                        }
                    }
                    requestUpdate(out, incremental = true)
                }
                is RfbProtocol.ServerMessage.ColourMap -> Unit
                RfbProtocol.ServerMessage.Bell -> Unit
                is RfbProtocol.ServerMessage.CutText -> listener.onClipboard(message.text)
            }
        }
    }

    private fun requestUpdate(out: DataOutputStream, incremental: Boolean) {
        write(RfbProtocol.framebufferUpdateRequestMessage(incremental, 0, 0, width, height))
    }

    private fun readReason(input: DataInputStream): String {
        val length = input.readInt()
        if (length <= 0) return "unknown error"
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        socket = null
        output = null
        Log.i("RfbClient", "socket closed")
    }
}
