package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VmManagerTest {

    private fun tempDir(): File =
        File.createTempFile("vmtest", "").let { it.delete(); it.mkdirs(); it }

    private fun seed(root: File, id: String = "vm-a", name: String = "测试机"): VmManager {
        val manager = VmManager(root)
        val dir = File(root, id)
        File(dir, "images").mkdirs()
        File(dir, "images/system.img").writeBytes(ByteArray(4096) { 1 })
        File(dir, "images/product.img").writeBytes(ByteArray(2048) { 2 })
        File(dir, VmManager.USERDATA).writeBytes(ByteArray(1024) { 3 })
        File(dir, "slim.txt").writeText("YouTube\nGoogleDrive")
        File(dir, "manifest.txt").writeText(
            VmManager.Manifest(
                id = id, name = name, rom = "MagicOS11", images = listOf("system.img", "product.img")
            ).encode()
        )
        return manager
    }

    @Test
    fun `list and overview read manifest and sizes`() {
        val root = tempDir()
        try {
            val manager = seed(root)
            val overview = manager.overview("vm-a")
            assertEquals("测试机", overview.name)
            assertEquals(4096L + 2048L, overview.imageBytes)
            assertEquals(1024L, overview.dataBytes)
            assertEquals(listOf("product.img", "system.img"), overview.images)
            assertEquals(listOf("YouTube", "GoogleDrive"), overview.slimmed)
            assertEquals(1, manager.list().size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `delete removes whole vm and resetData keeps images`() {
        val root = tempDir()
        try {
            val manager = seed(root)
            manager.resetData("vm-a")
            assertFalse(File(root, "vm-a/userdata.img").exists())
            assertTrue(File(root, "vm-a/images/system.img").isFile)

            assertTrue(manager.delete("vm-a"))
            assertFalse(File(root, "vm-a").exists())
            assertEquals(0, manager.list().size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `clone copies images and slim list but not user data`() {
        val root = tempDir()
        try {
            val manager = seed(root)
            val clone = manager.clone("vm-a", "副本机")
            assertEquals("副本机", clone.manifest.name)
            assertTrue(File(clone.dir, "images/system.img").isFile)
            assertTrue(File(clone.dir, "images/product.img").isFile)
            assertTrue(File(clone.dir, "slim.txt").isFile)
            assertFalse(File(clone.dir, VmManager.USERDATA).exists())
            assertEquals(2, manager.list().size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `reinstall swaps images but keeps user data and slim list`() {
        val root = tempDir()
        try {
            val manager = seed(root)
            val fresh = tempDir()
            val newSystem = File(fresh, "system.img").apply { writeBytes(ByteArray(8192) { 7 }) }
            val newProduct = File(fresh, "product.img").apply { writeBytes(ByteArray(1024) { 8 }) }
            manager.reinstall("vm-a", listOf(newSystem, newProduct), romName = "MagicOS12")

            val overview = manager.overview("vm-a")
            assertEquals("MagicOS12", overview.rom)
            assertEquals(8192L + 1024L, overview.imageBytes)
            assertEquals(1024L, overview.dataBytes)
            assertEquals(listOf("YouTube", "GoogleDrive"), overview.slimmed)
            fresh.deleteRecursively()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `export and import roundtrip keeps manifest and images`() {
        val root = tempDir()
        try {
            val manager = seed(root)
            val backup = File(root.parentFile, "backup-${System.nanoTime()}.zip")
            manager.export("vm-a", backup, includeUserData = true)
            assertTrue(backup.length() > 0)

            val other = tempDir()
            val restored = VmManager(other).importBackup(backup)
            assertEquals("测试机", restored.manifest.name)
            assertEquals(1024L, VmManager(other).overview(restored.id).dataBytes)
            assertTrue(File(restored.dir, "images/system.img").isFile)
            assertEquals(listOf("YouTube", "GoogleDrive"), VmManager(other).slimmed(restored.id))
            other.deleteRecursively()
            backup.delete()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `export without user data omits it`() {
        val root = tempDir()
        try {
            val manager = seed(root)
            val backup = File(root.parentFile, "slim-${System.nanoTime()}.zip")
            manager.export("vm-a", backup, includeUserData = false)
            val dir = tempDir()
            val restored = VmManager(dir).importBackup(backup)
            assertEquals(0L, VmManager(dir).overview(restored.id).dataBytes)
            dir.deleteRecursively()
            backup.delete()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `import rejects zip slip and missing manifest`() {
        val dir = tempDir()
        try {
            val evil = File(dir, "evil.zip")
            ZipOutputStream(evil.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("../../escape.txt"))
                zip.write("x".toByteArray())
                zip.closeEntry()
            }
            val manager = VmManager(dir)
            try {
                manager.importBackup(evil)
                throw AssertionError("越界路径应当被拒绝")
            } catch (expected: VmManager.VmException) {
                assertTrue(expected.message!!.contains("越界"))
            }
            assertEquals(0, manager.list().size)

            val empty = File(dir, "empty.zip")
            ZipOutputStream(empty.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("readme.txt"))
                zip.write("hi".toByteArray())
                zip.closeEntry()
            }
            try {
                manager.importBackup(empty)
                throw AssertionError("缺少 manifest 应当被拒绝")
            } catch (expected: VmManager.VmException) {
                assertTrue(expected.message!!.contains("manifest"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `slim add and restore are idempotent`() {
        val root = tempDir()
        try {
            val manager = seed(root)
            assertEquals(listOf("Chrome", "Maps"), manager.slim("vm-a", listOf("Maps", "Chrome", "Maps")))
            assertEquals(listOf("Maps"), manager.restoreComponents("vm-a", listOf("Chrome")))
            assertEquals(listOf("Maps"), manager.slimmed("vm-a"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `content import and export stay inside vm`() {
        val root = tempDir()
        try {
            val manager = seed(root)
            val hostFile = File(root.parentFile, "photo-${System.nanoTime()}.txt")
            hostFile.writeText("hello")
            manager.importContent("vm-a", listOf(hostFile))
            assertTrue(File(root, "vm-a/content/Download/${hostFile.name}").isFile)

            val out = File(root, "out")
            val exported = manager.exportContent("vm-a", "Download/${hostFile.name}", out)
            assertEquals(1, exported.size)
            assertEquals("hello", exported[0].readText())

            try {
                manager.exportContent("vm-a", "../manifest.txt", out)
                throw AssertionError("越界读取应当被拒绝")
            } catch (expected: VmManager.VmException) {
                assertTrue(expected.message!!.contains("越界"))
            }
            hostFile.delete()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `manifest rejects unknown format`() {
        assertNull(VmManager.Manifest.decode("format=other\nid=x"))
        assertNotNull(VmManager.Manifest.decode("format=ortui-vm/1\nid=x\nname=y"))
    }

    @Test
    fun `fingerprint changes when images change`() {
        val root = tempDir()
        try {
            val manager = seed(root)
            val before = manager.fingerprint("vm-a")
            File(root, "vm-a/images/system.img").writeBytes(ByteArray(4096) { 9 })
            val after = manager.fingerprint("vm-a")
            assertTrue(before != after)
        } finally {
            root.deleteRecursively()
        }
    }
}