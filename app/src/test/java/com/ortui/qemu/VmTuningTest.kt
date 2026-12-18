package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VmTuningTest {

    private fun config(tuning: VmTuning) = QemuConfig(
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
        kernel = File("/tmp/kernel"),
        kernelAppend = "console=ttyAMA0",
        tuning = tuning
    )

    @Test
    fun `port forwards land in slirp hostfwd`() {
        val args = config(
            VmTuning(portForwards = listOf(PortForward(8080, 80), PortForward(2222, 22)))
        ).args()
        val netdev = args[args.indexOf("-netdev") + 1]
        assertTrue(netdev.contains("hostfwd=tcp:127.0.0.1:8080-:80"))
        assertTrue(netdev.contains("hostfwd=tcp:127.0.0.1:2222-:22"))
    }

    @Test
    fun `duplicate adb port is not forwarded twice`() {
        val args = config(VmTuning(portForwards = listOf(PortForward(5555, 5555))))
            .copy(adbPort = 5555).args()
        val netdev = args[args.indexOf("-netdev") + 1]
        assertEquals(1, Regex("hostfwd=tcp:127.0.0.1:5555").findAll(netdev).count())
    }

    @Test
    fun `shared folder becomes virtfs with fixed mount tag`() {
        val folder = File("/tmp/share-me")
        val args = config(VmTuning(sharedFolder = folder)).args()
        val virtfs = args[args.indexOf("-virtfs") + 1]
        assertTrue(virtfs.contains("path=/tmp/share-me"))
        assertTrue(virtfs.contains("mount_tag=ortui_share"))
        assertEquals("local", virtfs.substringBefore(','))
    }

    @Test
    fun `selinux and network switch merge into append`() {
        val args = config(VmTuning(selinux = SelinuxMode.PERMISSIVE)).args()
        val append = args[args.indexOf("-append") + 1]
        assertTrue(append.startsWith("console=ttyAMA0"))
        assertTrue(append.contains("androidboot.selinux=permissive"))

        val off = config(VmTuning(networkEnabled = false)).args()[config(VmTuning()).args().indexOf("-append") + 1]
        assertTrue(off.contains("androidboot.ortui.network=off"))
    }

    @Test
    fun `resolution goes to virtio-gpu edid and is clamped`() {
        val args = config(VmTuning(resolution = 1280 to 800)).args()
        val device = args[args.indexOf("-device") + 1]
        assertTrue(args.any { it.contains("virtio-gpu-pci") && it.contains("xres=1280") && it.contains("yres=800") })
        assertFalse(device.contains("xres=1,yres=1"))

        assertNull(VmTuning(resolution = 100 to 100).displaySize())
        assertNull(VmTuning(resolution = 1280 to 800).copy(resolution = null).displaySize())
    }

    @Test
    fun `build props include dpi gles and clipboard but not empty proxy`() {
        val props = VmTuning(
            buildProps = mapOf("ro.debuggable" to "1"),
            dpi = 420,
            glesDriver = "angle",
            clipboardSync = true,
            notifyMirror = true,
            proxy = " "
        ).buildPropOverrides()
        assertEquals("1", props["ro.debuggable"])
        assertEquals("420", props["ro.sf.lcd_density"])
        assertEquals("angle", props["ro.hardware.egl"])
        assertEquals("1", props["ortui.clipboard"])
        assertEquals("1", props["ortui.notify"])
        assertFalse(props.containsKey("ortui.proxy"))
    }

    @Test
    fun `config text parser ignores comments and blanks`() {
        val parsed = VmTuning.parseConfig(
            """
            # 注释
            ro.sf.lcd_density=440

            persist.sys.timezone=Asia/Shanghai
            """.trimIndent()
        )
        assertEquals(2, parsed.size)
        assertEquals("440", parsed["ro.sf.lcd_density"])
        assertEquals("Asia/Shanghai", parsed["persist.sys.timezone"])
    }

    @Test
    fun `no tuning adds no extra args`() {
        val plain = config(VmTuning()).args()
        assertFalse(plain.contains("-virtfs"))
        assertFalse(plain.any { it.contains("androidboot.selinux") })
    }
}