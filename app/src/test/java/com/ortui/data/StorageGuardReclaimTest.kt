package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageGuardReclaimTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun file(path: String, bytes: Int): File {
        val f = File(temp.root, path)
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(bytes))
        return f
    }

    @Test
    fun firmware_is_reclaimable_only_after_a_root_exists() {
        file("firmware/141-09773-235.dmg.aea", 4096)
        val before = StorageGuard.reclaimableIn(temp.root, installedRoot = false)
        assertEquals(0, before.firmware)
        val after = StorageGuard.reclaimableIn(temp.root, installedRoot = true)
        assertEquals(4096, after.firmware)
    }

    @Test
    fun staging_left_by_a_finished_install_is_reclaimable() {
        file("root/sbin/launchd", 128)
        file("root.new/private/var/x", 512)
        val plan = StorageGuard.reclaimableIn(temp.root, installedRoot = true)
        assertEquals(512, plan.staging)
        assertTrue(plan.anything)
    }

    @Test
    fun staging_of_an_install_in_progress_is_kept() {
        file("root.new/private/var/x", 512)
        val plan = StorageGuard.reclaimableIn(temp.root, installedRoot = false)
        assertEquals(0, plan.staging)
        assertFalse(plan.anything)
    }

    @Test
    fun reclaim_deletes_the_firmware_and_the_leftover_staging() {
        file("root/sbin/launchd", 8)
        file("firmware/tree.im4p", 64)
        file("root.new/x", 32)
        file("root.previous/y", 16)
        val removed = StorageGuard.reclaimIn(temp.root, installedRoot = true)
        assertEquals(listOf("固件包", "安装暂存", "旧根目录"), removed)
        assertFalse(File(temp.root, "firmware").exists())
        assertFalse(File(temp.root, "root.new").exists())
        assertFalse(File(temp.root, "root.previous").exists())
        assertTrue(File(temp.root, "root/sbin/launchd").exists())
    }

    @Test
    fun reclaim_without_a_root_keeps_the_firmware() {
        file("firmware/tree.im4p", 64)
        val removed = StorageGuard.reclaimIn(temp.root, installedRoot = false)
        assertTrue(removed.isEmpty())
        assertTrue(File(temp.root, "firmware/tree.im4p").exists())
    }

    @Test
    fun summary_names_the_heavy_parts() {
        file("firmware/a", 1 shl 20)
        file("root.previous/b", 1 shl 20)
        val plan = StorageGuard.reclaimableIn(temp.root, installedRoot = true)
        val text = plan.summary()
        assertTrue(text.contains("固件包"))
        assertTrue(text.contains("旧根目录"))
    }
}