// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.hal

/**
 * 客机设备权限策略：真实 / 模拟 / 拒绝。
 *
 * 三条语义必须在桥这一层就分叉，不能只做 UI 开关：
 * - REAL：把宿主真实数据送进客机（相机帧、麦克风 PCM、传感器样本）。
 * - MOCK：通道照样开，但数据由宿主伪造——应用以为拿到了权限，拿到的是一份
 *   恒定的假数据。传感器最常见（静止平放 + 固定光照），用来跑通依赖传感器的应用。
 * - DENY：通道压根不开，客机连不上 virtio-serial 口，应用拿到的是"设备不存在"。
 */
enum class AccessMode { REAL, MOCK, DENY }

enum class GuestDevice(val channel: Int?, val label: String) {
    CAMERA(HalProtocol.CH_CAMERA, "摄像头"),
    MIC(HalProtocol.CH_AUDIO_IN, "麦克风"),
    SENSORS(HalProtocol.CH_SENSORS, "传感器"),
    AUDIO_OUT(HalProtocol.CH_AUDIO_OUT, "扬声器"),
    LOCATION(null, "定位"),
    CLIPBOARD(null, "剪贴板"),
    CONTACTS(null, "联系人"),
    TELEPHONY(null, "基站 / 电话"),
    STORAGE(null, "共享存储");

    companion object {
        /** 通道可被桥直接拦截的设备。 */
        fun ofChannel(channel: Int): GuestDevice? = entries.firstOrNull { it.channel == channel }
    }
}

class DevicePolicy(val modes: Map<GuestDevice, AccessMode> = emptyMap()) {

    fun mode(device: GuestDevice): AccessMode = modes[device] ?: AccessMode.REAL

    fun allows(device: GuestDevice): Boolean = mode(device) != AccessMode.DENY

    fun mocks(device: GuestDevice): Boolean = mode(device) == AccessMode.MOCK

    fun with(device: GuestDevice, mode: AccessMode): DevicePolicy = DevicePolicy(modes + (device to mode))

    /** 桥应该真的去 open 的通道。DENY 的通道连 socket 都不建。 */
    fun openChannels(): List<Int> = GuestDevice.entries
        .filter { allows(it) }
        .mapNotNull { it.channel }

    /** 开着但只喂假数据的通道。 */
    fun mockedChannels(): List<Int> = GuestDevice.entries
        .filter { mocks(it) }
        .mapNotNull { it.channel }

    /** 客机 hello 时回给它的能力串，应用据此知道自己拿的是真还是假。 */
    fun capabilities(): List<String> = GuestDevice.entries.map { d ->
        when (mode(d)) {
            AccessMode.REAL -> "${d.name.lowercase()}:real"
            AccessMode.MOCK -> "${d.name.lowercase()}:mock"
            AccessMode.DENY -> "${d.name.lowercase()}:deny"
        }
    }

    /** 静止平放在桌上：重力 9.81 朝 +z，无转动，室内 320 lux，贴近但不遮挡。 */
    fun mockSensorSample(timestampNanos: Long): ByteArray = HalProtocol.sensorSample(
        accel = floatArrayOf(0f, 0f, 9.81f),
        gyro = floatArrayOf(0f, 0f, 0f),
        lux = 320f,
        proximity = 0f,
        timestampNanos = timestampNanos
    )

    fun summary(): String {
        val real = GuestDevice.entries.count { mode(it) == AccessMode.REAL }
        val mock = GuestDevice.entries.count { mode(it) == AccessMode.MOCK }
        val deny = GuestDevice.entries.count { mode(it) == AccessMode.DENY }
        return "真实 $real · 模拟 $mock · 拒绝 $deny"
    }

    fun serialize(): String = modes.entries.joinToString(",") { "${it.key.name}=${it.value.name}" }

    companion object {
        val ALL_REAL = DevicePolicy()

        fun parse(raw: String?): DevicePolicy {
            if (raw.isNullOrBlank()) return ALL_REAL
            val map = raw.split(',').mapNotNull { part ->
                val kv = part.split('=')
                if (kv.size != 2) return@mapNotNull null
                val device = runCatching { GuestDevice.valueOf(kv[0]) }.getOrNull() ?: return@mapNotNull null
                val mode = runCatching { AccessMode.valueOf(kv[1]) }.getOrNull() ?: return@mapNotNull null
                device to mode
            }.toMap()
            return DevicePolicy(map)
        }
    }
}
