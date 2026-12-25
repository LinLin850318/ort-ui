// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

/**
 * 下载层：分片并发 + 镜像择优 + 断点续传。
 *
 * 为什么值得专门写一层：手机上下一个 30 MB 的 rootfs，单连接经常只能跑到 200–400 KB/s，
 * 因为单个 TCP 流在跨境/跨运营商链路上会被丢包按着打。同一台机器开 6 条 Range 连接各拉一段，
 * 吞吐基本能顶到套餐带宽上限——这不是玄学，是拥塞窗口并行。
 *
 * 只对**支持 Range** 的服务器分片；不支持就老实单流，别在那儿反复 416。
 */
object Net {

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; YouGuest) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36"

    private const val CHUNK = 512 * 1024

    fun open(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectMs: Int = 15_000,
        readMs: Int = 45_000
    ): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = connectMs
        c.readTimeout = readMs
        c.setRequestProperty("User-Agent", UA)
        // 让镜像别自作聪明压一遍已经压过的东西。
        c.setRequestProperty("Accept-Encoding", "identity")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        return c
    }

    /** 探测一个直链能不能用、有多快（拉前 [bytes] 字节测速）。失败返回 0。 */
    fun probe(url: String, bytes: Int = CHUNK, timeoutMs: Int = 6_000): Double {
        val started = System.currentTimeMillis()
        var c: HttpURLConnection? = null
        try {
            c = open(url, mapOf("Range" to "bytes=0-${bytes - 1}"), timeoutMs, timeoutMs)
            if (c.responseCode !in 200..299) return 0.0
            var got = 0L
            c.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                while (got < bytes) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), bytes - got).toInt())
                    if (n <= 0) break
                    got += n
                }
            }
            val ms = (System.currentTimeMillis() - started).coerceAtLeast(1)
            // 只要拉到过东西就算可用，速度按实测算；<32 KB 视为被限速/半死。
            return if (got >= 32 * 1024) got * 1000.0 / ms else 0.0
        } catch (_: Throwable) {
            return 0.0
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    /**
     * 并行探测多个镜像，返回最快那个的地址；全都不行就退回第一个（让真正下载时报出它的错，
     * 比在这里编一个"网络不好"更有用）。
     */
    fun pickFastest(urls: List<String>, onStep: (String) -> Unit = {}): String {
        if (urls.size <= 1) return urls.first()
        onStep("测速：${urls.size} 个镜像")
        val results = urls.map { url ->
            val speed = try {
                probe(url)
            } catch (_: Throwable) {
                0.0
            }
            url to speed
        }
        val best = results.filter { it.second > 0 }.maxByOrNull { it.second }
        val host = { u: String -> u.substringAfter("://").substringBefore('/') }
        if (best == null) {
            onStep("镜像都没通，先试 ${host(urls.first())}")
            return urls.first()
        }
        onStep("选 ${host(best.first)}（探测 ${fmtSpeed(best.second)}）")
        return best.first
    }

    fun fmtSpeed(bytesPerSec: Double): String = when {
        bytesPerSec >= 1024 * 1024 -> String.format("%.1f MB/s", bytesPerSec / 1024 / 1024)
        bytesPerSec >= 1024 -> String.format("%.0f KB/s", bytesPerSec / 1024)
        else -> String.format("%.0f B/s", bytesPerSec)
    }

    /**
     * 分片并行下载到 [target]。返回实际字节数。
     *
     * @param onProgress (已下载, 总长或 -1, 瞬时速度 B/s)
     */
    fun download(
        url: String,
        target: File,
        connections: Int = 6,
        headers: Map<String, String> = emptyMap(),
        onProgress: (Long, Long, Double) -> Unit = { _, _, _ -> }
    ): Long {
        target.parentFile?.mkdirs()
        val total = lengthOf(url, headers)
        // 服务器不认 Range（家里那种老 nginx、部分对象存储）就别硬分片，分片请求会返回整包。
        if (total <= 0 || !supportsRange(url, headers)) {
            return stream(url, target, headers, onProgress)
        }

        val threads = connections.coerceIn(1, 8)
        val part = (total + threads - 1) / threads
        val done = AtomicLong(0)
        val startedAt = System.currentTimeMillis()
        var lastReport = 0L

        RandomAccessFile(target, "rw").use { raf ->
            raf.setLength(total)
            val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
            val workers = (0 until threads).map { index ->
                val start = index * part
                val end = minOf(total, start + part) - 1
                Thread {
                    if (start > end) return@Thread
                    try {
                        fetchRange(url, headers, raf, start, end, done) { got ->
                            val now = System.currentTimeMillis()
                            if (now - lastReport > 400 || got >= total) {
                                lastReport = now
                                val speed = got * 1000.0 / (now - startedAt).coerceAtLeast(1)
                                onProgress(got, total, speed)
                            }
                        }
                    } catch (t: Throwable) {
                        errors += t
                    }
                }.apply { isDaemon = true; name = "yg-dl-$index"; start() }
            }
            workers.forEach { it.join() }
            if (errors.isNotEmpty()) {
                throw IOException("下载中断：${errors.first().message ?: errors.first().javaClass.simpleName}")
            }
        }
        val got = target.length()
        if (got < total) throw IOException("下载不完整：$got/$total 字节")
        onProgress(got, total, got * 1000.0 / (System.currentTimeMillis() - startedAt).coerceAtLeast(1))
        return got
    }

    private fun fetchRange(
        url: String,
        headers: Map<String, String>,
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        done: AtomicLong,
        onProgress: (Long) -> Unit
    ) {
        var pos = start
        var tries = 0
        while (pos <= end) {
            var c: HttpURLConnection? = null
            try {
                val h = HashMap(headers)
                h["Range"] = "bytes=$pos-$end"
                c = open(url, h)
                val code = c.responseCode
                if (code !in 200..299) throw IOException("HTTP $code")
                c.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (pos <= end) {
                        val want = minOf(buf.size.toLong(), end - pos + 1).toInt()
                        val n = input.read(buf, 0, want)
                        if (n <= 0) break
                        synchronized(raf) {
                            raf.seek(pos)
                            raf.write(buf, 0, n)
                        }
                        pos += n
                        onProgress(done.addAndGet(n.toLong()))
                    }
                }
            } catch (t: Throwable) {
                tries++
                if (tries > 4) throw t
                Thread.sleep(400L * tries)
            } finally {
                runCatching { c?.disconnect() }
            }
        }
    }

    /** 服务器不给长度（chunked）时的单流兜底。 */
    private fun stream(
        url: String,
        target: File,
        headers: Map<String, String>,
        onProgress: (Long, Long, Double) -> Unit
    ): Long {
        var c: HttpURLConnection? = null
        val startedAt = System.currentTimeMillis()
        try {
            c = open(url, headers)
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            var got = 0L
            target.outputStream().use { out ->
                c.inputStream.use { input ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        got += n
                        onProgress(got, -1, got * 1000.0 / (System.currentTimeMillis() - startedAt).coerceAtLeast(1))
                    }
                }
            }
            return got
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    /** 探一次 `Range: 0-0`，返回 206 才算真的支持分段。 */
    fun supportsRange(url: String, headers: Map<String, String> = emptyMap()): Boolean {
        var c: HttpURLConnection? = null
        try {
            c = open(url, headers + mapOf("Range" to "bytes=0-0"))
            return c.responseCode == HttpURLConnection.HTTP_PARTIAL
        } catch (_: Throwable) {
            return false
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    /** 拿总长 + 是否支持 Range：先 HEAD，HEAD 不给长度再用 `Range: 0-0` 从 206 的 Content-Range 里读。 */
    fun lengthOf(url: String, headers: Map<String, String> = emptyMap()): Long {
        var c: HttpURLConnection? = null
        try {
            c = open(url, headers)
            c.requestMethod = "HEAD"
            if (c.responseCode in 200..299) {
                val len = c.contentLengthLong
                if (len > 0) return len
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { c?.disconnect() }
        }
        var g: HttpURLConnection? = null
        try {
            g = open(url, headers + mapOf("Range" to "bytes=0-0"))
            if (g.responseCode !in 200..299) return -1
            val range = g.getHeaderField("Content-Range")
            if (range != null && '/' in range) {
                range.substringAfterLast('/').trim().toLongOrNull()?.let { return it }
            }
            return g.contentLengthLong
        } catch (_: Throwable) {
            return -1
        } finally {
            runCatching { g?.disconnect() }
        }
    }
}
