// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import java.io.File

/**
 * 一条客机 HAL 通道在 QEMU 命令行里的落点。
 * [name] 就是客机 /dev/virtio-ports/ 下的名字，必须和宿主 socket 一一对应。
 */
data class HalPort(val channel: Int, val name: String, val path: File) {
    companion object {
        const val CONTROL = 0
        const val AUDIO_OUT = 1
        const val AUDIO_IN = 2
        const val CAMERA = 3
        const val SENSORS = 4

        fun standard(dir: File): List<HalPort> = listOf(
            HalPort(CONTROL, "ortui-hal-control", File(dir, "control.sock")),
            HalPort(AUDIO_OUT, "ortui-hal-audio-out", File(dir, "audio-out.sock")),
            HalPort(AUDIO_IN, "ortui-hal-audio-in", File(dir, "audio-in.sock")),
            HalPort(CAMERA, "ortui-hal-camera", File(dir, "camera.sock")),
            HalPort(SENSORS, "ortui-hal-sensors", File(dir, "sensors.sock"))
        )
    }
}
