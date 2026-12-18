package com.ortui.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RootlessEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `rootfs needs a shell or init`() {
        val empty = tmp.newFolder("empty")
        assertFalse(RootlessEngine.rootfsOk(empty))
        File(empty, "bin").mkdirs()
        File(empty, "bin/sh").writeText("")
        assertTrue(RootlessEngine.rootfsOk(empty))
    }

    @Test
    fun `system bin shell also counts`() {
        val root = tmp.newFolder("android")
        File(root, "system/bin").mkdirs()
        File(root, "system/bin/sh").writeText("")
        assertTrue(RootlessEngine.rootfsOk(root))
    }

    @Test
    fun `command puts rootfs before guest argv`() {
        val bin = File(tmp.root, "libortshim.so")
        val root = tmp.newFolder("r")
        val argv = RootlessEngine.command(bin, root, listOf("/bin/sh", "-c", "id"))
        assertEquals(bin.absolutePath, argv[0])
        assertEquals(root.absolutePath, argv[1])
        assertEquals("/bin/sh", argv[2])
    }

    @Test
    fun `boot prefers init then shell`() {
        val root = tmp.newFolder("b")
        assertEquals(listOf("/bin/sh"), RootlessEngine.boot(root))
        File(root, "init").writeText("")
        assertEquals(listOf("/init"), RootlessEngine.boot(root))
    }

    @Test
    fun `rootless engine works without any privilege`() {
        val a = Capability.evaluate(DevicePower(root = false, shizuku = false, moduleLoaded = false))
        assertTrue(a.rootless)
    }
}
