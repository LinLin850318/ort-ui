package com.ortui

import com.ortui.data.ErofsReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 真实的 lz4 压缩 EROFS（mkfs.erofs 1.8.2，`-zlz4 -b 4096 -C 16384` 生成）。
 * 里面 system/build.prop 28 KB、system/large.txt 144 KB、vendor 里一个 300 字节的 .hcb。
 */
class ErofsCompressedTest {

    private fun fixture(name: String): File {
        val url = javaClass.classLoader!!.getResource(name)
            ?: error("找不到夹具 $name")
        return File(url.toURI())
    }

    @Test
    fun reads_compressed_build_prop() {
        ErofsReader(fixture("erofs-lz4.img")).use { erofs ->
            assertTrue("镜像应被识别为压缩 erofs", erofs.compressed)
            val text = erofs.readText("/system/build.prop")
            assertTrue("读不到 build.prop", text != null)
            assertTrue(text!!.contains("ro.build.version.sdk=34"))
            assertTrue(text.contains("ro.ort.long.prop.399=value-399-"))
            assertEquals(28_656, text.toByteArray().size)
        }
    }

    @Test
    fun reads_multi_cluster_file_byte_exact() {
        ErofsReader(fixture("erofs-lz4.img")).use { erofs ->
            val bytes = erofs.readBytes(erofs.lookup("/system/large.txt")!!, 200_000)
            assertEquals(144_000, bytes!!.size)
            val head = String(bytes.copyOfRange(0, 35))
            assertEquals("line of text for compression test 0", head)
            // 每一行都一样，解压要是错位这里就对不上。
            val tail = String(bytes.copyOfRange(bytes.size - 36, bytes.size))
            assertEquals("line of text for compression test 0\n", tail)
        }
    }

    @Test
    fun reads_small_hcb_inside_vendor() {
        ErofsReader(fixture("erofs-lz4.img")).use { erofs ->
            val text = erofs.readText("/vendor/etc/hdfconfig/hdf_devices.hcb")
            assertEquals("hcb".repeat(100), text)
        }
    }

    @Test
    fun compressed_flag_reports_cluster_and_algorithm() {
        ErofsReader(fixture("erofs-lz4.img")).use { erofs ->
            val info = erofs.compressionOf(erofs.lookup("/system/build.prop")!!)
            assertEquals("lz4", info?.algorithm)
            assertEquals(4 * 1024, info?.clusterBytes)
        }
    }
}
