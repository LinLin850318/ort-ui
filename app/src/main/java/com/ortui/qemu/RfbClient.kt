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
    }

    @Volatile
    private var running = false
    @Volatile
    private var width = 0
    @Volatile
    private var height = 0
    private var socket: Socket? = null
    private var input: DataInputStream? = null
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
        val out = output ?: return
        synchronized(writeLock) {
            try {
                out.writeByte(5)
                out.writeByte(buttons)
                out.writeShort(x.coerceIn(0, Short.MAX_VALUE.toInt()))
                out.writeShort(y.coerceIn(0, Short.MAX_VALUE.toInt()))
                out.flush()
            } catch (_: IOException) {
                // Reader loop notices the broken socket.
            }
        }
    }

    fun sendKey(keysym: Int, down: Boolean) {
        val out = output ?: return
        synchronized(writeLock) {
            try {
                out.writeByte(4)
                out.writeByte(if (down) 1 else 0)
                out.writeShort(0)
                out.writeInt(keysym)
                out.flush()
            } catch (_: IOException) {
                // Reader loop notices the broken socket.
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
        val din = DataInputStream(BufferedInputStream(s.getInputStream()))
        val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
        input = din
        output = out

        val greeting = ByteArray(12)
        din.readFully(greeting)
        val greetingText = String(greeting, Charsets.US_ASCII)
        if (!greetingText.startsWith("RFB ")) {
            throw IOException("not an RFB server: $greetingText")
        }
        out.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
        out.flush()

        val securityCount = din.readUnsignedByte()
        if (securityCount == 0) {
            throw IOException("RFB: ${readReason(din)}")
        }
        val securityTypes = ByteArray(securityCount)
        din.readFully(securityTypes)
        if (!securityTypes.contains(1.toByte())) {
            throw IOException("RFB: only None auth is supported, server offered ${securityTypes.toList()}")
        }
        out.writeByte(1)
        out.flush()
        val securityResult = din.readInt()
        if (securityResult != 0) {
            throw IOException("RFB auth failed: ${readReason(din)}")
        }

        out.writeByte(1) // shared session
        out.flush()

        width = din.readUnsignedShort()
        height = din.readUnsignedShort()
        val serverFormat = ByteArray(16)
        din.readFully(serverFormat)
        val nameLength = din.readInt()
        if (nameLength > 0) {
            din.readFully(ByteArray(nameLength))
        }

        writePixelFormat(out)
        writeEncodings(out)
        out.flush()
        listener.onFramebuffer(width, height)
        listener.onStatus("已连接 127.0.0.1:$port")
        requestUpdate(out, incremental = false)

        while (running) {
            when (val type = din.readUnsignedByte()) {
                0 -> {
                    din.readUnsignedByte() // padding
                    val rects = din.readUnsignedShort()
                    for (i in 0 until rects) {
                        val x = din.readUnsignedShort()
                        val y = din.readUnsignedShort()
                        val w = din.readUnsignedShort()
                        val h = din.readUnsignedShort()
                        when (val encoding = din.readInt()) {
                            0 -> readRaw(din, listener, x, y, w, h)
                            1 -> {
                                val srcX = din.readUnsignedShort()
                                val srcY = din.readUnsignedShort()
                                listener.onCopyRect(x, y, w, h, srcX, srcY)
                            }
                            223 -> {
                                width = w
                                height = h
                                listener.onDesktopSize(w, h)
                            }
                            -223 -> { // ExtendedDesktopSize
                                val screens = din.readUnsignedByte()
                                din.readUnsignedByte()
                                din.skipBytes(screens * 16)
                                width = w
                                height = h
                                listener.onDesktopSize(w, h)
                            }
                            else -> throw IOException("unsupported RFB encoding $encoding")
                        }
                    }
                    requestUpdate(out, incremental = true)
                }
                1 -> { // SetColourMapEntries
                    din.readUnsignedByte()
                    val count = din.readUnsignedShort()
                    din.skipBytes(count * 6)
                }
                2 -> Unit // Bell
                3 -> { // ServerCutText
                    din.readUnsignedByte()
                    val length = din.readInt()
                    din.skipBytes(length)
                }
                else -> throw IOException("unknown RFB message type $type")
            }
        }
    }

    private fun readRaw(
        din: DataInputStream,
        listener: Listener,
        x: Int,
        y: Int,
        w: Int,
        h: Int
    ) {
        if (w <= 0 || h <= 0) return
        val pixels = IntArray(w * h)
        val row = ByteArray(w * 4)
        for (rowIndex in 0 until h) {
            din.readFully(row)
            for (column in 0 until w) {
                val o = column * 4
                pixels[rowIndex * w + column] =
                    0xFF000000.toInt() or
                        ((row[o + 2].toInt() and 0xFF) shl 16) or
                        ((row[o + 1].toInt() and 0xFF) shl 8) or
                        (row[o].toInt() and 0xFF)
            }
        }
        listener.onPixels(x, y, w, h, pixels)
    }

    private fun writePixelFormat(out: DataOutputStream) {
        out.writeByte(0)
        out.writeByte(0)
        out.writeByte(0)
        out.writeByte(0)
        out.writeByte(32) // bits per pixel
        out.writeByte(24) // depth
        out.writeByte(0)  // little endian
        out.writeByte(1)  // true colour
        out.writeShort(255)
        out.writeShort(255)
        out.writeShort(255)
        out.writeByte(16) // red shift
        out.writeByte(8)  // green shift
        out.writeByte(0)  // blue shift
        out.writeByte(0)
        out.writeByte(0)
        out.writeByte(0)
    }

    private fun writeEncodings(out: DataOutputStream) {
        val encodings = intArrayOf(0, 1, -223)
        out.writeByte(2)
        out.writeByte(0)
        out.writeShort(encodings.size)
        encodings.forEach { out.writeInt(it) }
    }

    private fun requestUpdate(out: DataOutputStream, incremental: Boolean) {
        synchronized(writeLock) {
            out.writeByte(3)
            out.writeByte(if (incremental) 1 else 0)
            out.writeShort(0)
            out.writeShort(0)
            out.writeShort(width)
            out.writeShort(height)
            out.flush()
        }
    }

    private fun readReason(din: DataInputStream): String {
        val length = din.readInt()
        if (length <= 0) return "unknown error"
        val bytes = ByteArray(length)
        din.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        socket = null
        input = null
        output = null
        Log.i("RfbClient", "socket closed")
    }
}
