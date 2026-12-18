package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 客机 HAL 桥在命令行上的接线，不启动 QEMU。 */
class QemuHalArgsTest {

    private fun config(ports: List<HalPort>) = QemuConfig(
        name = "test",
        systemBinary = "qemu-system-aarch64",
        machine = "virt",
        cpu = "max",
        memoryMb = 2048,
        cpus = 2,
        vncPort = 5901,
        disk = null,
        diskFormat = "raw",
        iso = null,
        dataDir = File("/tmp/share"),
        serialLog = null,
        bootFromCd = false,
        halPorts = ports
    )

    @Test
    fun `denied device loses its chardev and virtio port`() {
        val ports = HalPort.standard(File("/data/hal"))
        val args = config(ports).copy(
            policy = com.ortui.hal.DevicePolicy()
                .with(com.ortui.hal.GuestDevice.CAMERA, com.ortui.hal.AccessMode.DENY)
        ).args()
        // 相机口整条都不该出现在命令行里，但控制口和其它口照旧。
        assertFalse(args.any { it.contains("id=hal${com.ortui.hal.HalProtocol.CH_CAMERA},") })
        assertTrue(args.any { it.contains("id=hal${com.ortui.hal.HalProtocol.CH_CONTROL},") })
        assertTrue(args.any { it.contains("ortui-hal-audio-out") })
    }

    @Test
    fun `no hal ports means no virtio serial controller`() {
        val args = config(emptyList()).args()
        assertFalse(args.any { it.contains("virtio-serial") })
        assertFalse(args.any { it.startsWith("socket,id=hal") })
    }

    @Test
    fun `one controller and one port per channel`() {
        val ports = HalPort.standard(File("/data/hal"))
        val args = config(ports).args()
        assertEquals(1, args.count { it == "virtio-serial-pci,id=virtserial0" })

        ports.forEach { port ->
            // 关键片段：path 必须指向应用开的 socket，且以客户端身份连
            assertTrue(args.contains("socket,id=hal${port.channel},path=${port.path.absolutePath},server=off"))
            assertTrue(args.contains(
                "virtserialport,id=vport${port.channel},chardev=hal${port.channel},name=${port.name}"
            ))
        }
        assertEquals(5, ports.size)
    }

    @Test
    fun `port names match guest device nodes`() {
        val names = HalPort.standard(File("/data/hal")).map { it.name }
        assertEquals(
            listOf(
                "ortui-hal-control",
                "ortui-hal-audio-out",
                "ortui-hal-audio-in",
                "ortui-hal-camera",
                "ortui-hal-sensors"
            ),
            names
        )
    }
}