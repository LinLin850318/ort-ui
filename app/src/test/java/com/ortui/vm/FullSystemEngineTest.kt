package com.ortui.vm

import com.ortui.hal.AccessMode
import com.ortui.hal.DevicePolicy
import com.ortui.hal.GuestDevice
import com.ortui.hal.HalProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullSystemEngineTest {

    private val rooted = RootState(rooted = true, granted = true)

    @Test
    fun `unrooted device is blocked with a reason`() {
        val plan = FullSystemEngine.plan(RootState(rooted = false), DevicePolicy(), guestArch = "aarch64")
        assertFalse(plan.ready)
        assertTrue(plan.blockers.first().contains("root"))
    }

    @Test
    fun `rooted plan carries gpu vnc and hal ports`() {
        val plan = FullSystemEngine.plan(rooted, DevicePolicy(), guestArch = "aarch64")
        assertTrue(plan.ready)
        assertTrue(plan.args.containsAll(listOf("-vnc", "127.0.0.1:5900")))
        assertTrue(plan.args.any { it.contains("virtio-gpu-gl-pci") })
        assertTrue(plan.args.any { it.contains("ortui-hal-camera") })
    }

    @Test
    fun `denied camera loses its port but keeps others`() {
        val plan = FullSystemEngine.plan(rooted, DevicePolicy().with(GuestDevice.CAMERA, AccessMode.DENY), guestArch = "aarch64")
        assertFalse(plan.args.any { it.contains("ortui-hal-camera") })
        assertTrue(plan.args.any { it.contains("ortui-hal-audio-out") })
    }

    @Test
    fun `denied storage drops the 9p share`() {
        val plan = FullSystemEngine.plan(rooted, DevicePolicy().with(GuestDevice.STORAGE, AccessMode.DENY), guestArch = "aarch64")
        assertFalse(plan.args.contains("-virtfs"))
        assertTrue(FullSystemEngine.deniedNotice(DevicePolicy().with(GuestDevice.STORAGE, AccessMode.DENY))!!.contains("共享存储"))
    }
}
