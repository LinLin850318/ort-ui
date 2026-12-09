package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** 单文件镜像格式识别（纯 JVM）。 */
class UnpackFormatsTest {

    private fun temp(bytes: ByteArray): File =
        Files.createTempFile("format", ".bin").toFile().apply { writeBytes(bytes) }

    private fun run(name: String, bytes: ByteArray, expected: ImageFormat) {
        val file = temp(bytes)
        try {
            assertEquals(name, expected, UnpackFormats.detect(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `qcow2 magic`() = run(
        "qcow2",
        "QFI\u00fb".toByteArray(StandardCharsets.ISO_8859_1) + ByteArray(64),
        ImageFormat.QCOW2
    )

    @Test
    fun `vhdx magic`() = run(
        "vhdx",
        "vhdxfile".toByteArray() + ByteArray(64),
        ImageFormat.VHDX
    )

    @Test
    fun `vmdk magic`() = run(
        "vmdk",
        "KDMV".toByteArray() + ByteArray(64),
        ImageFormat.VMDK
    )

    @Test
    fun `vdi magic`() = run(
        "vdi",
        byteArrayOf(0x7F, 0x10, 0xDA.toByte(), 0xBE.toByte()) + ByteArray(64),
        ImageFormat.VDI
    )

    @Test
    fun `vhd footer`() {
        val bytes = ByteArray(1024)
        "conectix".toByteArray().copyInto(bytes, 512)
        run("vhd", bytes, ImageFormat.VHD)
    }

    @Test
    fun `iso9660 magic`() {
        val bytes = ByteArray(0x8006)
        "CD001".toByteArray().copyInto(bytes, 0x8001)
        run("iso", bytes, ImageFormat.ISO)
    }

    @Test
    fun `unknown data is raw`() = run("raw", ByteArray(4096) { 3 }, ImageFormat.RAW)
}
