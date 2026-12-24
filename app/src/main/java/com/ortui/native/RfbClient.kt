// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.max
import kotlin.math.min

/**
 * 自研 RFB（VNC 协议）客户端：客机的画面从这里进到手机的屏幕上，手机的触摸和键盘从这里
 * 回到客机。
 *
 * 为什么自己写：现成的 VNC 客户端要么带一整套我们不想要的 UI，要么是 AGPL/GPL 的整包，
 * 要么只能看不能控。协议本身不复杂——握手、请求画面、收矩形、发指针与按键，够用就好，
 * 所以这里只实现真正需要的部分：
 *
 * - 安全类型：None（x11vnc 以 `-nopw` 在 loopback 上跑，外面根本连不到）
 * - 像素格式：32bpp / depth 24 / 小端，红在 16 位、绿 8 位、蓝 0 位，直接就是 ARGB_8888
 * - 编码：ZRLE（zlib + tile RLE，桌面这种大块纯色/渐变的画面能省一个数量级的流量）、
 *   Raw、Hextile、CopyRect、DesktopSize
 * - 双向剪贴板：ClientCutText / ServerCutText
 *
 * 服务端被要求只用这几种编码（启动脚本里 `-encodings zrle,hextile,copyrect,raw`），
 * 所以不存在"收到不认识的编码然后花屏"这种情况。ZRLE 的压缩流是有状态的，越界矩形
 * 也必须真解一遍再丢，不能像 Raw 那样按字节跳过——跳过就会把后面的流读错位。
 */
class RfbClient(
    private val host: String = "127.0.0.1",
    private val port: Int = 5900,
    /** 是否尝试 ContinuousUpdates（服务端有变化就推，不用每帧一问一答）。 */
    private val lowLatency: Boolean = true
) {

    sealed interface State {
        data object Idle : State
        data object Connecting : State
        data class Live(val width: Int, val height: Int, val name: String) : State
        data class Failed(val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** 每画完一帧自增，界面拿它当重绘信号。 */
    private val _frame = MutableStateFlow(0)
    val frame: StateFlow<Int> = _frame.asStateFlow()

    @Volatile
    var bitmap: Bitmap? = null
        private set

    /** 客机剪贴板有内容时回调（在读取线程上，调用方自己切线程）。 */
    @Volatile
    var onServerCut: ((String) -> Unit)? = null

    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var reader: Thread? = null
    private var zlib: java.util.zip.Inflater? = null
    private var pixels: IntArray = IntArray(0)
    private var width = 0
    private var height = 0
    private var running = false
    /** 服务端是否已经进入连续推送模式；进了就不再发 FramebufferUpdateRequest。 */
    private var continuous = false
    private var triedContinuous = false
    /** 最近一次收到画面更新的时刻，看门狗用它判断"连续推送是不是真的在工作"。 */
    @Volatile private var lastUpdateAt = System.currentTimeMillis()

    // 统计（界面上显示用，也方便判断到底卡在哪一步）
    @Volatile var bytesIn: Long = 0L
        private set
    @Volatile var updates: Int = 0
        private set

    /** 曾经连上过（拿到过画面）。只有这种连接断线才值得自动重试，初次连不上就照实报错。 */
    @Volatile private var everLive = false
    @Volatile var reconnects: Int = 0
        private set

    // 时延采样：最近 64 帧。wait = 发出请求到收到第一字节；paint = 读到像素到真的画进 Bitmap。
    // 两个数分开看才有意义：wait 大是服务端/网络的事，paint 大才是我们解码的锅。
    private var dirtySum = 0L
    private var dirtyCnt = 0

    @Volatile private var _dirtyPermille = 0
    /** 最近一帧真正变化的面积占比（千分比）。 */
    val dirtyPermille: Int get() = _dirtyPermille

    /** 平均脏区占比（千分比），用它判断编码策略是不是选错了。 */
    val dirtyAvg: Int get() = if (dirtyCnt == 0) 0 else (dirtySum / dirtyCnt).toInt()

    private val waitRing = IntArray(64)
    private val paintRing = IntArray(64)
    private var waitIdx = 0
    private var paintIdx = 0
    private var waitCnt = 0
    private var paintCnt = 0
    @Volatile private var requestedAt = 0L

    /** 中位时延（毫秒），样本不足时返回 0。 */
    val waitP50: Int get() = percentile(waitRing, waitCnt, 50)
    val waitP95: Int get() = percentile(waitRing, waitCnt, 95)
    val paintP50: Int get() = percentile(paintRing, paintCnt, 50)
    val paintP95: Int get() = percentile(paintRing, paintCnt, 95)
    val samples: Int get() = paintCnt

    private fun record(ring: IntArray, count: Int, value: Int): Int {
        ring[count % ring.size] = value
        return count + 1
    }

    private fun percentile(ring: IntArray, count: Int, p: Int): Int {
        if (count <= 0) return 0
        val n = min(count, ring.size)
        val copy = IntArray(n) { ring[(count - n + it) % ring.size] }
        copy.sort()
        return copy[((n - 1) * p / 100).coerceIn(0, n - 1)]
    }

    /** 给界面的一行字：画面要多久才看得见。 */
    fun latencyText(): String =
        if (samples == 0) "还没测到"
        else "等待 ${waitP50}ms / 绘制 ${paintP50}ms（p95 ${paintP50 + (paintP95 - paintP50)}ms，${samples} 帧）"

    fun connect() {
        if (running) return
        running = true
        _state.value = State.Connecting
        reader = Thread({ runLoop() }, "rfb-reader").apply { isDaemon = true; start() }
    }

    fun close() {
        running = false
        runCatching { socket?.close() }
        socket = null
        out = null
        // zlib 状态是跟着连接走的，断开就得扔掉，否则下一条连接的第一帧会解错。
        runCatching { zlib?.end() }
        zlib = null
        continuous = false
        triedContinuous = false
        _state.value = State.Idle
    }

    private fun runLoop() {
        var wantContinuous = lowLatency
        while (running) {
            val failure = runCatching { session(wantContinuous) }.exceptionOrNull()
            if (!running) return
            if (failure == null) return
            // 刚连上就断，而且是在发了 EnableContinuousUpdates 之后：多半是服务端不认识这条消息
            // （libvncserver 对未知客户端消息的处理就是直接关连接）。降级成"一问一答"重连一次，
            // 用户看到的是"画面短暂重连"，不是"服务端断开"。
            if (wantContinuous && continuous) {
                wantContinuous = false
                continuous = false
                triedContinuous = false
                runCatching { socket?.close() }
                socket = null
                out = null
                continue
            }
            val reason = when (failure) {
                is EOFException -> "服务端断开"
                else -> failure.message ?: failure.javaClass.simpleName
            }
            // 画面本来是通的，掉线多半是 x11vnc 被系统或客机脚本重启了。静默重连三次，
            // 界面上只是"连接中"闪一下，免得用户正在拖窗口时被迫点一次「重连」。
            if (everLive && reconnects < 3 && running) {
                reconnects++
                _state.value = State.Connecting
                runCatching { socket?.close() }
                socket = null
                out = null
                Thread.sleep(400L * reconnects)
                continue
            }
            fail(reason)
            return
        }
    }

    /** 一条连接从握手到断开。失败时抛异常，由 [runLoop] 决定是降级重连还是报错。 */
    private fun session(wantContinuous: Boolean) {
        runCatching { zlib?.end() }
        zlib = java.util.zip.Inflater()
        continuous = false
        triedContinuous = false
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), 4000)
        socket = s
        val input = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
        val output = BufferedOutputStream(s.getOutputStream(), 16 * 1024)
        out = output

        handshake(input, output)
        releaseHeldKeys(output)

        // 我们要的像素格式：32 位、三原色各 8 位、小端，落进 ARGB_8888 不用再转。
        val pf = ByteArray(16)
        pf[0] = 32                           // bits-per-pixel
        pf[1] = 24                           // depth
        pf[2] = 0                            // big-endian
        pf[3] = 1                            // true-colour
        pf[4] = 0; pf[5] = 0xFF.toByte()      // red-max   255（u16 大端）
        pf[6] = 0; pf[7] = 0xFF.toByte()      // green-max 255
        pf[8] = 0; pf[9] = 0xFF.toByte()      // blue-max  255
        pf[10] = 16                          // red-shift
        pf[11] = 8                           // green-shift
        pf[12] = 0                           // blue-shift
        synchronized(output) {
            output.write(byteArrayOf(0, 0, 0, 0))   // SetPixelFormat
            output.write(pf)
            output.flush()
            // SetEncodings：ZRLE(16)、CopyRect(1)、Hextile(5)、Raw(0)、DesktopSize(-223)，
            // 低延迟模式再带上 ContinuousUpdates(-313)：服务端就不再等我们问，画面一变就推。
            writeEncodings(output, wantContinuous)
        }
        requestUpdate(false)
        startWatchdog()

        while (running) {
            val type = input.readUnsignedByte()
            when (type) {
                0 -> readFramebufferUpdate(input)
                1 -> readColourMap(input)                // SetColourMapEntries
                2 -> Unit                              // Bell
                3 -> readServerCutText(input)
                // EndOfContinuousUpdates：服务端说"我不推了"，老老实实退回一问一答。
                150 -> {
                    continuous = false
                    requestUpdate(true)
                }
                // ServerFence：必须回一条 ClientFence，否则服务端会一直等（拖动会卡住）。
                248 -> replyFence(input)
                else -> throw IllegalStateException("未知消息类型 $type")
            }
        }
    }

    /**
     * 连续推送的保命绳。
     *
     * 服务端接受了 -313 也未必真的推（有的版本只在有输入时才刷新），这时画面会停在最后一帧，
     * 表现成"点了没反应、过一会儿才动"。看门狗发现 2.5 秒没有任何更新就补一条普通请求；
     * 连着两次还不动，就认定这条路走不通，退回全程一问一答。
     */
    private fun startWatchdog() {
        val t = Thread(Runnable {
            var misses = 0
            while (running) {
                Thread.sleep(700)
                if (!continuous) { misses = 0; continue }
                val idle = System.currentTimeMillis() - lastUpdateAt
                if (idle < 2500) { misses = 0; continue }
                misses++
                if (misses >= 2) {
                    continuous = false
                    break
                }
                requestUpdate(false)
            }
        }, "rfb-watchdog")
        t.isDaemon = true
        t.start()
    }

    private fun handshake(input: DataInputStream, output: OutputStream) {
        val version = ByteArray(12)
        readExactly(input, version)
        val text = String(version, Charsets.US_ASCII).trim()
        synchronized(output) {
            // 无论对面报什么版本，都按 3.8 走：3.3 的服务器见到 3.8 会自己降。
            output.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        if (text.startsWith("RFB 003.003")) {
            // 3.3：直接给一个 u32 安全类型。
            val type = input.readInt()
            if (type != 1) throw IllegalStateException("客机要求 VNC 密码（类型 $type），启动脚本应以 -nopw 运行")
        } else {
            val count = input.readUnsignedByte()
            val types = IntArray(count) { input.readUnsignedByte() }
            if (!types.contains(1)) {
                throw IllegalStateException("客机不接受无密码连接（可选类型 ${types.joinToString()}），检查 x11vnc 是否带 -nopw")
            }
            synchronized(output) {
                output.write(byteArrayOf(1))
                output.flush()
            }
            // 3.8 里选 None 之后，多数服务端仍会回一个 SecurityResult；也有不回的。
            // 用短超时探一下：读到就校验，读不到就当作老式行为继续，不能死等。
            val previous = socket?.soTimeout ?: 0
            runCatching { socket?.soTimeout = 1500 }
            val result = runCatching { input.readInt() }.getOrNull()
            runCatching { socket?.soTimeout = previous }
            if (result != null && result != 0) {
                throw IllegalStateException("安全握手被拒（$result）")
            }
        }
        synchronized(output) {
            output.write(byteArrayOf(1))   // ClientInit：shared = 1，不把别的查看者踢掉
            output.flush()
        }
        val w = input.readUnsignedShort()
        val h = input.readUnsignedShort()
        val pfBytes = ByteArray(16)
        readExactly(input, pfBytes)
        val nameLen = input.readInt()
        val nameBytes = ByteArray(nameLen.coerceIn(0, 1024))
        if (nameBytes.isNotEmpty()) readExactly(input, nameBytes)
        val name = String(nameBytes, Charsets.UTF_8)
        resize(w, h)
        everLive = true
        reconnects = 0
        _state.value = State.Live(w, h, name)
    }

    private fun resize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (w == width && h == height && bitmap != null) return
        width = w
        height = h
        pixels = IntArray(w * h) { 0xFF101418.toInt() }
        (_state.value as? State.Live)?.let { _state.value = it.copy(width = w, height = h) }
        bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap?.setPixels(pixels, 0, w, 0, 0, w, h)
        _frame.value++
    }

    /**
     * 编码顺序 = 服务端的优先级。ZRLE 省带宽但客户端要 inflate；Hextile 带宽大些、解起来几乎是 memcpy。
     * 手机 CPU 富余而链路窄时选前者，反过来选后者。
     */
    private var preferFastDecode = false
    private var adaptSwitches = 0

    val encodingName: String get() = if (preferFastDecode) "Hextile" else "ZRLE"

    private fun writeEncodings(output: OutputStream, wantContinuous: Boolean) {
        val encodings = if (preferFastDecode) mutableListOf(5, 1, 0, 16, -223)
        else mutableListOf(16, 1, 5, 0, -223)
        if (wantContinuous) encodings += -313
        output.write(byteArrayOf(2, 0, 0, encodings.size.toByte()))
        encodings.forEach { enc -> writeInt(output, enc) }
        output.flush()
    }

    /** 每 90 帧看一次：解码比等待还慢就换成好解的编码，反之换回省带宽的。 */
    private fun maybeAdaptEncoding() {
        if (paintCnt < 40 || adaptSwitches >= 4) return
        if (paintCnt % 90 != 0) return
        val w = waitP50
        val p = paintP50
        if (!preferFastDecode && p >= 14 && p >= w) {
            preferFastDecode = true
            adaptSwitches++
            renegotiate()
        } else if (preferFastDecode && p <= 6 && w >= 20) {
            preferFastDecode = false
            adaptSwitches++
            renegotiate()
        }
    }

    /** 往同一条连接上重发 SetEncodings；服务端下一次编码就按新优先级来。 */
    private fun renegotiate() {
        val output = out ?: return
        runCatching {
            synchronized(output) { writeEncodings(output, continuous) }
        }
    }

    /** 新连接上第一件事：把上一条连接遗留的"按住的键"全部抬起（服务端收到的是 key-up）。 */
    private fun releaseHeldKeys(output: OutputStream) {
        val keys = synchronized(heldKeys) { heldKeys.toList() }
        if (keys.isEmpty()) return
        synchronized(output) {
            runCatching {
                keys.forEach {
                    output.write(byteArrayOf(4, 0, 0, 0))
                    writeInt(output, it)
                }
                output.flush()
            }
        }
        heldKeys.clear()
    }

    private fun requestUpdate(incremental: Boolean) {
        val output = out ?: return
        requestedAt = System.currentTimeMillis()
        synchronized(output) {
            output.write(byteArrayOf(3))                 // FramebufferUpdateRequest
            output.write(byteArrayOf(if (incremental) 1 else 0))
            writeShort(output, 0); writeShort(output, 0)
            writeShort(output, width); writeShort(output, height)
            output.flush()
        }
    }

    /**
     * SetColourMapEntries：1 字节 pad、2 字节首色号、2 字节数量，然后每色 6 字节。
     * 早先只读了前 5 字节，剩下的色表会留在流里，后面每条消息都错位——典型的"花屏+断线"。
     */
    private fun readColourMap(input: DataInputStream) {
        input.readUnsignedByte()
        input.readUnsignedShort()
        val count = input.readUnsignedShort()
        if (count > 0) readExactly(input, ByteArray(count * 6))
    }

    private fun readFramebufferUpdate(input: DataInputStream) {
        val msgStart = System.currentTimeMillis()
        waitCnt = record(waitRing, waitCnt, (msgStart - requestedAt).toInt().coerceIn(0, 9999))
        requestedAt = 0L
        input.readUnsignedByte()                          // padding
        val rects = input.readUnsignedShort()
        var dx0 = width
        var dy0 = height
        var dx1 = -1
        var dy1 = -1
        repeat(rects) {
            val x = input.readUnsignedShort()
            val y = input.readUnsignedShort()
            val w = input.readUnsignedShort()
            val h = input.readUnsignedShort()
            val encoding = input.readInt()
            // 服务端在窗口改尺寸的一瞬间可能还按旧尺寸发矩形，越界就跳过而不是崩掉。
            val inside = x < width && y < height && w > 0 && h > 0
            if (!inside && encoding != -223) {
                skipRect(input, encoding, x, y, w, h)
                return@repeat
            }
            when (encoding) {
                0 -> readRaw(input, x, y, w, h)
                1 -> {
                    val sx = input.readUnsignedShort()
                    val sy = input.readUnsignedShort()
                    copyRect(x, y, w, h, sx, sy)
                }
                5 -> readHextile(input, x, y, w, h)
                16 -> readZrle(input, x, y, w, h)
                -223 -> {
                    if (w != width || h != height) {
                        resize(w, h)
                        requestUpdate(false)
                        return
                    }
                }
                else -> throw IllegalStateException("未请求的编码 $encoding")
            }
            if (w > 0 && h > 0) {
                dx0 = min(dx0, x); dy0 = min(dy0, y)
                dx1 = max(dx1, x + w - 1); dy1 = max(dy1, y + h - 1)
                // 只把这一块真变了的像素搬进 Bitmap：一屏散着十个小区块时，
                // 原先按外接矩形拷等于每次都拷接近整屏，白白多一次 5 MB 的读写。
                // 服务端偶尔会给出贴边的矩形，按位图边界裁一下，别让 setPixels 抛越界。
                val cw = min(w, width - x)
                val ch = min(h, height - y)
                if (cw > 0 && ch > 0) bitmap?.setPixels(pixels, y * width + x, width, x, y, cw, ch)
            }
        }
        updates++
        lastUpdateAt = System.currentTimeMillis()
        // 脏区比例：整块外接矩形 ÷ 全屏。它决定"这一帧到底值不值得整帧重画"。
        if (dx1 >= dx0 && dy1 >= dy0) {
            val dirty = (dx1 - dx0 + 1).toLong() * (dy1 - dy0 + 1)
            _dirtyPermille = (dirty * 1000 / (width.toLong() * height)).toInt()
            dirtySum += _dirtyPermille
            dirtyCnt++
        }
        paintCnt = record(paintRing, paintCnt, (System.currentTimeMillis() - msgStart).toInt().coerceIn(0, 9999))
        maybeAdaptEncoding()
        _frame.value++
        if (!continuous && !triedContinuous) {
            // 第一帧拿到之后再开连续推送：协议要求先有一次正常的取帧，某些服务端才认。
            triedContinuous = true
            enableContinuous()
        }
        if (!continuous) requestUpdate(true)
    }

    /** EnableContinuousUpdates：u8 类型 150、u8 开关、u16 x/y/w/h（全屏）。 */
    private fun enableContinuous() {
        val output = out ?: return
        if (width <= 0 || height <= 0) return
        synchronized(output) {
            runCatching {
                output.write(byteArrayOf(150.toByte(), 1))
                writeShort(output, 0); writeShort(output, 0)
                writeShort(output, width); writeShort(output, height)
                output.flush()
            }.onSuccess { continuous = true }
        }
    }

    /** ServerFence → 回 ClientFence（类型同为 248，语义按方向区分）。 */
    private fun replyFence(input: DataInputStream) {
        readExactly(input, ByteArray(3))            // padding
        val flags = input.readUnsignedByte()
        val length = input.readInt().coerceIn(0, 64)
        val payload = ByteArray(length)
        if (length > 0) readExactly(input, payload)
        val output = out ?: return
        synchronized(output) {
            runCatching {
                output.write(byteArrayOf(248.toByte(), 0, 0, 0, flags.toByte()))
                writeInt(output, payload.size)
                if (payload.isNotEmpty()) output.write(payload)
                output.flush()
            }
        }
    }

    /** 越界矩形的数据也要读掉，不然流就错位了；这些像素直接丢弃。 */
    private fun skipRect(input: DataInputStream, encoding: Int, x: Int, y: Int, w: Int, h: Int) {
        when (encoding) {
            0 -> readExactly(input, ByteArray(w * h * 4))
            1 -> readExactly(input, ByteArray(4))
            5 -> skipHextile(input, w, h)
            // ZRLE 的压缩流有状态，解出来再丢，不能按字节跳。
            16 -> readZrle(input, x, y, w, h)
            else -> throw IllegalStateException("越界且不认识的编码 $encoding")
        }
    }

    private fun skipHextile(input: DataInputStream, w: Int, h: Int) {
        var ty = 0
        while (ty < h) {
            val th = min(16, h - ty)
            var tx = 0
            while (tx < w) {
                val tw = min(16, w - tx)
                val sub = input.readUnsignedByte()
                if (sub and 0x01 != 0) {
                    readExactly(input, ByteArray(tw * th * 4))
                } else {
                    if (sub and 0x02 != 0) readExactly(input, ByteArray(4))
                    if (sub and 0x04 != 0) readExactly(input, ByteArray(4))
                    if (sub and 0x08 != 0) {
                        val count = input.readUnsignedByte()
                        val per = if (sub and 0x10 != 0) 6 else 2
                        readExactly(input, ByteArray(count * per))
                    }
                }
                tx += 16
            }
            ty += 16
        }
    }

    private fun readRaw(input: DataInputStream, x: Int, y: Int, w: Int, h: Int) {
        val buf = ByteArray(w * h * 4)
        readExactly(input, buf)
        var i = 0
        for (row in 0 until h) {
            val py = y + row
            var index = py * width + x
            repeat(w) {
                // 小端 32 位，红在 16 位：低三字节正好是 RGB。
                val b0 = buf[i].toInt() and 0xFF
                val b1 = buf[i + 1].toInt() and 0xFF
                val b2 = buf[i + 2].toInt() and 0xFF
                if (py < height && index >= 0 && index < pixels.size) {
                    pixels[index] = 0xFF000000.toInt() or (b2 shl 16) or (b1 shl 8) or b0
                }
                index++
                i += 4
            }
        }
    }

    private fun copyRect(x: Int, y: Int, w: Int, h: Int, sx: Int, sy: Int) {
        if (sx < 0 || sy < 0 || sx + w > width || sy + h > height) return
        if (x < 0 || y < 0 || x + w > width || y + h > height) return
        val copy = IntArray(w * h)
        for (row in 0 until h) {
            System.arraycopy(pixels, (sy + row) * width + sx, copy, row * w, w)
        }
        for (row in 0 until h) {
            System.arraycopy(copy, row * w, pixels, (y + row) * width + x, w)
        }
    }

    /**
     * Hextile：整块区域按 16×16 切，每块的 u8 子编码说明背景/前景/子矩形怎么来。
     * 背景色与前景色在整块矩形内跨 tile 延续，这是协议里最容易写错的一处。
     */
    private fun readHextile(input: DataInputStream, x: Int, y: Int, w: Int, h: Int) {
        var bg = 0xFFFFFFFF.toInt()
        var fg = 0xFF000000.toInt()
        var ty = 0
        while (ty < h) {
            val th = min(16, h - ty)
            var tx = 0
            while (tx < w) {
                val tw = min(16, w - tx)
                val sub = input.readUnsignedByte()
                if (sub and 0x01 != 0) {
                    // Raw tile
                    val buf = ByteArray(tw * th * 4)
                    readExactly(input, buf)
                    var i = 0
                    for (row in 0 until th) {
                        var index = (y + ty + row) * width + (x + tx)
                        repeat(tw) {
                            val b0 = buf[i].toInt() and 0xFF
                            val b1 = buf[i + 1].toInt() and 0xFF
                            val b2 = buf[i + 2].toInt() and 0xFF
                            pixels[index++] = 0xFF000000.toInt() or (b2 shl 16) or (b1 shl 8) or b0
                            i += 4
                        }
                    }
                } else {
                    if (sub and 0x02 != 0) bg = readPixel(input)
                    if (sub and 0x04 != 0) fg = readPixel(input)
                    fillTile(x + tx, y + ty, tw, th, bg)
                    if (sub and 0x08 != 0) {
                        val count = input.readUnsignedByte()
                        repeat(count) {
                            val colour = if (sub and 0x10 != 0) readPixel(input) else fg
                            val xy = input.readUnsignedByte()
                            val wh = input.readUnsignedByte()
                            val rx = xy shr 4
                            val ry = xy and 0x0F
                            val rw = (wh shr 4) + 1
                            val rh = (wh and 0x0F) + 1
                            fillTile(x + tx + rx, y + ty + ry, rw, rh, colour)
                        }
                    }
                }
                tx += 16
            }
            ty += 16
        }
    }

    /**
     * ZRLE：整块矩形先用 zlib 压好，4 字节长度 + 压缩流；解压后按 64×64 的 tile 排布。
     *
     * 每个 tile 一个子编码字节：
     * - 0  原始像素（每像素 3 字节 CPIXEL，我们这套 32bpp/depth24 的格式就是 BGR）
     * - 1  纯色
     * - 2..16 调色板（2 色 1 位、3~4 色 2 位、5~16 色 4 位，高位在前）
     * - 128 纯 RLE（颜色 + 连续 255 累加的游程）
     *
     * 这是我们跟 Termux:X11 那种“直连”体验最接近的一步：桌面大面积纯色和窗口边框，
     * ZRLE 通常只有 Raw 的十分之一到二十分之一，loopback 上也少一截内存拷贝。
     */
    private fun readZrle(input: DataInputStream, x: Int, y: Int, w: Int, h: Int) {
        val packedLength = input.readInt()
        if (packedLength <= 0) throw IllegalStateException("ZRLE 块长度异常 $packedLength")
        if (packedLength > 64 * 1024 * 1024) throw IllegalStateException("ZRLE 块过大 $packedLength")
        val packed = ByteArray(packedLength)
        readExactly(input, packed)
        val raw = inflateZRle(packed, w * h * 3 + 1024)
        var p = 0
        val palette = IntArray(128)
        var ty = 0
        while (ty < h) {
            val th = min(64, h - ty)
            var tx = 0
            while (tx < w) {
                val tw = min(64, w - tx)
                if (p >= raw.size) throw IllegalStateException("ZRLE 数据不足以填满矩形")
                val sub = raw[p++].toInt() and 0xFF
                when {
                    sub == 0 -> {
                        for (row in 0 until th) {
                            for (col in 0 until tw) {
                                if (p + 2 >= raw.size) throw IllegalStateException("ZRLE raw 越界")
                                val colour = cpixel(raw, p)
                                p += 3
                                putPixel(x + tx + col, y + ty + row, colour)
                            }
                        }
                    }
                    sub == 1 -> {
                        if (p + 2 >= raw.size) throw IllegalStateException("ZRLE solid 越界")
                        val colour = cpixel(raw, p)
                        p += 3
                        fillTile(x + tx, y + ty, tw, th, colour)
                    }
                    sub in 2..16 -> {
                        val colours = sub
                        for (i in 0 until colours) {
                            if (p + 2 >= raw.size) throw IllegalStateException("ZRLE 调色板越界")
                            palette[i] = cpixel(raw, p)
                            p += 3
                        }
                        val bits = when {
                            colours == 2 -> 1
                            colours <= 4 -> 2
                            else -> 4
                        }
                        val perByte = 8 / bits
                        val mask = (1 shl bits) - 1
                        for (row in 0 until th) {
                            var col = 0
                            while (col < tw) {
                                if (p >= raw.size) throw IllegalStateException("ZRLE 调色板索引越界")
                                val byte = raw[p++].toInt() and 0xFF
                                var slot = 0
                                while (slot < perByte && col < tw) {
                                    val index = (byte shr (8 - bits * (slot + 1))) and mask
                                    if (index < colours) {
                                        putPixel(x + tx + col, y + ty + row, palette[index])
                                    }
                                    col++
                                    slot++
                                }
                            }
                        }
                    }
                    sub == 128 -> {
                        val total = tw * th
                        var written = 0
                        while (written < total) {
                            if (p + 3 >= raw.size) throw IllegalStateException("ZRLE RLE 越界")
                            val colour = cpixel(raw, p)
                            p += 3
                            var run = 0
                            var chunk: Int
                            do {
                                if (p >= raw.size) throw IllegalStateException("ZRLE RLE 游程越界")
                                chunk = raw[p++].toInt() and 0xFF
                                run += chunk
                            } while (chunk == 255)
                            run += 1
                            var i = 0
                            while (i < run && written < total) {
                                putPixel(x + tx + written % tw, y + ty + written / tw, colour)
                                written++
                                i++
                            }
                        }
                    }
                    else -> throw IllegalStateException("ZRLE 子编码 $sub 不支持")
                }
                tx += 64
            }
            ty += 64
        }
    }

    /** 32bpp/depth24 的 CPIXEL 是 3 字节小端 BGR，正好是 ARGB 的低三字节。 */
    private fun cpixel(raw: ByteArray, offset: Int): Int =
        0xFF000000.toInt() or
            ((raw[offset + 2].toInt() and 0xFF) shl 16) or
            ((raw[offset + 1].toInt() and 0xFF) shl 8) or
            (raw[offset].toInt() and 0xFF)

    private fun putPixel(px: Int, py: Int, colour: Int) {
        if (px < 0 || py < 0 || px >= width || py >= height) return
        val index = py * width + px
        if (index in pixels.indices) pixels[index] = colour
    }

    /**
     * ZRLE 的 zlib 流在整条连接上是连续的（RFC 6143：只在连接开始时初始化一次，
     * 每个矩形是下一次 Z_SYNC_FLUSH 的数据）。所以 inflater 必须留着复用；
     * 但 libvncserver 有些版本会每个矩形重置一次流，那时复用会解不出来，
     * 就换成新流重解一遍——两种情况都能通。
     */
    private fun inflateZRle(packed: ByteArray, hint: Int): ByteArray {
        val first = runCatching { inflateWith(currentInflater(), packed, hint) }.getOrNull()
        if (first != null && first.isNotEmpty()) return first
        runCatching { zlib?.end() }
        zlib = java.util.zip.Inflater()
        return inflateWith(zlib!!, packed, hint)
    }

    private fun currentInflater(): java.util.zip.Inflater =
        zlib ?: java.util.zip.Inflater().also { zlib = it }

    private fun inflateWith(inflater: java.util.zip.Inflater, data: ByteArray, hint: Int): ByteArray {
        inflater.setInput(data)
        var out = ByteArray(max(hint, 1 shl 16))
        var size = 0
        while (true) {
            if (size == out.size) out = out.copyOf(out.size * 2)
            val n = inflater.inflate(out, size, out.size - size)
            if (n == 0) {
                // 输入吃完了（每块都以 Z_SYNC_FLUSH 结束），或者流已经结束。
                if (inflater.needsInput() || inflater.finished() || size < out.size) break
                continue
            }
            size += n
        }
        return if (size == out.size) out else out.copyOf(size)
    }

    private fun fillTile(x: Int, y: Int, w: Int, h: Int, colour: Int) {
        for (row in 0 until h) {
            val base = (y + row) * width + x
            if (base < 0 || base + w > pixels.size) continue
            java.util.Arrays.fill(pixels, base, base + w, colour)
        }
    }

    private fun readPixel(input: DataInputStream): Int {
        val b0 = input.readUnsignedByte()
        val b1 = input.readUnsignedByte()
        val b2 = input.readUnsignedByte()
        input.readUnsignedByte()
        return 0xFF000000.toInt() or (b2 shl 16) or (b1 shl 8) or b0
    }

    private fun readServerCutText(input: DataInputStream) {
        readExactly(input, ByteArray(3))
        val length = input.readInt()
        if (length <= 0) return
        if (length > 4_000_000) {
            // 异常长度：读掉并丢弃，绝不能留在流里。
            var left = length
            val junk = ByteArray(8192)
            while (left > 0) {
                val n = min(left, junk.size)
                readExactly(input, ByteArray(n))
                left -= n
            }
            return
        }
        val bytes = ByteArray(length)
        readExactly(input, bytes)
        val text = String(bytes, Charsets.UTF_8)
        if (text.isNotEmpty()) onServerCut?.invoke(text)
    }

    // ---------------------------------------------------------------- 发送

    /** buttonMask 位：1 左、2 中、4 右；滚轮用 4→8(上) / 5→16(下)。 */
    /**
     * 指针事件合流。
     *
     * 触摸屏一次拖动每秒能报 120+ 个点，而服务端最多按帧消费；全发出去只会在服务端队列里堆积，
     * 抬手的瞬间还在处理几百毫秒前的坐标，表现成"手指停了、画面还在追"。这里限制到 ~140Hz，
     * 保证"最后一次一定发出去"，中间的点直接丢掉。
     */
    private var lastPointerAt = 0L
    private var pendingPointer: Triple<Int, Int, Int>? = null
    private var flushScheduled = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun pointer(x: Int, y: Int, buttonMask: Int) {
        val now = System.currentTimeMillis()
        if (now - lastPointerAt < 7) {
            pendingPointer = Triple(x, y, buttonMask)
            if (!flushScheduled) {
                flushScheduled = true
                main.postDelayed({
                    flushScheduled = false
                    val p = pendingPointer
                    pendingPointer = null
                    if (p != null) {
                        lastPointerAt = System.currentTimeMillis()
                        sendPointer(p.first, p.second, p.third)
                    }
                }, 7)
            }
            return
        }
        lastPointerAt = now
        pendingPointer = null
        sendPointer(x, y, buttonMask)
    }

    private fun sendPointer(x: Int, y: Int, buttonMask: Int) {
        val output = out ?: return
        synchronized(output) {
            runCatching {
                output.write(byteArrayOf(5, buttonMask.toByte()))
                writeShort(output, x.coerceIn(0, max(0, width - 1)))
                writeShort(output, y.coerceIn(0, max(0, height - 1)))
                output.flush()
            }
        }
    }

    /** X keysym；ASCII 直接用码点，特殊键用固定值（见 [Keys]）。 */
    /** 当前按住的键。断线重连时客机的 X 还认为它们按着，必须补发抬起，否则 Shift 一直"粘住"。 */
    private val heldKeys = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    fun key(keysym: Int, down: Boolean) {
        if (down) heldKeys.add(keysym) else heldKeys.remove(keysym)
        val output = out ?: return
        synchronized(output) {
            runCatching {
                output.write(byteArrayOf(4, if (down) 1 else 0, 0, 0))
                writeInt(output, keysym)
                output.flush()
            }
        }
    }

    fun keyTap(keysym: Int) { key(keysym, true); key(keysym, false) }

    fun cutText(text: String) {
        val output = out ?: return
        val bytes = text.toByteArray(Charsets.UTF_8)
        synchronized(output) {
            runCatching {
                output.write(byteArrayOf(6, 0, 0, 0))
                writeInt(output, bytes.size)
                output.write(bytes)
                output.flush()
            }
        }
    }

    private fun fail(reason: String) {
        running = false
        _state.value = State.Failed(reason)
        runCatching { socket?.close() }
    }

    private fun readExactly(input: DataInputStream, buffer: ByteArray) {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n <= 0) throw EOFException()
            read += n
            bytesIn += n
        }
    }

    private fun writeShort(out: OutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF); out.write(value and 0xFF)
    }

    private fun writeInt(out: OutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF); out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF); out.write(value and 0xFF)
    }

    /** 常用 X keysym，避免 Android 键值到处换算。 */
    object Keys {
        const val BACKSPACE = 0xFF08
        const val TAB = 0xFF09
        const val RETURN = 0xFF0D
        const val ESCAPE = 0xFF1B
        const val DELETE = 0xFFFF
        const val HOME = 0xFF50
        const val LEFT = 0xFF51
        const val UP = 0xFF52
        const val RIGHT = 0xFF53
        const val DOWN = 0xFF54
        const val PAGE_UP = 0xFF55
        const val PAGE_DOWN = 0xFF56
        const val END = 0xFF57
        const val INSERT = 0xFF63
        const val SPACE = 0x0020
        const val CTRL_L = 0xFFE3
        const val SHIFT_L = 0xFFE1
        const val ALT_L = 0xFFE9
        const val SUPER_L = 0xFFEB
        const val F1 = 0xFFBE

        /** Android KeyEvent → X keysym；返回 0 表示不认识。 */
        fun fromAndroid(keyCode: Int, unicodeChar: Int): Int {
            return when (keyCode) {
                android.view.KeyEvent.KEYCODE_DEL -> BACKSPACE
                android.view.KeyEvent.KEYCODE_FORWARD_DEL -> DELETE
                android.view.KeyEvent.KEYCODE_TAB -> TAB
                android.view.KeyEvent.KEYCODE_ENTER -> RETURN
                android.view.KeyEvent.KEYCODE_ESCAPE, android.view.KeyEvent.KEYCODE_BACK -> ESCAPE
                android.view.KeyEvent.KEYCODE_DPAD_LEFT -> LEFT
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> RIGHT
                android.view.KeyEvent.KEYCODE_DPAD_UP -> UP
                android.view.KeyEvent.KEYCODE_DPAD_DOWN -> DOWN
                android.view.KeyEvent.KEYCODE_MOVE_HOME -> HOME
                android.view.KeyEvent.KEYCODE_MOVE_END -> END
                android.view.KeyEvent.KEYCODE_PAGE_UP -> PAGE_UP
                android.view.KeyEvent.KEYCODE_PAGE_DOWN -> PAGE_DOWN
                android.view.KeyEvent.KEYCODE_INSERT -> INSERT
                android.view.KeyEvent.KEYCODE_CTRL_LEFT -> CTRL_L
                android.view.KeyEvent.KEYCODE_CTRL_RIGHT -> CTRL_L
                android.view.KeyEvent.KEYCODE_SHIFT_LEFT -> SHIFT_L
                android.view.KeyEvent.KEYCODE_SHIFT_RIGHT -> SHIFT_L
                android.view.KeyEvent.KEYCODE_ALT_LEFT -> ALT_L
                android.view.KeyEvent.KEYCODE_ALT_RIGHT -> ALT_L
                android.view.KeyEvent.KEYCODE_META_LEFT -> SUPER_L
                android.view.KeyEvent.KEYCODE_META_RIGHT -> SUPER_L
                else -> if (unicodeChar > 0) unicodeChar else 0
            }
        }
    }
}
