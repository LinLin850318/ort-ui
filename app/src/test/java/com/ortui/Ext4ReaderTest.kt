package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 不挂载读 ext4：用 mke2fs 造一张真镜像，再按路径把文件读回来。
 *
 * 没有 mke2fs 的机器跳过（assume），不假装通过。
 */
class Ext4ReaderTest {

    private fun tool(name: String): Boolean =
        runCatching {
            ProcessBuilder("sh", "-c", "command -v $name").start().waitFor() == 0
        }.getOrDefault(false)

    private fun image(root: File): File {
        val img = File(root, "system.img")
        val ok = runCatching {
            ProcessBuilder(
                "mke2fs", "-q", "-t", "ext4", "-b", "1024", "-d", root.absolutePath,
                "-F", img.absolutePath, "16384"
            ).redirectErrorStream(true).start().waitFor()
        }.getOrDefault(-1)
        assumeTrue("mke2fs 不可用", ok == 0 && img.length() > 0)
        return img
    }

    @Test
    fun `build prop inside the image is read the way the importer needs it`() {
        assumeTrue("没有 mke2fs", tool("mke2fs"))
        val root = File.createTempFile("ext4-", "-root").let { it.delete(); it.mkdirs(); it }
        File(root, "system").mkdirs()
        File(root, "system/build.prop").writeText(
            "ro.product.model=ORT Test\nro.build.version.sdk=36\nro.build.version.release=16\n"
        )
        val img = image(root)

        Ext4Reader(img).use { reader ->
            assertEquals(1024, reader.blockSize)
            val inode = reader.lookup("system/build.prop")
            assertNotNull("system/build.prop 应该在镜像里", inode)
            val text = reader.readText("system/build.prop").orEmpty()
            assertTrue(text.contains("ro.product.model=ORT Test"))

            val props = ImageContents.parseProps(text)
            assertEquals("ORT Test", props["ro.product.model"])
            assertTrue(props.containsKey("ro.build.version.sdk"))

            val list = reader.list(reader.root).map { it.name }.toSet()
            assertTrue(list.contains("system"))
        }
    }

    @Test
    fun `hdf config count comes from the vendor image, not from a name`() {
        assumeTrue("没有 mke2fs", tool("mke2fs"))
        val root = File.createTempFile("ext4-", "-vendor").let { it.delete(); it.mkdirs(); it }
        File(root, "etc/hdfconfig").mkdirs()
        File(root, "etc/hdfconfig/device_info.hcb").writeBytes(ByteArray(64))
        File(root, "etc/hdfconfig/audio.hcb").writeBytes(ByteArray(64))
        val img = image(root)

        assertEquals(2, ImageContents.hdfCount(img))
        // 一个没有 hdfconfig 的镜像必须是 0，而不是"看起来像"就当成有。
        val empty = File(root, "empty").apply { mkdirs() }
        val other = image(empty)
        assertEquals(0, ImageContents.hdfCount(other))
    }
}