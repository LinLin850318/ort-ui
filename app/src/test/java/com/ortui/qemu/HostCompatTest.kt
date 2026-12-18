package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostCompatTest {

    @Test
    fun `unknown soc without kvm still gets a bootable set`() {
        val c = HostCompat.choose(HostTraits(soc = "unknown", hasKvm = false))
        assertEquals("max", c.cpuModel)
        assertEquals("tcg", c.accel)
        assertEquals("virtio-gpu-pci,ramfb=on", c.gpuDevice)
        assertEquals("virtio-net-pci", c.netDevice)
    }

    @Test
    fun `kvm host uses host cpu model`() {
        val c = HostCompat.choose(HostTraits(soc = "sm8550", hasKvm = true))
        assertEquals("host", c.cpuModel)
        assertEquals("kvm", c.accel)
    }

    @Test
    fun `linux guest uses virtio-vga for old xorg`() {
        val c = HostCompat.choose(HostTraits(isAndroidGuest = false))
        assertEquals("virtio-vga", c.gpuDevice)
    }

    @Test
    fun `16k page host is reported`() {
        val c = HostCompat.choose(HostTraits(pageSizeKb = 16))
        assertTrue(c.notes.any { it.contains("16K") })
    }

    @Test
    fun `apply always provides a display path`() {
        val argv = mutableListOf<String>()
        HostCompat.apply(argv, HostCompat.choose(HostTraits()), "127.0.0.1:1")
        assertTrue(argv.contains("-vnc"))
        assertTrue(argv.contains("virtio-gpu-pci,ramfb=on"))
        assertTrue(argv.contains("usb-tablet"))
    }
}
