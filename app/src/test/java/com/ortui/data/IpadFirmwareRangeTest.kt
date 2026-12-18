package com.ortui.data

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

/**
 * 设备树下载最常见的一种坏包：服务器忽略 Range、回整包 200，旧代码从 0 开始读，
 * 写出来的文件长度对、内容错，iDroid 报「不是 IM4P」。这里用一个本地 HTTP 服务把
 * 206 与 200 两种情形都跑一遍。
 */
class IpadFirmwareRangeTest {

    private lateinit var server: HttpServer
    private val payload = ByteArray(4096) { (it % 251).toByte() }
    private var honorRange = true

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/tree.im4p") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            if (honorRange && range != null) {
                val spec = range.removePrefix("bytes=").split('-')
                val start = spec[0].toLong()
                val end = spec[1].toLong().coerceAtMost(payload.size - 1L)
                val slice = payload.copyOfRange(start.toInt(), end.toInt() + 1)
                exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
                exchange.sendResponseHeaders(206, slice.size.toLong())
                exchange.responseBody.use { it.write(slice) }
            } else {
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
        }
        server.start()
    }

    @After
    fun stop() = server.stop(0)

    private fun url() = "http://127.0.0.1:${server.address.port}/tree.im4p"

    @Test
    fun `range honored returns exact slice`() {
        honorRange = true
        val got = IpadFirmware.fetch(url(), 1024, 2047)
        assertEquals(1024, got!!.first.size)
        assertEquals(4096L, got.second)
        assertEquals(payload[1024], got.first[0])
        assertEquals(payload[2047], got.first[1023])
    }

    @Test
    fun `server ignoring range is skipped instead of returning the head`() {
        honorRange = false
        val got = IpadFirmware.fetch(url(), 1024, 2047)
        assertEquals(1024, got!!.first.size)
        assertEquals(payload[1024], got.first[0])
        assertEquals(payload[2047], got.first[1023])
    }

    @Test
    fun `range past end of body fails instead of short reading`() {
        honorRange = false
        assertNull(IpadFirmware.fetch(url(), 4000, 5000))
    }
}