package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** 图形路线（客机看到哪块显示设备）与并行取帧的纯逻辑部分。 */
class DisplayRoutesTest {

    private fun config(route: GpuRoute, gsi: Boolean = true, x86: Boolean = false) = QemuConfig(
        name = "test",
        systemBinary = if (x86) "qemu-system-x86_64" else "qemu-system-aarch64",
        machine = if (x86) "pc" else "virt",
        cpu = "max",
        memoryMb = 2048,
        cpus = 2,
        vncPort = 5901,
        disk = File("/tmp/disk.qcow2"),
        diskFormat = "qcow2",
        iso = null,
        dataDir = File("/tmp/share"),
        serialLog = File("/tmp/serial.log"),
        bootFromCd = false,
        androidBoot = true,
        androidGsi = gsi,
        gpuRoute = route
    )

    private fun deviceOf(args: List<String>): String {
        val index = args.indexOf("-device")
        // 网络设备在显示设备之前，找第一块 virtio 显示设备。
        return args.filterIndexed { i, value ->
            i > 0 && args[i - 1] == "-device" &&
                (value.startsWith("virtio-gpu") || value == "virtio-vga" || value == "virtio-vga-gl")
        }.first()
    }

    @Test
    fun standardVirtioGpuRouteUsesVirtioGpuPciEvenForGsi() {
        val args = config(GpuRoute.VIRTIO_GPU).args()
        assertEquals("virtio-gpu-pci,ramfb=on", deviceOf(args))
        // 显示仍然只有 VNC 一条出口，帧由应用侧取走。
        assertEquals("none", args[args.indexOf("-display") + 1])
        assertTrue(args.contains("-vnc"))
    }

    @Test
    fun virtioVgaRouteKeepsVgaCompatibleSurface() {
        val args = config(GpuRoute.VIRTIO_VGA).args()
        assertEquals("virtio-vga", deviceOf(args))
    }

    @Test
    fun autoRouteDependsOnImageKind() {
        assertEquals("virtio-vga", deviceOf(config(GpuRoute.AUTO, gsi = true).args()))
        assertEquals("virtio-gpu-pci,ramfb=on", deviceOf(config(GpuRoute.AUTO, gsi = false).args()))
    }

    @Test
    fun x86IgnoresArmGpuRoute() {
        val args = config(GpuRoute.VIRTIO_GPU, gsi = false, x86 = true).args()
        assertEquals("std", args[args.indexOf("-vga") + 1])
        assertTrue(args.none { it.startsWith("virtio-gpu") })
    }

    @Test
    fun routeLabelsAreDistinct() {
        val labels = GpuRoute.entries.map { it.label }
        assertEquals(labels.size, labels.distinct().size)
        assertEquals(3, GpuRoute.entries.size)
    }
}

/** QEMU screendump 的 PPM(P6) 读取。 */
class PpmImageTest {

    private fun ppm(width: Int, height: Int, pixels: ByteArray, comment: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("P6\n$comment$width $height\n255\n".toByteArray())
        out.write(pixels)
        return out.toByteArray()
    }

    @Test
    fun readsRgbPixels() {
        val pixels = byteArrayOf(
            255.toByte(), 0, 0,
            0, 255.toByte(), 0,
            0, 0, 255.toByte(),
            16, 32, 48
        )
        val image = PpmImage.parse(ppm(2, 2, pixels))
        assertNotNull(image)
        image!!
        assertEquals(2, image.width)
        assertEquals(2, image.height)
        assertEquals(0xFFFF0000.toInt(), image.argb[0])
        assertEquals(0xFF00FF00.toInt(), image.argb[1])
        assertEquals(0xFF0000FF.toInt(), image.argb[2])
        assertEquals(0xFF102030.toInt(), image.argb[3])
    }

    @Test
    fun toleratesCommentsInHeader() {
        val image = PpmImage.parse(ppm(1, 1, byteArrayOf(1, 2, 3), comment = "# qemu screendump\n"))
        assertNotNull(image)
        assertEquals(0xFF010203.toInt(), image!!.argb[0])
    }

    @Test
    fun rejectsTruncatedPixelData() {
        val bytes = ppm(4, 4, byteArrayOf(1, 2, 3))
        assertNull(PpmImage.parse(bytes))
    }

    @Test
    fun rejectsOtherFormats() {
        assertNull(PpmImage.parse("P3\n1 1\n255\n0 0 0\n".toByteArray()))
        assertNull(PpmImage.parse(ByteArray(0)))
    }
}