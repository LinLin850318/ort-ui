// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.hal

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 客机 HAL 桥的线上协议（v1）。
 *
 * 传输层用的是 QEMU 本来就有的 virtio-serial（`virtserialport`），每个通道一条
 * chardev socket；没有新增设备模型，也不需要重编 QEMU。客机侧从
 * `/dev/virtio-ports/ortui-hal-<channel>` 读写同样的帧。
 *
 * 帧头固定 16 字节（大端）：
 * ```
 *  0  magic  4  "OHAL"
 *  4  version 1
 *  5  channel 1
 *  6  type    1
 *  7  flags   1
 *  8  length  4
 * 12  seq     4
 * ```
 * 长度上限 [MAX_PAYLOAD]，超限视为流损坏并丢弃连接，避免坏包把内存吃光。
 */
object HalProtocol {

    const val MAGIC: Int = 0x4F48414C // "OHAL"
    const val VERSION: Int = 1
    const val HEADER_SIZE: Int = 16
    const val MAX_PAYLOAD: Int = 4 * 1024 * 1024

    // 通道
    const val CH_CONTROL = 0
    const val CH_AUDIO_OUT = 1
    const val CH_AUDIO_IN = 2
    const val CH_CAMERA = 3
    const val CH_SENSORS = 4

    // 消息类型
    const val T_HELLO = 1
    const val T_CAPS = 2
    const val T_AUDIO_PCM = 3
    const val T_CAMERA_JPEG = 4
    const val T_CAMERA_REQUEST = 5
    const val T_SENSOR = 6
    const val T_PING = 7
    const val T_PONG = 8
    const val T_ERROR = 9
    const val T_BYE = 10

    fun channelName(channel: Int): String = when (channel) {
        CH_CONTROL -> "control"
        CH_AUDIO_OUT -> "audio-out"
        CH_AUDIO_IN -> "audio-in"
        CH_CAMERA -> "camera"
        CH_SENSORS -> "sensors"
        else -> "ch$channel"
    }

    fun frame(channel: Int, type: Int, payload: ByteArray = ByteArray(0), seq: Int = 0): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "payload ${payload.size} 超过上限 $MAX_PAYLOAD" }
        val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        header.putInt(MAGIC)
        header.put(VERSION.toByte())
        header.put(channel.toByte())
        header.put(type.toByte())
        header.put(0)
        header.putInt(payload.size)
        header.putInt(seq)
        return header.array() + payload
    }

    /** 传感器样本：统一 8 个 float（accel xyz + gyro xyz + lux + proximity）。 */
    fun sensorSample(
        accel: FloatArray?,
        gyro: FloatArray?,
        lux: Float?,
        proximity: Float?,
        timestampNanos: Long
    ): ByteArray {
        val buffer = ByteBuffer.allocate(4 * 8 + 8).order(ByteOrder.LITTLE_ENDIAN)
        fun put3(v: FloatArray?) {
            repeat(3) { i -> buffer.putFloat(v?.getOrNull(i) ?: 0f) }
        }
        put3(accel)
        put3(gyro)
        buffer.putFloat(lux ?: -1f)
        buffer.putFloat(proximity ?: -1f)
        buffer.putLong(timestampNanos)
        return buffer.array()
    }

    fun readSensorSample(payload: ByteArray): SensorSample? {
        if (payload.size < 4 * 8 + 8) return null
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val accel = FloatArray(3) { buffer.float }
        val gyro = FloatArray(3) { buffer.float }
        val lux = buffer.float
        val proximity = buffer.float
        val nanos = buffer.long
        return SensorSample(accel, gyro, lux, proximity, nanos)
    }

    data class SensorSample(
        val accel: FloatArray,
        val gyro: FloatArray,
        val lux: Float,
        val proximity: Float,
        val timestampNanos: Long
    )

    /** 能力协商文本，纯 ASCII：`audio-out=48000/2/16;audio-in=...;camera=mjpeg;...` */
    fun caps(entries: List<String>): ByteArray = entries.joinToString(";").toByteArray(Charsets.US_ASCII)

    fun parseCaps(payload: ByteArray): Map<String, String> =
        String(payload, Charsets.US_ASCII).split(';')
            .mapNotNull { item ->
                val at = item.indexOf('=')
                if (at <= 0) null else item.substring(0, at) to item.substring(at + 1)
            }.toMap()

    data class Frame(val channel: Int, val type: Int, val payload: ByteArray, val seq: Int)

    class MalformedFrameException(message: String) : java.io.IOException(message)

    /** 增量解码：允许一帧被拆到多次 TCP/virtio 读取里。 */
    class Decoder {
        private var buffer = ByteArray(HEADER_SIZE * 4)
        private var size = 0

        fun feed(input: ByteArray, offset: Int = 0, length: Int = input.size): List<Frame> {
            append(input, offset, length)
            val frames = mutableListOf<Frame>()
            while (true) {
                if (size < HEADER_SIZE) break
                val head = ByteBuffer.wrap(buffer, 0, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
                if (head.int != MAGIC) {
                    throw MalformedFrameException("帧头 magic 不匹配（流已错位）")
                }
                val version = buffer[4].toInt() and 0xFF
                if (version != VERSION) {
                    throw MalformedFrameException("协议版本 $version 不支持（本端 $VERSION）")
                }
                val channel = buffer[5].toInt() and 0xFF
                val type = buffer[6].toInt() and 0xFF
                val payloadLength = head.getInt(8)
                val seq = head.getInt(12)
                if (payloadLength < 0 || payloadLength > MAX_PAYLOAD) {
                    throw MalformedFrameException("帧长度 $payloadLength 超出上限")
                }
                if (size < HEADER_SIZE + payloadLength) break
                val payload = buffer.copyOfRange(HEADER_SIZE, HEADER_SIZE + payloadLength)
                frames += Frame(channel, type, payload, seq)
                val consumed = HEADER_SIZE + payloadLength
                System.arraycopy(buffer, consumed, buffer, 0, size - consumed)
                size -= consumed
            }
            return frames
        }

        private fun append(input: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            if (size + length > buffer.size) {
                val target = maxOf(buffer.size * 2, size + length)
                buffer = buffer.copyOf(minOf(target, HEADER_SIZE + MAX_PAYLOAD + HEADER_SIZE))
            }
            System.arraycopy(input, offset, buffer, size, length)
            size += length
        }

        fun reset() {
            size = 0
        }
    }
}