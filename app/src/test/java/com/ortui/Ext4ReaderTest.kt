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

    /** 单测进程的 PATH 里常常没有 /usr/sbin，所以按绝对路径找，找不到才算没有。 */
    private fun mke2fs(): String? = listOf(
        "/usr/sbin/mke2fs", "/sbin/mke2fs", "/usr/bin/mke2fs", "/bin/mke2fs"
    ).firstOrNull { File(it).canExecute() }

    private fun image(root: File): File {
        // 镜像必须写在源目录之外：写在里面 mke2fs 会把自己当素材拷，直接块不足。
        val img = File(root.parentFile ?: root, "img-${System.nanoTime()}.ext4")
        val ok = runCatching {
            ProcessBuilder(
                mke2fs()!!, "-q", "-t", "ext4", "-b", "1024", "-d", root.absolutePath,
                "-F", img.absolutePath, "16384"
            ).redirectErrorStream(true).start().waitFor()
        }.getOrDefault(-1)
        assumeTrue("mke2fs 不可用", ok == 0 && img.length() > 0)
        return img
    }

    @Test
    fun `build prop inside the image is read the way the importer needs it`() {
        assumeTrue("没有 mke2fs", mke2fs() != null)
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
        assumeTrue("没有 mke2fs", mke2fs() != null)
        val root = File.createTempFile("ext4-", "-vendor").let { it.delete(); it.mkdirs(); it }
        File(root, "etc/hdfconfig").mkdirs()
        File(root, "etc/hdfconfig/device_info.hcb").writeBytes(ByteArray(64))
        File(root, "etc/hdfconfig/audio.hcb").writeBytes(ByteArray(64))
        val img = image(root)

        assertEquals(2, ImageContents.hdfCount(img))

        // 目录存在但里面没有 .hcb：0，表示"HDF 配置不完整"。
        val bare = File.createTempFile("ext4-", "-bare").let { it.delete(); it.mkdirs(); it }
        File(bare, "etc/hdfconfig").mkdirs()
        assertEquals(0, ImageContents.hdfCount(image(bare)))

        // 根本没有 hdfconfig 目录：-1，表示"没有/读不到"，不是"有 0 个"。
        val none = File.createTempFile("ext4-", "-none").let { it.delete(); it.mkdirs(); it }
        assertEquals(-1, ImageContents.hdfCount(image(none)))
    }
}