package com.ortui

import com.ortui.data.ImageFormat
import com.ortui.data.OzipDecryptor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 用同一套公开算法（AES-128-ECB 头块 + 明文块）自造加密样本做 round-trip。
 * 仓库里没有、也不提交真实的 .ozip 固件；真实样本上的行为在 PR 里注明未验证。
 */
class OzipDecryptorTest {

    private val keyHex = "000102030405060708090A0B0C0D0E0F"

    @Test
    fun `round trip decrypts synthetic ozip and verifies sha1`() {
        withTempDir { dir ->
            val content = zipBytes()
            val ozip = File(dir, "sample.ozip")
            writeOzip(ozip, content, keyHex)
            val out = File(dir, "out.bin")
            val result = OzipDecryptor.decrypt(ozip, out, keys = listOf(keyHex))
            assertTrue(result.zip)
            assertTrue(result.sha1Verified)
            assertEquals(content.size.toLong(), result.decryptedSize)
            assertArrayEquals(content, out.readBytes())
            ZipFile(out).use { zip -> assertEquals(1, zip.size()) }
        }
    }

    @Test
    fun `boot image content is detected as bootable`() {
        withTempDir { dir ->
            val content = "ANDROID!".toByteArray(Charsets.US_ASCII) + ByteArray(64)
            val ozip = File(dir, "boot.ozip")
            writeOzip(ozip, content, keyHex)
            val out = File(dir, "boot.img")
            val result = OzipDecryptor.decrypt(ozip, out, keys = listOf(keyHex))
            assertFalse(result.zip)
            assertEquals(ImageFormat.BOOT, result.format)
            assertArrayEquals(content, out.readBytes())
        }
    }

    @Test
    fun `header exposes declared size and variant text`() {
        withTempDir { dir ->
            val content = zipBytes()
            val ozip = File(dir, "sample.ozip")
            writeOzip(ozip, content, keyHex)
            val header = OzipDecryptor.readHeader(ozip)
            assertEquals(0, header.version)
            assertEquals(content.size.toLong(), header.decryptedSize)
            assertTrue(header.sha1 != null)
            assertTrue(header.variant.contains("version_name=TEST_V1"))
        }
    }

    @Test
    fun `unknown key reports a clear error`() {
        withTempDir { dir ->
            val ozip = File(dir, "sample.ozip")
            writeOzip(ozip, zipBytes(), keyHex)
            val error = assertThrows(OzipDecryptor.OzipException::class.java) {
                OzipDecryptor.decrypt(ozip, File(dir, "out.bin"), keys = listOf("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF"))
            }
            assertTrue(error.message.orEmpty().contains("密钥"))
            assertFalse(File(dir, "out.bin").exists())
        }
    }

    @Test
    fun `unsupported header version is rejected with reason`() {
        withTempDir { dir ->
            val ozip = File(dir, "sample.ozip")
            writeOzip(ozip, zipBytes(), keyHex, version = 1)
            val error = assertThrows(OzipDecryptor.OzipException::class.java) {
                OzipDecryptor.readHeader(ozip)
            }
            assertTrue(error.message.orEmpty().contains("版本"))
        }
    }

    @Test
    fun `truncated data is rejected from the header`() {
        withTempDir { dir ->
            val content = zipBytes()
            val ozip = File(dir, "sample.ozip")
            writeOzip(ozip, content, keyHex, truncateBytes = content.size)
            val error = assertThrows(OzipDecryptor.OzipException::class.java) {
                OzipDecryptor.readHeader(ozip)
            }
            assertTrue(error.message.orEmpty().contains("数据区"))
        }
    }

    @Test
    fun `sha1 mismatch deletes output and fails`() {
        withTempDir { dir ->
            val ozip = File(dir, "sample.ozip")
            writeOzip(ozip, zipBytes(), keyHex, sha1Override = "0".repeat(40))
            val out = File(dir, "out.bin")
            val error = assertThrows(OzipDecryptor.OzipException::class.java) {
                OzipDecryptor.decrypt(ozip, out, keys = listOf(keyHex))
            }
            assertTrue(error.message.orEmpty().contains("SHA-1"))
            assertFalse(out.exists())
        }
    }

    @Test
    fun `bad magic is rejected`() {
        withTempDir { dir ->
            val file = File(dir, "bad.ozip")
            file.writeBytes(ByteArray(0x1050))
            val error = assertThrows(OzipDecryptor.OzipException::class.java) {
                OzipDecryptor.readHeader(file)
            }
            assertTrue(error.message.orEmpty().contains("OZIP"))
            assertFalse(OzipDecryptor.isOzip(file))
        }
    }

    @Test
    fun `outer zip ozip is rejected as mode 2`() {
        withTempDir { dir ->
            val file = File(dir, "outer.ozip")
            file.writeBytes(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + ByteArray(0x1050))
            val error = assertThrows(OzipDecryptor.OzipException::class.java) {
                OzipDecryptor.readHeader(file)
            }
            assertTrue(error.message.orEmpty().contains("mode 2"))
        }
    }

    // ---- 合成 OZIP：与解密器相同的公开算法 ----

    private fun writeOzip(
        file: File,
        content: ByteArray,
        keyHex: String,
        version: Int = 0,
        sha1Override: String? = null,
        truncateBytes: Int = 0
    ) {
        val header = ByteArray(0x1050)
        "OPPOENCRYPT!".toByteArray(Charsets.US_ASCII).copyInto(header, 0)
        putLeInt(header, 12, version)
        content.size.toString().toByteArray(Charsets.US_ASCII).copyInto(header, 0x10)
        (sha1Override ?: sha1Hex(content)).toByteArray(Charsets.US_ASCII).copyInto(header, 0x20)
        "ota-id=TEST\nversion_name=TEST_V1\npatch_type=1".toByteArray(Charsets.UTF_8).copyInto(header, 0x50)

        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hexToBytes(keyHex), "AES"))
        val data = ByteArrayOutputStream()
        var pos = 0
        while (pos < content.size) {
            val encryptedLength = minOf(16, content.size - pos)
            val block = ByteArray(16)
            content.copyInto(block, 0, pos, pos + encryptedLength)
            data.write(cipher.doFinal(block))
            pos += encryptedLength
            val plainLength = minOf(0x4000, content.size - pos)
            data.write(content, pos, plainLength)
            pos += plainLength
        }
        val full = header + data.toByteArray()
        file.writeBytes(
            if (truncateBytes > 0) full.copyOfRange(0, (full.size - truncateBytes).coerceAtLeast(0)) else full
        )
    }

    private fun zipBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("system.img"))
            zip.write(ByteArray(5000) { (it % 97).toByte() })
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    private fun sha1Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[i * 2], 16) shl 4) or Character.digit(hex[i * 2 + 1], 16)).toByte()
        }

    private fun putLeInt(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("ort-ozip").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
