// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64

/**
 * Local TCP↔WebSocket bridge so a WebView (our own JS RFB client or noVNC)
 * can talk to QEMU's plain-TCP VNC server. Listens on 127.0.0.1 only, accepts
 * a single client at a time and forwards binary frames both ways.
 */
class VncWebSocketBridge(
    private val targetHost: String,
    private val targetPort: Int
) {
    private var server: ServerSocket? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    val port: Int get() = server?.localPort ?: -1

    fun start(): Int {
        val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server = socket
        running = true
        thread = Thread({ acceptLoop(socket) }, "vnc-bridge").apply {
            isDaemon = true
            start()
        }
        return socket.localPort
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: IOException) {
        }
        server = null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                return
            }
            try {
                handle(client)
            } catch (e: Exception) {
                Log.w(TAG, "bridge client ended: ${e.message}")
            } finally {
                try {
                    client.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun handle(websocket: Socket) {
        val wsIn = DataInputStream(BufferedInputStream(websocket.getInputStream()))
        val wsOut = websocket.getOutputStream()
        if (!handshake(wsIn, wsOut)) return
        wsOut.flush()

        val target = Socket()
        target.connect(java.net.InetSocketAddress(targetHost, targetPort), 5000)
        target.tcpNoDelay = true

        val toTarget = Thread({
            try {
                readFrames(wsIn, wsOut, target.getOutputStream())
            } catch (_: IOException) {
            } finally {
                closeQuietly(target)
            }
        }, "bridge-ws").apply { isDaemon = true }
        toTarget.start()

        try {
            val fromTarget: InputStream = target.getInputStream()
            val buffer = ByteArray(65536)
            while (running) {
                val read = fromTarget.read(buffer)
                if (read < 0) break
                writeFrame(wsOut, buffer, read)
                wsOut.flush()
            }
        } catch (_: IOException) {
        } finally {
            closeQuietly(target)
            closeQuietly(websocket)
        }
    }

    private fun handshake(input: InputStream, output: OutputStream): Boolean {
        val header = ByteArrayOutputStream()
        var matched = false
        var window = 0
        while (true) {
            val b = input.read()
            if (b < 0) return false
            header.write(b)
            window = (window shl 8) or b
            if (window == 0x0D0A0D0A) {
                matched = true
                break
            }
        }
        if (!matched) return false
        val text = header.toString(Charsets.UTF_8)
        val key = text.lineSequence()
            .firstOrNull { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()
            ?: return false
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + GUID).toByteArray(Charsets.US_ASCII))
        )
        output.write(
            (
                "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
        )
        return true
    }

    /** Reads masked client frames and writes their payload to [dest]. */
    private fun readFrames(
        input: DataInputStream,
        wsOut: OutputStream,
        dest: OutputStream
    ) {
        while (running) {
            val first = input.readUnsignedByte()
            val opcode = first and 0x0F
            val second = input.readUnsignedByte()
            val masked = second and 0x80 != 0
            var length = (second and 0x7F).toLong()
            if (length == 126L) {
                length = input.readUnsignedShort().toLong()
            } else if (length == 127L) {
                length = input.readLong()
            }
            val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
            if (length > MAX_FRAME) throw IOException("websocket frame too large: $length")
            val payload = ByteArray(length.toInt())
            input.readFully(payload)
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            when (opcode) {
                0x1, 0x2, 0x0 -> dest.write(payload)
                0x8 -> return
                0x9 -> {
                    writeFrame(wsOut, payload, opcode = 0xA)
                    wsOut.flush()
                }
                else -> Unit
            }
            dest.flush()
        }
    }

    private fun writeFrame(
        output: OutputStream,
        payload: ByteArray,
        length: Int = payload.size,
        opcode: Int = 0x2
    ) {
        output.write(0x80 or opcode)
        when {
            length <= 125 -> output.write(length)
            length <= 0xFFFF -> {
                output.write(126)
                output.write(length shr 8)
                output.write(length and 0xFF)
            }
            else -> {
                output.write(127)
                for (shift in 56 downTo 0 step 8) {
                    output.write(((length.toLong() shr shift) and 0xFF).toInt())
                }
            }
        }
        output.write(payload, 0, length)
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private companion object {
        const val TAG = "VncBridge"
        const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val MAX_FRAME = 16 * 1024 * 1024
    }
}
