package com.ortui

import com.ortui.data.IosNetwork
import com.ortui.data.OhosVirt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * vit 板级这一侧要能自己说清"缺什么"：内核、rootfs、system、vendor 少一个都不能启动。
 */
class OhosVirtTest {

    private fun dir(): File = File.createTempFile("ohos-", "-dir").let {
        it.delete()
        it.mkdirs()
        it
    }

    private fun file(dir: File, name: String, bytes: Int): File =
        File(dir, name).apply { writeBytes(ByteArray(bytes)) }

    @Test
    fun `a folder without android boot img and with ohos names is a candidate`() {
        val d = dir()
        val files = listOf(
            file(d, "system.img", 1024),
            file(d, "vendor.img", 1024),
            file(d, "Image", 8 * 1024 * 1024),
            file(d, "ramdisk.img", 1024)
        )
        assertTrue(OhosVirt.looksLikeOhos(files))
        val plan = OhosVirt.plan(files)
        assertNotNull(plan)
        assertTrue(plan!!.ready)
        assertEquals("/system", plan.partitions.first().mountPoint)
        // virt 的内核命令行必须和 HDF 描述一致：PL011、init、selinux off。
        assertTrue(plan.append.contains("console=ttyAMA0"))
        assertTrue(plan.append.contains("init=/init"))
        assertTrue(plan.append.contains("ohos.boot.hardware=qemu"))
        assertTrue(plan.append.contains("selinux=0"))
    }

    @Test
    fun `missing vendor is reported, not glossed over`() {
        val d = dir()
        val files = listOf(
            file(d, "system_ohos.img", 1024),
            file(d, "system.img", 1024),
            file(d, "Image", 8 * 1024 * 1024),
            file(d, "ramdisk.img", 1024)
        )
        val plan = OhosVirt.plan(files)
        assertNotNull(plan)
        assertFalse(plan!!.ready)
        assertTrue(plan.missing.any { it.contains("vendor") })
    }

    @Test
    fun `an android package is not an ohos candidate`() {
        val d = dir()
        val files = listOf(file(d, "system.img", 1024), file(d, "vendor.img", 1024))
        assertFalse(OhosVirt.looksLikeOhos(files))
        assertNull(OhosVirt.plan(files))
    }

    @Test
    fun `the network service plist points at the loopback proxy`() {
        val text = IosNetwork.plist(47231, listOf("192.168.1.1"))
        assertTrue(text.contains("ORT-UI-Ethernet"))
        assertTrue(text.contains("<key>HTTPPort</key>"))
        assertTrue(text.contains("<integer>47231</integer>"))
        assertTrue(text.contains("127.0.0.1"))
        assertTrue(text.contains("<string>192.168.1.1</string>"))
        assertTrue(text.startsWith("<?xml"))
    }
}