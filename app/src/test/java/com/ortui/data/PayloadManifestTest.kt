package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * A payload.bin built here, byte for byte, from update_engine's public layout:
 *   magic(4) version(8) manifest_size(8) [metadata_signature_size(4)] manifest signature data
 * A vendor ROM failed with "protobuf 长度越界" because the signature size was read after the
 * manifest instead of before it, so every field after the first 20 bytes was misaligned.
 */
class PayloadManifestTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        while (true) {
            val b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(b)
                return out.toByteArray()
            }
            out.write(b or 0x80)
        }
    }

    private fun key(field: Int, wire: Int): ByteArray = varint(((field shl 3) or wire).toLong())

    private fun lenField(field: Int, value: ByteArray): ByteArray =
        key(field, 2) + varint(value.size.toLong()) + value

    private fun intField(field: Int, value: Long): ByteArray = key(field, 0) + varint(value)

    private fun extent(start: Long, blocks: Long): ByteArray =
        intField(1, start) + intField(2, blocks)

    private fun operation(type: Int, offset: Long, length: Long, dst: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(intField(1, type.toLong()))
        out.write(intField(2, offset))
        out.write(intField(3, length))
        dst.forEach { out.write(lenField(6, it)) }
        return out.toByteArray()
    }

    private fun partition(name: String, size: Long, ops: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(lenField(1, name.toByteArray()))
        out.write(lenField(5, intField(1, size)))
        ops.forEach { out.write(lenField(8, it)) }
        return out.toByteArray()
    }

    /** The metadata for one 4 KB `system` partition made of one REPLACE op with `data`. */
    private fun manifest(data: ByteArray, padding: Int = 0): ByteArray {
        val ops = listOf(operation(0, 0, data.size.toLong(), listOf(extent(0, 1))))
        val body = ByteArrayOutputStream()
        body.write(intField(3, 4096))
        body.write(lenField(13, partition("system", 4096, ops)))
        val bytes = body.toByteArray()
        return if (padding == 0) bytes else bytes + ByteArray(padding)
    }

    private fun payload(
        version: Long,
        manifestBytes: ByteArray,
        data: ByteArray,
        signature: Int = 0
    ): File {
        val file = tmp.newFile("payload.bin")
        file.outputStream().use { out ->
            out.write("CrAU".toByteArray())
            out.write(java.nio.ByteBuffer.allocate(8).putLong(version).array())
            out.write(java.nio.ByteBuffer.allocate(8).putLong(manifestBytes.size.toLong()).array())
            if (version >= 2) {
                out.write(java.nio.ByteBuffer.allocate(4).putInt(signature).array())
            }
            out.write(manifestBytes)
            if (version >= 2 && signature > 0) out.write(ByteArray(signature) { 0x5A })
            out.write(data)
        }
        return file
    }

    private val data = ByteArray(4096) { (it % 251).toByte() }

    @Test fun readsVersion2HeaderWithSignatureSizeBeforeManifest() {
        val file = payload(2, manifest(data), data, signature = 300)
        val extractor = PayloadExtractor(file, tmp.newFolder("out"))
        val parts = extractor.listPartitions()
        assertEquals(1, parts.size)
        assertEquals("system", parts[0].name)
        assertEquals(4096L, parts[0].size)
    }

    @Test fun extractsReplaceOpFromVersion2Payload() {
        val file = payload(2, manifest(data), data, signature = 0)
        val out = tmp.newFolder("out2")
        val result = PayloadExtractor(file, out).extract()
        assertEquals(1, result.size)
        assertTrue(result[0].supported)
        assertTrue(data.contentEquals(File(out, "system.img").readBytes()))
    }

    @Test fun zeroOperationsBecomeHolesInsteadOfGigabytesOfWrites() {
        val ops = listOf(
            operation(0, 0, data.size.toLong(), listOf(extent(0, 1))),
            // system_ext in the wild is mostly this: blocks the payload never carries.
            operation(6, 0, 0, listOf(extent(1, 4096)))
        )
        val body = ByteArrayOutputStream()
        body.write(intField(3, 4096))
        body.write(lenField(13, partition("system_ext", 4097L * 4096, ops)))
        val file = payload(2, body.toByteArray(), data)
        val out = tmp.newFolder("out-zero")
        val result = PayloadExtractor(file, out).extract()
        assertTrue(result.single().supported)
        val image = File(out, "system_ext.img")
        assertEquals(4097L * 4096, image.length())
        image.inputStream().use { input ->
            val head = ByteArray(4096)
            input.read(head)
            assertTrue(data.contentEquals(head))
            val tail = ByteArray(16)
            input.skip(4096L * 4095)
            input.read(tail)
            assertTrue(tail.all { it == 0.toByte() })
        }
    }

    @Test fun anOperationPastTheEndOfThePayloadIsReportedNotHang() {
        val ops = listOf(operation(0, 0, 65536, listOf(extent(0, 16))))
        val body = ByteArrayOutputStream()
        body.write(intField(3, 4096))
        body.write(lenField(13, partition("system_ext", 65536, ops)))
        val file = payload(2, body.toByteArray(), data)
        val result = PayloadExtractor(file, tmp.newFolder("out-cut")).extract()
        assertTrue(!result.single().supported)
        assertTrue(result.single().note.contains("数据区不完整"))
    }

    @Test fun oneBrokenPartitionDoesNotTakeTheOthersWithIt() {
        val body = ByteArrayOutputStream()
        body.write(intField(3, 4096))
        body.write(lenField(13, partition("system", 4096, listOf(operation(0, 0, data.size.toLong(), listOf(extent(0, 1)))))))
        // A partition whose name length runs past its own bytes: parse fails, the rest must not.
        body.write(lenField(13, byteArrayOf(0x0A, 0x7F, 0x01)))
        val file = payload(2, body.toByteArray(), data)
        val out = tmp.newFolder("out-broken")
        val result = PayloadExtractor(file, out).extract()
        val system = result.firstOrNull { it.name == "system" }
        assertTrue(system != null && system.supported)
        assertTrue(result.any { !it.supported && it.note.contains("元数据") })
        assertTrue(data.contentEquals(File(out, "system.img").readBytes()))
    }

    @Test fun readsVersion1HeaderWithoutSignatureSize() {
        val file = payload(1, manifest(data), data)
        val parts = PayloadExtractor(file, tmp.newFolder("out3")).listPartitions()
        assertEquals("system", parts.single().name)
    }

    @Test fun toleratesZeroPaddingAtTheEndOfTheMetadata() {
        val file = payload(2, manifest(data, padding = 64), data)
        val parts = PayloadExtractor(file, tmp.newFolder("out4")).listPartitions()
        assertEquals("system", parts.single().name)
    }

    @Test fun reportsTheOffendingOffsetInsteadOfAPlainOverflow() {
        val broken = manifest(data).copyOf().also {
            // Turn the partition length into a length that runs past the buffer.
            val at = it.indexOfFirst { b -> b == 0x6A.toByte() }
            if (at >= 0 && at + 2 < it.size) {
                it[at + 1] = 0x7F
                it[at + 2] = 0x7F
            }
        }
        val file = payload(2, broken, data)
        val error = runCatching { PayloadExtractor(file, tmp.newFolder("out5")).listPartitions() }
            .exceptionOrNull()
        assertTrue(error is PayloadExtractor.ManifestException)
        assertTrue(error!!.message!!.contains("偏移"))
    }

    /** 厂商 payload 里 modem 那条 XZ 流卡住是常态：默认跳过，且不生成半张镜像。 */
    private fun twoPartitions(): File {
        val body = ByteArrayOutputStream()
        body.write(intField(3, 4096))
        body.write(lenField(13, partition("system", 4096, listOf(operation(0, 0, data.size.toLong(), listOf(extent(0, 1)))))))
        body.write(lenField(13, partition("modem", 4096, listOf(operation(0, 0, data.size.toLong(), listOf(extent(0, 1)))))))
        return payload(2, body.toByteArray(), data + data)
    }

    @Test fun modemIsSkippedByDefault() {
        val out = tmp.newFolder("out-modem")
        val result = PayloadExtractor(twoPartitions(), out).extract()
        val modem = result.first { it.name == "modem" }
        assertTrue(modem.supported)
        assertTrue(modem.note.contains("已跳过"))
        assertTrue(!File(out, "modem.img").exists())
        assertTrue(File(out, "system.img").exists())
    }

    @Test fun modemCanStillBeAskedFor() {
        val out = tmp.newFolder("out-modem2")
        val result = PayloadExtractor(twoPartitions(), out).extract(includeOptional = true)
        assertTrue(result.first { it.name == "modem" }.note.contains("raw"))
        assertTrue(File(out, "modem.img").exists())
    }

    @Test fun brokenCompressedPartitionSaysWhichOpsItHad() {
        // type 8 = REPLACE_XZ，但数据不是 xz：解压立刻失败，说明里要带操作类型统计。
        val body = ByteArrayOutputStream()
        body.write(intField(3, 4096))
        body.write(lenField(13, partition("modem", 8192, listOf(operation(8, 0, data.size.toLong(), listOf(extent(0, 2)))))))
        val file = payload(2, body.toByteArray(), data)
        val result = PayloadExtractor(file, tmp.newFolder("out-xz-bad"))
            .extract(includeOptional = true)
        val modem = result.first { it.name == "modem" }
        assertTrue(!modem.supported)
        assertTrue(modem.note.contains("操作类型"))
    }

    @Test fun optionalNamesCoverAbAndSlotSuffixes() {
        assertTrue(PayloadExtractor.isOptional("modem"))
        assertTrue(PayloadExtractor.isOptional("modem_ab"))
        assertTrue(PayloadExtractor.isOptional("modem_a"))
        assertTrue(PayloadExtractor.isOptional("modem_b"))
        assertTrue(PayloadExtractor.isOptional("tz_ab"))
        assertTrue(!PayloadExtractor.isOptional("system"))
        assertTrue(!PayloadExtractor.isOptional("vendor"))
        assertTrue(!PayloadExtractor.isOptional("boot"))
    }

    /**
     * 向导分区清单全靠这个：从 zip 流里只读 payload 头部，就把 my_product 这种厂商
     * 变体也列出来。以前只能列一行「全部系统分区」，用户以为包识别不出分区。
     */
    @Test fun peekPartitionsListsVendorVariantsWithoutReadingData() {
        val body = ByteArrayOutputStream()
        body.write(intField(3, 4096))
        body.write(lenField(13, partition("system", 3L * 1024 * 1024 * 1024, emptyList())))
        body.write(lenField(13, partition("my_product", 2L * 1024 * 1024, emptyList())))
        body.write(lenField(13, partition("boot", 96L * 1024 * 1024, emptyList())))
        val file = payload(2, body.toByteArray(), ByteArray(0), signature = 64)
        val parts = file.inputStream().use { PayloadExtractor.peekPartitions(it) }
        assertEquals(listOf("system", "my_product", "boot"), parts.map { it.name })
        assertEquals(2L * 1024 * 1024, parts.first { it.name == "my_product" }.size)
        assertEquals(3L * 1024 * 1024 * 1024, parts.first { it.name == "system" }.size)
    }

    @Test fun peekPartitionsSurvivesTrailingZeroPadding() {
        val body = ByteArrayOutputStream()
        body.write(intField(3, 4096))
        body.write(lenField(13, partition("vendor", 8192, emptyList())))
        val file = payload(2, body.toByteArray() + ByteArray(64), ByteArray(0))
        val parts = file.inputStream().use { PayloadExtractor.peekPartitions(it) }
        assertEquals(listOf("vendor"), parts.map { it.name })
    }
}
