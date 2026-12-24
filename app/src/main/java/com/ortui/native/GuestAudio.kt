// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.abs
import kotlin.math.min

/**
 * 客机里的声音，出到手机喇叭上。
 *
 * 链路：客机里 PulseAudio 把所有程序的声音送进一个 null sink（`yg`），再把这个 sink 的
 * monitor 通过 **Simple Protocol**（PulseAudio 自带的、没有握手的裸 PCM 流）从 127.0.0.1:4713
 * 推出来；这里连上去，按 44.1k / 立体声 / s16le 读帧，写进 AudioTrack。
 *
 * 为什么不用别的路：
 * - PulseAudio 原生协议要一大套 tagstruct 解析，没必要；
 * - ALSA 在 PRoot 里没有声卡设备，走不通；
 * - Simple Protocol 是"连上就出字节"，几行代码就能收，正好够用。
 *
 * 这个类只负责"把字节搬进音频设备"，不猜客机在放什么。客机不装 pulseaudio 时它连不上，
 * 状态停在 [State.Waiting]，界面上显示"客机没开音频"，不影响画面。
 */
class GuestAudio(private val port: Int = 4713) {

    sealed interface State {
        data object Idle : State

        /** 桌面已经起来了，但客机那边还没开音频服务。 */
        data object Waiting : State
        data class Live(val bytes: Long) : State
        data class Failed(val reason: String) : State
    }

    companion object {
        const val RATE = 44_100
        const val CHANNELS = 2
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** 0..1 的瞬时音量，界面拿它画一个小电平条（也用来判断"到底有没有声音"）。 */
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    @Volatile var muted: Boolean = false
        set(value) {
            field = value
            runCatching { track?.setVolume(if (value) 0f else volume) }
        }

    @Volatile var volume: Float = 0.85f
        set(value) {
            field = value.coerceIn(0f, 1f)
            runCatching { track?.setVolume(if (muted) 0f else field) }
        }

    /** 写进 AudioTrack 的帧数（1 帧 = 左右各 1 个采样）。跟 getTimestamp 比，就知道还有多少没放出去。 */
    @Volatile private var writtenFrames = 0L

    /** 估算的"现在送进去的声音，多久之后才从扬声器出来"，毫秒。 */
    @Volatile var latencyMs: Int = 0
        private set

    /** 硬件缓冲本身有多长（毫秒）。小缓冲 = 低延迟，太小会噼啪。 */
    @Volatile var bufferMs: Int = 0
        private set

    private var socket: Socket? = null
    private var reader: Thread? = null
    private var track: AudioTrack? = null

    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true
        _state.value = State.Waiting
        reader = Thread({ loop() }, "guest-audio").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        socket = null
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        _level.value = 0f
        _state.value = State.Idle
    }

    private fun loop() {
        var failures = 0
        while (running) {
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress("127.0.0.1", port), 1500)
                socket = s
                failures = 0
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), 32 * 1024))
                val out = buildTrack()
                track = out
                out.play()
                _state.value = State.Live(0)

                // 20 ms 一帧：1764 个采样 × 2 声道 × 2 字节。
                val frame = ByteArray(1764 * CHANNELS * 2)
                var total = 0L
                while (running) {
                    var read = 0
                    while (read < frame.size) {
                        val n = input.read(frame, read, frame.size - read)
                        if (n <= 0) throw java.io.EOFException()
                        read += n
                    }
                    total += read
                    val peak = peakOf(frame)
                    _level.value = peak
                    if (!muted && out.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        val w = out.write(frame, 0, frame.size)
                        if (w > 0) writtenFrames += w / (CHANNELS * 2)
                    }
                    if (total % (1764 * CHANNELS * 2 * 25).toLong() < frame.size) sample(out)
                    if (total % (1764 * CHANNELS * 2 * 50).toLong() < frame.size) {
                        _state.value = State.Live(total)
                    }
                }
            } catch (e: Throwable) {
                runCatching { track?.release() }
                track = null
                _level.value = 0f
                if (!running) break
                failures++
                // 前两次是"桌面还没起音频服务"，安静等；连着很多次才认为是真失败。
                _state.value = if (failures < 3) State.Waiting
                else State.Failed(e.message ?: "连不上客机音频（4713）")
                runCatching { socket?.close() }
                socket = null
                Thread.sleep(1000)
            }
        }
    }

    /**
     * 用 AudioTrack.getTimestamp 反推队列深度：已经写进去、但还没被硬件播出去的帧数，
     * 除以采样率就是这段声音还要等多久。设备不报时间戳时退回"缓冲长度一半"的保守估计。
     */
    private fun sample(track: AudioTrack) {
        val ts = AudioTimestamp()
        val ok = runCatching { track.getTimestamp(ts) }.getOrDefault(false)
        val queued = if (ok && ts.framePosition >= 0) (writtenFrames - ts.framePosition).coerceAtLeast(0L)
        else (bufferMs / 2).toLong() * RATE / 1000
        latencyMs = (queued * 1000 / RATE).toInt().coerceIn(0, 2000)
    }

    private fun buildTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(16 * 1024)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            // 2 倍最小缓冲：再小容易在客机抖动时欠载出噼啪，再大声音就明显滞后于画面。
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        // AudioTrack 没暴露 bufferSizeInBytes 的稳定接口，用我们自己申请的字节数算。
        bufferMs = minBuf * 2 * 1000 / (RATE * CHANNELS * 2)
        track.setVolume(if (muted) 0f else volume)
        runCatching { track.setPreferredDevice(null) }
        return track
    }

    /** s16le 峰值，0..1。用于电平条，也用于"静音时也能看出有流"的诊断。 */
    private fun peakOf(buf: ByteArray): Float {
        var peak = 0
        var i = 0
        val step = 16 // 每 16 个采样取一个，够画电平又不费 CPU
        while (i + 1 < buf.size) {
            val v = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort().toInt()
            val a = abs(v)
            if (a > peak) peak = a
            i += 2 * step
        }
        return min(1f, peak / 32768f)
    }

    /** 给界面的一句话。 */
    fun summary(): String = when (val s = _state.value) {
        State.Idle -> "未启动"
        State.Waiting -> "等客机开音频（127.0.0.1:$port）"
        is State.Live -> "在播（${s.bytes / 1024} KB 已送达 · 延迟 ${latencyMs}ms）"
        is State.Failed -> "不可用：${s.reason}"
    }

    /** 供桌面页把音量键/静音接上。 */
    fun attachTo(manager: AudioManager) = runCatching {
        manager.mode = AudioManager.MODE_NORMAL
    }
}
