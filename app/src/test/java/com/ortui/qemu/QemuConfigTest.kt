package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Pure argument building; no QEMU is started here. */
class QemuConfigTest {

    private fun config(
        x86: Boolean = true,
        disk: File? = File("/tmp/disk.qcow2"),
        iso: File? = File("/tmp/install.iso"),
        kernel: File? = null,
        initrd: File? = null
    ) = QemuConfig(
        name = "test",
        systemBinary = if (x86) "qemu-system-x86_64" else "qemu-system-aarch64",
        machine = if (x86) "pc" else "virt",
        cpu = "max",
        memoryMb = 2048,
        cpus = 2,
        vncPort = 5901,
        disk = disk,
        diskFormat = "qcow2",
        iso = iso,
        dataDir = File("/tmp/share"),
        serialLog = File("/tmp/serial.log"),
        bootFromCd = true,
        kernel = kernel,
        initrd = initrd,
        kernelAppend = if (kernel != null) "console=tty0" else null
    )

    @Test
    fun x86PcArgs() {
        val args = config().args()
        assertTrue(args.containsAll(listOf("-machine", "pc", "-accel", "tcg")))
        assertEquals("127.0.0.1:1", args[args.indexOf("-vnc") + 1])
        assertEquals("ide", args[args.indexOf("-drive") + 1].substringAfter("if=").substringBefore(","))
        assertEquals("/tmp/install.iso", args[args.indexOf("-cdrom") + 1])
        assertEquals("d", args[args.indexOf("-boot") + 1])
        assertEquals("/tmp/share", args[args.indexOf("-L") + 1])
        assertTrue(args.contains("qemu-xhci"))
        assertTrue(args.contains("usb-tablet"))
        assertEquals("std", args[args.indexOf("-vga") + 1])
    }

    @Test
    fun vncDisplayAndPortAreInverse() {
        assertEquals(0, QemuConfig.vncDisplayForPort(5900))
        assertEquals(23, QemuConfig.vncDisplayForPort(5923))
        assertEquals(5923, QemuConfig.vncPortForDisplay(23))
        assertTrue(QemuConfig.freePort() in 5900..5999)
    }

    @Test
    fun armVirtArgsUseVirtioAndGpu() {
        val args = config(x86 = false).args()
        assertTrue(args.containsAll(listOf("-machine", "virt")))
        assertEquals("virtio", args[args.indexOf("-drive") + 1].substringAfter("if=").substringBefore(","))
        assertTrue(args.contains("virtio-gpu-pci,ramfb=on"))
        assertTrue(args.contains("virtio-net-pci,netdev=net0"))
    }

    @Test
    fun androidArmUsesVirtioVgaAndGicV3() {
        val args = config(x86 = false, disk = null, iso = null,
            kernel = File("/tmp/Image")).copy(
            machine = "virt,gic-version=3", androidBoot = true, androidGsi = true
        ).args()
        assertTrue(args.contains("virt,gic-version=3"))
        assertTrue(args.contains("virtio-vga"))
        assertTrue(!args.contains("virtio-gpu-pci,ramfb=on"))
    }

    @Test
    fun armVirtUsesBundledUefiFirmware() {
        val dir = File.createTempFile("ort-uefi", ".dir").apply {
            delete()
            mkdirs()
            resolve("edk2-aarch64-code.fd").writeText("firmware")
        }
        try {
            val args = config(x86 = false).copy(dataDir = dir).args()
            assertEquals(dir.resolve("edk2-aarch64-code.fd").absolutePath, args[args.indexOf("-bios") + 1])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun isoUsesScsiCdromOnArm() {
        val args = config(x86 = false).args()
        assertTrue(args.contains("virtio-scsi-pci"))
        assertTrue(args.contains("scsi-cd,drive=cd0"))
        assertTrue(args.any { it.startsWith("if=none,id=cd0,media=cdrom") })
    }

    @Test
    fun kernelBootArgs() {
        val args = config(
            disk = null, iso = null,
            kernel = File("/tmp/vmlinuz"), initrd = File("/tmp/initrd.img")
        ).args()
        assertEquals("/tmp/vmlinuz", args[args.indexOf("-kernel") + 1])
        assertEquals("/tmp/initrd.img", args[args.indexOf("-initrd") + 1])
        assertEquals("console=tty0", args[args.indexOf("-append") + 1])
    }

    @Test
    fun noDiskNoIsoStillStartsBios() {
        val args = config(disk = null, iso = null).args()
        assertTrue(args.contains("-vnc"))
        assertTrue(!args.contains("-drive"))
        assertTrue(!args.contains("-cdrom"))
    }

    @Test
    fun windowsUsesLocaltimeRtc() {
        val args = config().copy(rtcLocalTime = true, guestKind = PcGuestKind.WINDOWS).args()
        assertEquals("base=localtime", args[args.indexOf("-rtc") + 1])
    }

    @Test
    fun linuxDoesNotForceLocaltime() {
        assertTrue(!config(x86 = false).args().contains("-rtc"))
    }

    @Test
    fun adbForwardIsOnlyThereWhenAPortIsGiven() {
        val off = config().args()
        assertTrue(off.none { it.contains("hostfwd") })

        val on = config().copy(adbPort = 5555).args()
        val netdev = on[on.indexOf("-netdev") + 1]
        assertEquals("user,id=net0,hostfwd=tcp:127.0.0.1:5555-:5555", netdev)
    }

    @Test
    fun qmpReplacesTheDumbMonitorWhenASocketIsGiven() {
        val plain = config().args()
        assertEquals("none", plain[plain.indexOf("-monitor") + 1])

        val socket = File("/tmp/ort-test.sock")
        val managed = config().copy(qmpSocket = socket).args()
        assertTrue(managed.none { it == "-monitor" })
        assertEquals(
            "unix:/tmp/ort-test.sock,server=on,wait=off",
            managed[managed.indexOf("-qmp") + 1]
        )
    }
}
