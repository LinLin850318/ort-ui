package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class OzipDecryptorTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun decryptsSyntheticOzipWithPublicKey() {
        val keyHex = "D6EECF0AE5ACD4E0E9FE522DE7CE381E"
        val plain = ByteArray(48) { it.toByte() }
        plain[0] = 'P'.code.toByte()
        plain[1] = 'K'.code.toByte()
        plain[2] = 3
        plain[3] = 4

        val file = temp.newFile("test.ozip")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0x1050L + 16L + 32L)
            raf.seek(0)
            raf.write(OzipDecryptor.MAGIC.toByteArray(Charsets.US_ASCII))
            raf.seek(0x10)
            raf.write("48".padEnd(16, '\u0000').toByteArray(Charsets.US_ASCII))
            raf.seek(0x1050)
            val key = keyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            raf.write(cipher.doFinal(plain.copyOf(16)))
            raf.write(plain.copyOfRange(16, 48))
        }

        val out = temp.newFile("test.zip")
        val result = OzipDecryptor.decrypt(file, out)
        assertTrue(result.keyName.isNotBlank())
        assertEquals(48L, result.output.length())
        assertEquals('P'.code.toByte(), result.output.readBytes()[0])
        assertEquals('K'.code.toByte(), result.output.readBytes()[1])
    }

    @Test(expected = OzipException::class)
    fun unknownKeyFailsExplicitly() {
        val file = temp.newFile("unknown.ozip")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0x1050L + 16L)
            raf.write(OzipDecryptor.MAGIC.toByteArray(Charsets.US_ASCII))
            raf.seek(0x10)
            raf.write("16".padEnd(16, '\u0000').toByteArray(Charsets.US_ASCII))
            raf.seek(0x1050)
            raf.write(ByteArray(16) { 0x41 })
        }
        OzipDecryptor.decrypt(file, temp.newFile("bad.zip"))
    }
}
