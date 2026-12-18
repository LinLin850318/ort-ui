// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OPPO Find X10 Pro Max（PMX110 17.0.2.301）全量包的 manifest 把 PartitionInfo 放在字段 7，
 * 标准 AOSP 包放在字段 5。旧代码只认 5，整包每个分区 size=0：
 * 向导里全显示「—」，解包进度总量退化成 1 字节，百分比一进 odm 就饱和在 61% 不动。
 */
class PayloadPartitionInfoTest {

    private fun varint(value: Long): ByteArray {
        var v = value
        val out = ByteArrayOutputStream()
        while (true) {
            val b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(b)
                break
            }
            out.write(b or 0x80)
        }
        return out.toByteArray()
    }

    private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())

    private fun bytesField(field: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag(field, 2))
        out.write(varint(payload.size.toLong()))
        out.write(payload)
        return out.toByteArray()
    }

    private fun varintField(field: Int, value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag(field, 0))
        out.write(varint(value))
        return out.toByteArray()
    }

    /** PartitionInfo{size=1, hash=2}，字段号由调用方决定。 */
    private fun partitionInfo(size: Long, infoField: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(varintField(1, size))
        out.write(bytesField(2, ByteArray(32) { 7 }))
        return bytesField(infoField, out.toByteArray())
    }

    private fun manifest(infoField: Int): ByteArray {
        val part = ByteArrayOutputStream().apply {
            write(bytesField(1, "odm".toByteArray()))
            write(partitionInfo(4_442_963_968L, infoField))
            // REPLACE_XZ，data_offset 0，data_length 4096，dst extent 0..512 块
            val extent = ByteArrayOutputStream().apply {
                write(varintField(1, 0))
                write(varintField(2, 512))
            }.toByteArray()
            val op = ByteArrayOutputStream().apply {
                write(varintField(1, 8))
                write(varintField(2, 0))
                write(varintField(3, 4096))
                write(bytesField(6, extent))
            }.toByteArray()
            write(bytesField(8, op))
        }.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(varintField(3, 4096))
        out.write(bytesField(13, part))
        return out.toByteArray()
    }

    private fun payloadFile(infoField: Int): File {
        val man = manifest(infoField)
        val header = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
            .put("CrAU".toByteArray())
            .putLong(2)                 // version
            .putLong(man.size.toLong()) // manifest_size
            .putInt(0)                  // metadata_signature_size
            .array()
        val tail = ByteArray(4096)      // 一页数据，够跑 manifest 解析
        val f = File.createTempFile("payload-$infoField", ".bin")
        f.outputStream().use { it.write(header); it.write(man); it.write(tail) }
        f.deleteOnExit()
        return f
    }

    @Test
    fun readsSizeFromStandardField5() {
        val parts = PayloadExtractor(payloadFile(5), File(System.getProperty("java.io.tmpdir"))).listPartitions()
        assertEquals(1, parts.size)
        assertEquals("odm", parts[0].name)
        assertEquals(4_442_963_968L, parts[0].size)
    }

    @Test
    fun readsSizeFromVendorField7() {
        val parts = PayloadExtractor(payloadFile(7), File(System.getProperty("java.io.tmpdir"))).listPartitions()
        assertEquals(1, parts.size)
        assertEquals("odm", parts[0].name)
        assertEquals(4_442_963_968L, parts[0].size)
    }

    @Test
    fun peekSeesVendorSizeFromZipStream() {
        val parts = PayloadExtractor.peekPartitions(payloadFile(7).inputStream())
        assertEquals(1, parts.size)
        assertEquals(4_442_963_968L, parts[0].size)
        assertTrue(parts[0].size > 0)
    }
}