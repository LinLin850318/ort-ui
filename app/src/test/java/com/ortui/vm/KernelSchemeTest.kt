package com.ortui.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KernelSchemeTest {

    @Test
    fun `qemu needs a kernel`() {
        val plan = KernelPlanner.qemu(null, listOf("/data/system.img"), 2048, 4)
        assertFalse(plan.runnable)
        assertNull(plan.kernelImage)
        assertTrue(plan.notes.first().startsWith("阻塞："))
    }

    @Test
    fun `qemu plan carries kernel and virtio devices`() {
        val plan = KernelPlanner.qemu("/data/Image.gz", listOf("/data/system.img", "/data/userdata.img"), 3072, 6)
        assertTrue(plan.runnable)
        assertTrue(plan.argv.contains("virtio-gpu-pci"))
        assertEquals(2, plan.argv.count { it.startsWith("virtio-blk-pci") })
        assertTrue(plan.argv.contains("file=/data/system.img,if=none,id=blk0,format=raw"))
        assertTrue(plan.argv.contains("-kernel"))
    }

    @Test
    fun `host kernel plan has no kernel image and mounts binder`() {
        val plan = KernelPlanner.hostKernel("/data/vms/a/root", 2048, 4)
        assertNull(plan.kernelImage)
        assertTrue(plan.runnable)
        assertTrue(plan.mounts.any { it.contains("binder") })
        assertTrue(plan.argv.contains("unshare"))
    }

    @Test
    fun `split kernel plan has no qemu and no guest kernel`() {
        val plan = KernelPlanner.splitKernel("/data/vms/b/root", "b", 4096, 8, moduleReady = true)
        assertNull(plan.kernelImage)
        assertTrue(plan.runnable)
        assertFalse(plan.argv.contains("-kernel"))
        assertEquals(listOf("ortui_split.ko"), plan.modules)
    }

    @Test
    fun `split kernel is blocked without its module`() {
        val plan = KernelPlanner.splitKernel("/data/vms/c/root", "c", 2048, 2, moduleReady = false)
        assertFalse(plan.runnable)
        assertTrue(plan.notes.any { it.contains("ortui_split.ko") })
    }

    @Test
    fun `per vm cgroup and per vm device nodes do not collide`() {
        val a = KernelPlanner.splitKernel("/r/a", "vm-a", 1024, 2, true)
        val b = KernelPlanner.splitKernel("/r/b", "vm-b", 1024, 2, true)
        assertTrue(a.mounts[0].contains("vm-a"))
        assertTrue(b.mounts[0].contains("vm-b"))
        assertTrue(a.argv.contains("vm-a") && b.argv.contains("vm-b"))
    }

    @Test
    fun `snapshot is only offered by the qemu engine`() {
        KernelScheme.entries.forEach { scheme ->
            assertEquals(scheme == KernelScheme.QEMU_FULL, scheme.supportsSnapshot)
            assertEquals(scheme == KernelScheme.QEMU_FULL, scheme.needsRunningKernel)
        }
    }
}
