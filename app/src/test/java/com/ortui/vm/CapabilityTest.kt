package com.ortui.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityTest {

    @Test
    fun `shizuku only still allows qemu and nothing else`() {
        val a = Capability.evaluate(DevicePower(root = false, shizuku = true, moduleLoaded = false))
        assertTrue(a.qemu)
        assertFalse(a.hostKernel)
        assertFalse(a.splitKernel)
        assertTrue(a.reason["host"]!!.contains("CAP_SYS_ADMIN"))
        assertEquals(KernelScheme.QEMU_FULL, Capability.preferred(a))
    }

    @Test
    fun `root without module gives container engine`() {
        val a = Capability.evaluate(DevicePower(root = true, shizuku = false, moduleLoaded = false))
        assertTrue(a.hostKernel)
        assertFalse(a.splitKernel)
        assertEquals(KernelScheme.HOST_KERNEL, Capability.preferred(a))
    }

    @Test
    fun `root with module gives split kernel`() {
        val a = Capability.evaluate(DevicePower(root = true, shizuku = true, moduleLoaded = true))
        assertTrue(a.splitKernel)
        assertEquals(KernelScheme.SPLIT_KERNEL, Capability.preferred(a))
    }

    @Test
    fun `no privilege at all still runs qemu`() {
        val a = Capability.evaluate(DevicePower(false, false, false))
        assertTrue(a.qemu)
        assertFalse(a.hostKernel || a.splitKernel)
    }

    @Test
    fun `shizuku task lists do not overlap`() {
        val ok = Capability.shellTasks().joinToString()
        Capability.blockedTasks().forEach { blocked ->
            assertFalse(ok.contains(blocked.substringBefore("（")))
        }
    }
}
