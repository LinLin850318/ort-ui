package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * EROFS 读取：拿一张按 on-disk 格式手写的镜像（tools/make_erofs_fixture.py）当真字节样本。
 *
 * 本机没有 mkfs.erofs，所以这张图是脚本按格式摆出来的：根目录内联、两层子目录内联、
 * 三个 flat-plain 文件。它验证的是解析逻辑与边界，不是 mkfs 的产物。
 */
class ErofsReaderTest {

    private fun fixture(): File {
        val stream = javaClass.getResourceAsStream("/erofs-sample.img")
            ?: error("测试资源 erofs-sample.img 不在 classpath 里")
        val out = File.createTempFile("erofs-", ".img")
        stream.use { input -> out.outputStream().use { input.copyTo(it) } }
        return out
    }

    @Test
    fun `superblock and volume name are read from the image`() {
        val img = fixture()
        assertTrue(ErofsReader.isErofs(img))
        ErofsReader(img).use { reader ->
            assertEquals(4096, reader.blockSize)
            assertEquals("system", reader.volumeName)
            assertEquals(5L, reader.totalBlocks)
            assertTrue(reader.root.isDirectory)
        }
    }

    @Test
    fun `root listing walks inline directory entries`() {
        ErofsReader(fixture()).use { reader ->
            val names = reader.entries(reader.root).map { it.name }
            assertEquals(listOf(".", "build.prop", "etc"), names)
            val etc = reader.lookup("etc")
            assertNotNull(etc)
            assertTrue(etc!!.isDirectory)
            assertEquals(listOf(".", "hdfconfig"), reader.entries(etc).map { it.name })
        }
    }

    @Test
    fun `a flat plain file is read back byte for byte`() {
        ErofsReader(fixture()).use { reader ->
            val text = reader.readText("build.prop")
            assertNotNull(text)
            assertTrue(text!!.contains("ro.product.model=ORT Test"))
            assertTrue(text.contains("ro.build.version.sdk=36"))
            // 目录不能当文件读，路径不存在必须是 null 而不是空串。
            assertNull(reader.readText("etc"))
            assertNull(reader.readText("nope/build.prop"))
        }
    }

    @Test
    fun `image contents falls back to erofs for props and hdf count`() {
        val img = fixture()
        val props = ImageContents.androidProps(img)
        assertEquals("ORT Test", props["ro.product.model"])
        assertEquals("36", props["ro.build.version.sdk"])
        assertEquals(2, ImageContents.hdfCount(img))
        assertEquals("erofs", ImageContents.fileSystem(img))
    }

    @Test
    fun `something that is not erofs is refused instead of guessed`() {
        val junk = File.createTempFile("junk-", ".img")
        junk.writeBytes(ByteArray(8192) { 0x41 })
        assertTrue(!ErofsReader.isErofs(junk))
        var threw = false
        try {
            ErofsReader(junk).use { }
        } catch (e: ErofsException) {
            threw = true
        }
        assertTrue("不是 erofs 就该抛 ErofsException", threw)
        assertTrue(ImageContents.androidProps(junk).isEmpty())
        assertEquals(-1, ImageContents.hdfCount(junk))
    }
}