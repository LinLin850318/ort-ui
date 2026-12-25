// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

/**
 * 下载层：分片并发 + 镜像择优 + 断点续传 + 完整性校验。
 *
 * 为什么值得专门写一层：手机上下一个 30 MB 的 rootfs，单连接经常只能跑到 200–400 KB/s，
 * 因为单个 TCP 流在跨境/跨运营商链路上会被丢包按着打。同一台机器开 6 条 Range 连接各拉一段，
 * 吞吐基本能顶到套餐带宽上限——这不是玄学，是拥塞窗口并行。
 *
 * 三个必须守住的纪律（都踩过）：
 * 1. 只有真回 206 才按"分段"处理。有的 CDN 前面一层把 Range 吃掉、把 200 整包吐回来，
 *    照分段写法写盘会得到"长度对、内容错"的文件，解包时表现成
 *    `Unexpected end of ZLIB input stream`。
 * 2. 下完必须验：gz 包整体走一遍解压（CRC 由 GZIPInputStream 报），校验不过就当这张
 *    镜像坏了，换下一个，而不是把坏包留在缓存里反复解。
 * 3. 坏缓存必须清。以前只在解包成功后删缓存，于是"上一版下坏了"会一直复用到天荒地老。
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
     *
     * 0.0.7 改成并行：以前串行探 5 个镜像 × 最坏 12 秒 = 界面上「测速」卡一分钟，
     * 用户看到的就是"点了安装一直没动静"。
     */
    fun pickFastest(urls: List<String>, onStep: (String) -> Unit = {}): String {
        if (urls.size <= 1) return urls.first()
        onStep("并行测速：${urls.size} 个镜像")
        val results = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Double>>())
        val threads = urls.map { url ->
            Thread {
                val speed = runCatching { probe(url, bytes = 64 * 1024, timeoutMs = 3_000) }
                    .getOrDefault(0.0)
                results += url to speed
            }.apply { isDaemon = true; name = "yg-probe"; start() }
        }
        threads.forEach { runCatching { it.join(4_500) } }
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
        onStage: (String) -> Unit = {},
        onProgress: (Long, Long, Double) -> Unit = { _, _, _ -> }
    ): Long {
        target.parentFile?.mkdirs()
        onStage("问服务器要文件大小…")
        // 探测用短超时：一个不回话的镜像不该让界面卡 45 秒 ×2（那就是"一直下载中"的来源）。
        val total = lengthOf(url, headers, 8_000)
        if (total <= 0 || connections <= 1) {
            onStage("单流下载（服务器没给长度）")
            return stream(url, target, headers, onProgress)
        }
        onStage("试探分段支持…")
        if (!supportsRange(url, headers, 8_000)) {
            onStage("服务器不分段，改单流")
            return stream(url, target, headers, onProgress)
        }

        val threads = connections.coerceIn(1, 8)
        val part = (total + threads - 1) / threads
        val done = AtomicLong(0)
        val lastByteAt = AtomicLong(System.currentTimeMillis())
        val startedAt = System.currentTimeMillis()
        // 熔断：60 秒一个字节都没进，就把连接全部掐掉、如实报"停滞"。
        // 没有这条，遇到"服务器收下请求但不吐数据"的镜像，界面会永远停在"下载中"——
        // 用户上一版反馈里的那一屏就是它。
        val stallLimitMs = 60_000L
        val conns = java.util.Collections.synchronizedList(mutableListOf<HttpURLConnection>())
        val stalled = java.util.concurrent.atomic.AtomicBoolean(false)
        onStage("分 $threads 段并行下载")

        // 心跳：服务器忽然不回数据时，界面上的数字就不动了。每 2 秒推一次（速度 0 表示
        // "这段时间没收到任何字节"），让用户看得见"卡在哪"而不是"卡住了"。
        val beat = Thread {
            while (!Thread.currentThread().isInterrupted) {
                runCatching { Thread.sleep(2_000) }.getOrNull() ?: break
                val now = System.currentTimeMillis()
                val got = done.get()
                val idle = now - lastByteAt.get()
                val stale = idle > 9_000
                val elapsed = (now - startedAt).coerceAtLeast(1)
                onProgress(got, total, if (stale) 0.0 else got * 1000.0 / elapsed)
                if (idle > stallLimitMs && !stalled.getAndSet(true)) {
                    // disconnect 会让正在 read 的线程立刻抛异常，worker 随后把错误带回来。
                    runCatching { conns.toList().forEach { runCatching { it.disconnect() } } }
                }
            }
        }.apply { isDaemon = true; name = "yg-dl-beat"; start() }

        try {
            RandomAccessFile(target, "rw").use { raf ->
                raf.setLength(total)
                val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
                val workers = (0 until threads).map { index ->
                    val start = index * part
                    val end = minOf(total, start + part) - 1
                    Thread {
                        if (start > end) return@Thread
                        try {
                            fetchRange(url, headers, raf, start, end, done, lastByteAt, conns) { got ->
                                val now = System.currentTimeMillis()
                                val speed = got * 1000.0 / (now - startedAt).coerceAtLeast(1)
                                onProgress(got, total, speed)
                            }
                        } catch (t: Throwable) {
                            errors += t
                        }
                    }.apply { isDaemon = true; name = "yg-dl-$index"; start() }
                }
                workers.forEach { it.join() }
                if (stalled.get()) {
                    throw IOException(
                        "下载停滞：${stallLimitMs / 1000} 秒没有新数据（已收 ${done.get() / 1048576} MB / ${total / 1048576} MB），换下一个镜像"
                    )
                }
                if (errors.isNotEmpty()) {
                    // 只要有一个分片被"服务器无视 Range"顶掉，整包数据都不可信 → 整包重下。
                    errors.filterIsInstance<RangeIgnored>().firstOrNull()?.let { throw it }
                    throw IOException("下载中断：${errors.first().message ?: errors.first().javaClass.simpleName}")
                }
            }
        } catch (ignored: RangeIgnored) {
            beat.interrupt()
            onStage("服务器无视分段，整包单流重下")
            target.delete()
            return stream(url, target, headers, onProgress)
        } finally {
            beat.interrupt()
        }

        val got = target.length()
        if (got < total) throw IOException("下载不完整：$got/$total 字节")
        onProgress(got, total, got * 1000.0 / (System.currentTimeMillis() - startedAt).coerceAtLeast(1))
        return got
    }

    /** 服务器无视 Range（回 200 而不是 206）：不是失败，是"换个方式下"。 */
    private class RangeIgnored(msg: String) : IOException(msg)

    private fun fetchRange(
        url: String,
        headers: Map<String, String>,
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        done: AtomicLong,
        lastByteAt: AtomicLong,
        conns: MutableList<HttpURLConnection>,
        onProgress: (Long) -> Unit
    ) {
        var pos = start
        var tries = 0
        while (pos <= end) {
            var c: HttpURLConnection? = null
            var gained = 0L
            try {
                val h = HashMap(headers)
                h["Range"] = "bytes=$pos-$end"
                // 20 秒没数据就断掉重连：默认 45 秒会把"服务器半死"拖成"一直下载中"。
                c = open(url, h, readMs = 20_000)
                conns += c
                val code = c.responseCode
                if (code == HttpURLConnection.HTTP_OK) {
                    // 整包回来了：绝不能往 pos 这个偏移写。
                    throw RangeIgnored("$url 无视 Range（HTTP 200）")
                }
                if (code != HttpURLConnection.HTTP_PARTIAL) throw IOException("HTTP $code")
                // 再核一次起点：有些代理会"礼尚往来"地回 206 + 错误的 Content-Range。
                val range = c.getHeaderField("Content-Range")
                if (range != null && !range.contains("bytes $pos-", ignoreCase = true) &&
                    !range.contains("bytes $pos/", ignoreCase = true)
                ) {
                    throw RangeIgnored("$url 的 Content-Range 与请求不符（$range）")
                }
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
                        gained += n
                        lastByteAt.set(System.currentTimeMillis())
                        onProgress(done.addAndGet(n.toLong()))
                    }
                }
            } catch (t: Throwable) {
                if (t is RangeIgnored) throw t
                tries++
                if (tries > 4) throw t
                Thread.sleep(400L * tries)
            } finally {
                runCatching { c?.let { conns.remove(it) } }
                runCatching { c?.disconnect() }
            }
            // 连接"正常结束"但一个字节都没拿到（服务器提前掐断 body）：这不算成功，
            // 也得计入重试，否则 while(pos <= end) 会拿着同一个位置无限重连 —— 就是
            // 界面上"一直下载中"却永远不动的那个死循环。
            if (gained == 0L) {
                tries++
                if (tries > 4) throw IOException("偏移 $pos 处服务器一直不回数据")
                Thread.sleep(400L * tries)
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
            val expect = c.contentLengthLong
            var got = 0L
            target.outputStream().use { out ->
                c.inputStream.use { input ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        got += n
                        onProgress(got, expect, got * 1000.0 / (System.currentTimeMillis() - startedAt).coerceAtLeast(1))
                    }
                }
            }
            if (expect > 0 && got != expect) {
                throw IOException("下载不完整：$got/$expect 字节")
            }
            return got
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    /** 探一次 `Range: 0-0`，返回 206 才算真的支持分段。 */
    fun supportsRange(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 6_000
    ): Boolean {
        var c: HttpURLConnection? = null
        try {
            c = open(url, headers + mapOf("Range" to "bytes=0-0"), timeoutMs, timeoutMs)
            return c.responseCode == HttpURLConnection.HTTP_PARTIAL
        } catch (_: Throwable) {
            return false
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    /** 拿总长 + 是否支持 Range：先 HEAD，HEAD 不给长度再用 `Range: 0-0` 从 206 的 Content-Range 里读。 */
    fun lengthOf(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 8_000): Long {
        var c: HttpURLConnection? = null
        try {
            c = open(url, headers, timeoutMs, timeoutMs)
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
            g = open(url, headers + mapOf("Range" to "bytes=0-0"), timeoutMs, timeoutMs)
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

    /**
     * 把 gz 包整体解一遍，什么都不写盘：只为让 GZIPInputStream 校验 CRC 与长度。
     * 返回 null 表示包是好的；否则是失败原因（缺尾、CRC 错、不是 gz）。
     *
     * 这是"解包报 Unexpected end of ZLIB input stream"的止血点：坏包在这里就被拦下，
     * 不会再进到解包、安装、然后变成一个"装了但什么都跑不了"的系统。
     */
    fun verifyGzip(file: File): String? = runCatching {
        if (!file.isFile) return "文件不存在"
        if (file.length() < 1024) return "文件太小（${file.length()} 字节）"
        var total = 0L
        file.inputStream().use { raw ->
            GZIPInputStream(raw, 256 * 1024).use { gz ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = gz.read(buf)
                    if (n <= 0) break
                    total += n
                }
            }
        }
        if (total < 512L * 1024) "解压后只有 ${total / 1024} KB，不像一套系统" else null
    }.getOrElse { t ->
        when (t) {
            is java.util.zip.ZipException -> "包被截断或损坏（${t.message}）"
            is java.io.EOFException -> "包被截断（提前结束）"
            else -> t.message ?: t.javaClass.simpleName
        }
    }
}
