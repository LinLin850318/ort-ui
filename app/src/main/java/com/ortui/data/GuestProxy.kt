// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一个只在本机回环上的 HTTP/HTTPS 代理，作为 iOS 的"网卡"。
 *
 * iDroid 的内核没有 `--net`：guest 与宿主共享网络命名空间，所以 socket 是通的，
 * 但 configd 没有接口可挂，Wi-Fi 开关永远打不开，走 CFNetwork 的应用也就没有
 * "已连接"状态可依。这里补的是那一层：监听 127.0.0.1 的代理端口，写进 guest 的
 * SystemConfiguration，iOS 便有一个可用的网络服务，应用的 HTTP/HTTPS 全部经它出去。
 *
 * 只做转发，不解析内容：CONNECT 原样打洞，普通请求改写成 origin-form 后转发。
 */
object GuestProxy {

    @Volatile private var server: ServerSocket? = null
    @Volatile var port: Int = 0
        private set

    private val live = AtomicInteger(0)

    /** 连接数上限：iDroid 里跑的是整个 iOS，不能让它把 fd 用完。 */
    private const val MAX_CONNECTIONS = 48

    fun running(): Boolean = server?.isClosed == false

    @Synchronized
    fun start(): Int {
        if (running()) return port
        val socket = runCatching { ServerSocket(0, 64, java.net.InetAddress.getByName("127.0.0.1")) }
            .getOrNull() ?: return 0
        server = socket
        port = socket.localPort
        Thread({
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                if (live.get() >= MAX_CONNECTIONS) {
                    runCatching { client.close() }
                    continue
                }
                live.incrementAndGet()
                Thread({ serve(client) }, "guest-proxy").apply { isDaemon = true }.start()
            }
        }, "guest-proxy-accept").apply { isDaemon = true }.start()
        return port
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        port = 0
    }

    private fun serve(client: Socket) {
        try {
            client.tcpNoDelay = true
            client.soTimeout = 15_000
            val input = client.getInputStream()
            val head = readHeader(input) ?: return
            val lines = head.split("\r\n")
            val first = lines.firstOrNull()?.split(' ') ?: return
            if (first.size < 2) return
            val method = first[0].uppercase(Locale.US)
            val target = first[1]

            if (method == "CONNECT") {
                val (host, port) = splitHostPort(target, 443) ?: return
                val upstream = runCatching { Socket().apply { connect(InetSocketAddress(host, port), 12_000) } }
                    .getOrNull() ?: return
                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                client.soTimeout = 0
                upstream.soTimeout = 0
                pump(client, upstream)
                return
            }

            // 普通请求：absolute-form -> origin-form，Host 从 URL 里补。
            val url = target
            if (!url.startsWith("http://", true)) return
            val rest = url.substring(7)
            val slash = rest.indexOf('/')
            val authority = if (slash >= 0) rest.substring(0, slash) else rest
            val path = if (slash >= 0) rest.substring(slash) else "/"
            val (host, port) = splitHostPort(authority, 80) ?: return

            val upstream = runCatching { Socket().apply { connect(InetSocketAddress(host, port), 12_000) } }
                .getOrNull() ?: return
            val out = upstream.getOutputStream()
            val builder = StringBuilder()
            builder.append(first[0]).append(' ').append(path).append(" HTTP/1.1\r\n")
            var hasHost = false
            for (line in lines.drop(1)) {
                if (line.isEmpty()) continue
                if (line.lowercase(Locale.US).startsWith("proxy-connection")) continue
                if (line.lowercase(Locale.US).startsWith("host:")) hasHost = true
                builder.append(line).append("\r\n")
            }
            if (!hasHost) builder.append("Host: ").append(authority).append("\r\n")
            builder.append("Connection: close\r\n\r\n")
            out.write(builder.toString().toByteArray())
            out.flush()
            client.soTimeout = 0
            upstream.soTimeout = 0
            pump(client, upstream)
        } catch (_: Exception) {
            runCatching { client.close() }
        } finally {
            live.decrementAndGet()
            runCatching { client.close() }
        }
    }

    private fun pump(client: Socket, upstream: Socket) {
        val up = Thread({
            runCatching {
                copy(client.getInputStream(), upstream.getOutputStream())
            }
            runCatching { upstream.shutdownOutput() }
        }, "guest-proxy-up").apply { isDaemon = true }
        up.start()
        runCatching { copy(upstream.getInputStream(), client.getOutputStream()) }
        runCatching { up.join(15_000) }
        runCatching { upstream.close() }
        runCatching { client.close() }
    }

    private fun copy(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val n = from.read(buffer)
            if (n <= 0) break
            to.write(buffer, 0, n)
            to.flush()
        }
    }

    private fun readHeader(input: InputStream): String? {
        val out = StringBuilder()
        var last4 = 0
        while (out.length < 32 * 1024) {
            val b = input.read()
            if (b < 0) return out.toString().ifEmpty { null }
            out.append(b.toChar())
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) return out.toString()
        }
        return out.toString()
    }

    private fun splitHostPort(value: String, fallback: Int): Pair<String, Int>? {
        if (value.isBlank()) return null
        val host: String
        val port: Int
        if (value.startsWith("[")) {
            val end = value.indexOf(']')
            if (end < 0) return null
            host = value.substring(1, end)
            port = value.substring(end + 1).removePrefix(":").toIntOrNull() ?: fallback
        } else if (value.count { it == ':' } == 1) {
            host = value.substringBefore(':')
            port = value.substringAfter(':').toIntOrNull() ?: fallback
        } else {
            host = value
            port = fallback
        }
        return if (host.isBlank()) null else host to port
    }
}