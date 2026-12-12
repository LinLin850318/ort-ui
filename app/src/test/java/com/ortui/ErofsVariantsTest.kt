package com.ortui

import com.ortui.data.ErofsReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 同一份内容、不同 mkfs 参数产出的三种 erofs：单块压缩簇、老式索引、packed inode。 */
class ErofsVariantsTest {

    private fun fixture(name: String) = File(javaClass.classLoader!!.getResource(name)!!.toURI())

    private fun check(image: String) {
        ErofsReader(fixture(image)).use { erofs ->
            val prop = erofs.readText("/system/build.prop") ?: error("$image 读不到 build.prop")
            assertTrue("$image build.prop 长度 ${prop.length}", prop.length in 27_000..28_700)
            assertTrue(prop.contains("ro.build.version.release=14"))
            val large = erofs.readBytes(erofs.lookup("/system/large.txt")!!, 200_000)!!
            assertEquals("$image large.txt", 144_000, large.size)
            assertEquals("line of text for compression test 0\n", String(large.copyOfRange(0, 36)))
            assertEquals(300, erofs.readBytes(erofs.lookup("/vendor/etc/hdfconfig/hdf_devices.hcb")!!)!!.size)
        }
    }

    @Test
    fun single_block_pcluster() = check("erofs-lz4-1blk.img")

    @Test
    fun legacy_index_layout() = check("erofs-lz4-legacy.img")

    /** 开了 fragments 的镜像：文件整体塞进 packed inode，要明确报出来而不是读到脏数据。 */
    @Test
    fun packed_inode_reports_clearly() {
        ErofsReader(fixture("erofs-fragments.img")).use { erofs ->
            assertTrue(erofs.fragmented)
            val e = runCatching { erofs.readText("/system/build.prop") }.exceptionOrNull()
            assertTrue("应当报片段镜像，而不是抛别的：$e", e is com.ortui.data.ErofsException)
            assertTrue(e!!.message!!.contains("packed inode"))
        }
    }
}
