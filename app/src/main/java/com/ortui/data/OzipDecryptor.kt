// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * OPPO / realme / OnePlus `.ozip` 解密（`OPPOENCRYPT!` 单文件格式）。
 *
 * 格式（公开逆向结果，见 bkerler/oppo_ozip_decrypt 与 wfjsw 的 OZIP 规格）：
 * - 0x0000 起 0x1050 字节头：magic `OPPOENCRYPT!`、0x0C 版本字段、
 *   0x10 明文大小（16 字节 ASCII 十进制）、0x20 SHA-1（40 字节 ASCII hex）、
 *   0x50 变体/OTA 说明文本；
 * - 0x1050 起是数据，每 0x4010 字节一块：前 16 字节 AES-128-ECB 加密，
 *   后 0x4000 字节是明文；
 * - 密钥不写在文件里：用候选密钥试解第一块，明文以 zip（PK）、
 *   Android boot（ANDR）或 vbmeta（AVB0）开头即命中。
 *
 * 只支持独立 `OPPOENCRYPT!` 文件；外层是 zip、逐文件加密的打包方式（mode 2）
 * 会给出明确错误。密钥列表来自公开的 oppo_ozip_decrypt（MIT，
 * 原作者 B. Kerler），仅用于用户自己持有的固件。
 */
object OzipDecryptor {

    const val MAGIC = "OPPOENCRYPT!"
    const val HEADER_SIZE = 0x1050

    private const val PLAIN_BLOCK = 0x4000
    private const val STRIDE = 0x4010

    /**
     * 公开的 OPPO / realme OZIP AES-128 密钥（十六进制）。
     * 来源：https://github.com/bkerler/oppo_ozip_decrypt（MIT，B. Kerler）。
     * 新机型可能使用未收录的密钥，此时会明确报错，而不是猜。
     */
    val DEFAULT_KEYS: List<String> = listOf(
        "D6EECF0AE5ACD4E0E9FE522DE7CE381E", // mnkey
        "D6ECCF0AE5ACD4E0E92E522DE7C1381E", // mkey
        "D6DCCF0AD5ACD4E0292E522DB7C1381E", // realkey（R9s / R11 / Realme XT 等）
        "D7DCCE1AD4AFDCE2393E5161CBDC4321", // testkey
        "D7DBCE2AD4ADDCE1393E5521CBDC4321", // utilkey
        "D7DBCE1AD4AFDCE1393E5121CBDC4321", // R11s 等
        "D4D2CD61D4AFDCE13B5E01221BD14D20", // Find X
        "261CC7131D7C1481294E532DB752381E", // Find X
        "1CA21E12271335AE33AB81B2A7B14622", // Realme 2 Pro
        "D4D2CE11D4AFDCE13B3E0121CBD14D20", // K1
        "1C4C1EA3A12531AE491B21BB31613C11", // Realme 3 Pro / X / 5 Pro / Q
        "1C4C1EA3A12531AE4A1B21BB31C13C21", // Reno 10x zoom / Reno 5G
        "1C4A11A3A12513AE441B23BB31513121", // Reno 2
        "1C4A11A3A12589AE441A23BB31517733", // Realme X2
        "1C4A11A3A22513AE541B53BB31513121", // Realme 5
        "2442CE821A4F352E33AE81B22BC1462E", // R17 Pro
        "14C2CD6214CFDC2733AE81B22BC1462C", // A3s / A5s
        "1E38C1B72D522E29E0D4ACD50ACFDCD6",
        "12341EAAC4C123CE193556A1BBCC232D",
        "2143DCCB21513E39E1DCAFD41ACEDBD7",
        "2D23CCBBA1563519CE23C1C4AA1E3412", // A77
        "172B3E14E46F3CE13E2B5121CBDC4321", // Realme 1
        "ACAA1E12A71431CE4A1B21BBA1C1C6A2", // Realme U1
        "ACAC1E13A72531AE4A1B22BB31C1CC22", // Realme 3
        "1C4411A3A12533AE441B21BB31613C11", // A1k
        "1C4416A8A42717AE441523B336513121", // Reno 3 / A92 / A72
        "55EEAA33112133AE441B23BB31513121", // Reno Ace
        "ACAC1E13A12531AE4A1B21BB31C13C21", // Reno / K3
        "ACAC1E13A72431AE4A1B22BBA1C1C6A2", // A9
        "12CAC11211AAC3AEA2658690122C1E81", // A1 / A83t
        "1CA21E12271435AE331B81BBA7C14612", // A5s（CPH1909）
        "D1DACF24351CE428A9CE32ED87323216", // Realme 1（备用）
        "A1CC75115CAECB890E4A563CA1AC67C8", // A73（备用）
        "2132321EA2CA86621A11241ABA512722", // Realme 3（备用）
        "22A21E821743E5EE33AE81B227B1462E"  // F3 Plus
    )

    class OzipException(message: String, cause: Throwable? = null) : IOException(message, cause)

    data class Header(
        val version: Int,
        val decryptedSize: Long,
        val sha1: String?,
        val variant: String
    )

    data class Result(
        val output: File,
        val decryptedSize: Long,
        val zip: Boolean,
        val format: ImageFormat,
        val sha1Verified: Boolean,
        val header: Header
    )

    /** 是否是独立 `OPPOENCRYPT!` 格式。 */
    fun isOzip(file: File): Boolean {
        if (!file.isFile || file.length() < 12) return false
        return file.inputStream().use { input ->
            val head = ByteArray(12)
            input.read(head) == 12 && String(head, Charsets.US_ASCII) == MAGIC
        }
    }

    /** 读取并校验 OZIP 头（不解密数据）。损坏/不支持的版本会抛出带原因的 [OzipException]。 */
    fun readHeader(file: File): Header {
        if (!file.isFile) throw OzipException("文件不存在：${file.name}")
        if (file.length() < HEADER_SIZE) {
            throw OzipException("文件只有 ${file.length()} 字节，不足 OZIP 头 $HEADER_SIZE 字节")
        }
        val head = ByteArray(HEADER_SIZE)
        RandomAccessFile(file, "r").use { raf -> raf.readFully(head) }

        if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) {
            throw OzipException(
                "这是外层为 zip、逐文件加密的 OPPO 打包（mode 2），当前只支持 OPPOENCRYPT! 单文件格式；" +
                    "无法安全解密时不伪造结果"
            )
        }
        val magic = String(head, 0, 12, Charsets.US_ASCII)
        if (magic != MAGIC) {
            throw OzipException(
                "不是 OZIP 头：期望 \"$MAGIC\"，实际 ${hex(head, 12)}"
            )
        }
        val version = leInt(head, 12)
        if (version != 0) {
            throw OzipException(
                "不支持的 OZIP 头版本：0x0C 字段=0x${version.toString(16)}，当前只支持 0" +
                    "（公开的 OPPOENCRYPT! 单文件格式）"
            )
        }

        val sizeText = String(head, 0x10, 16, Charsets.US_ASCII).substringBefore('\u0000').trim()
        val decryptedSize = sizeText.toLongOrNull()
            ?: throw OzipException("OZIP 头的明文大小字段无效：\"$sizeText\"")
        if (decryptedSize <= 0) throw OzipException("OZIP 头声明明文大小 $decryptedSize 字节，无效")
        val dataLength = file.length() - HEADER_SIZE
        if (decryptedSize > dataLength) {
            throw OzipException(
                "OZIP 头声明明文 $decryptedSize 字节，但数据区只有 $dataLength 字节（文件截断或头部损坏）"
            )
        }

        val shaText = String(head, 0x20, 40, Charsets.US_ASCII).substringBefore('\u0000').trim()
        val sha1 = shaText.takeIf { it.matches(Regex("[0-9a-fA-F]{40}")) }?.lowercase()

        val variant = head.copyOfRange(0x50, HEADER_SIZE)
            .let { bytes ->
                var end = 0
                while (end < bytes.size && bytes[end] != 0.toByte()) end++
                String(bytes, 0, end, Charsets.UTF_8)
            }
            .trim()
            .take(2000)

        return Header(version, decryptedSize, sha1, variant)
    }

    /**
     * 解密 [input] 到 [output]。成功返回结果；密钥不匹配、数据截断或
     * 头部 SHA-1 校验失败都会抛出 [OzipException]，并删除半成品输出。
     */
    fun decrypt(input: File, output: File, keys: List<String> = DEFAULT_KEYS): Result {
        if (input.absoluteFile == output.absoluteFile) {
            throw OzipException("输入和输出不能是同一个文件")
        }
        val header = readHeader(input)
        val keyHex = findKey(input, keys)
        val key = hexToBytes(keyHex)
        output.parentFile?.mkdirs()

        val digest = MessageDigest.getInstance("SHA-1")
        try {
            RandomAccessFile(input, "r").use { source ->
                source.seek(HEADER_SIZE.toLong())
                output.outputStream().buffered(256 * 1024).use { out ->
                    val cipher = Cipher.getInstance("AES/ECB/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
                    val encrypted = ByteArray(16)
                    val plain = ByteArray(PLAIN_BLOCK)
                    var remaining = header.decryptedSize
                    while (remaining > 0) {
                        source.readFully(encrypted)
                        val decrypted = cipher.doFinal(encrypted)
                        val takeEncrypted = minOf(remaining, 16L).toInt()
                        out.write(decrypted, 0, takeEncrypted)
                        digest.update(decrypted, 0, takeEncrypted)
                        remaining -= takeEncrypted
                        if (remaining > 0) {
                            val want = minOf(remaining, PLAIN_BLOCK.toLong()).toInt()
                            source.readFully(plain, 0, want)
                            out.write(plain, 0, want)
                            digest.update(plain, 0, want)
                            remaining -= want
                        }
                    }
                }
            }
        } catch (e: Exception) {
            output.delete()
            if (e is OzipException) throw e
            if (e is java.io.EOFException) {
                throw OzipException(
                    "OZIP 数据区截断：头部声明明文 ${header.decryptedSize} 字节，但数据不足", e
                )
            }
            throw OzipException("OZIP 解密失败：${e.message ?: e.javaClass.simpleName}", e)
        }

        val actualSha1 = digest.digest().joinToString("") { "%02x".format(it) }
        if (header.sha1 != null && header.sha1 != actualSha1) {
            output.delete()
            throw OzipException(
                "OZIP 解密结果 SHA-1 校验失败：头部 ${header.sha1}，实际 $actualSha1；" +
                    "文件可能损坏，或该版本头部记录的不是明文哈希"
            )
        }

        val zip = isZip(output)
        val format = if (zip) ImageFormat.RAW else UnpackFormats.detect(output)
        return Result(
            output = output,
            decryptedSize = header.decryptedSize,
            zip = zip,
            format = format,
            sha1Verified = header.sha1 != null,
            header = header
        )
    }

    private fun findKey(input: File, keys: List<String>): String {
        val probe = ByteArray(16)
        try {
            RandomAccessFile(input, "r").use { source ->
                source.seek(HEADER_SIZE.toLong())
                source.readFully(probe)
            }
        } catch (e: Exception) {
            throw OzipException("OZIP 数据区不足 16 字节，无法识别密钥", e)
        }
        keys.forEach { hex ->
            val bytes = runCatching { hexToBytes(hex) }.getOrNull() ?: return@forEach
            if (bytes.size != 16) return@forEach
            val decrypted = decryptBlock(bytes, probe)
            if (looksLikeKnownStart(decrypted)) return hex
        }
        throw OzipException(
            "无法匹配内置 AES 密钥：OZIP 数据头不是已知的 zip / Android boot / vbmeta 明文。" +
                "该机型可能需要从 recovery 或 libapplypatch_jni.so 提取密钥。"
        )
    }

    private fun decryptBlock(key: ByteArray, block: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(block)
    }

    private fun looksLikeKnownStart(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        fun startsWith(vararg expected: Int): Boolean =
            expected.indices.all { bytes[it].toInt() and 0xFF == expected[it] }
        return startsWith(0x50, 0x4B, 0x03, 0x04) || // zip
            startsWith(0x41, 0x56, 0x42, 0x30) || // vbmeta / AVB0
            startsWith(0x41, 0x4E, 0x44, 0x52)    // Android boot / ANDROID!
    }

    private fun isZip(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        return file.inputStream().use { input ->
            val head = ByteArray(4)
            input.read(head) == 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
                (head[2].toInt() == 3 || head[2].toInt() == 5)
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        if (hex.length % 2 != 0) throw IllegalArgumentException("十六进制长度不是偶数：${hex.length}")
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val high = Character.digit(hex[i * 2], 16)
            val low = Character.digit(hex[i * 2 + 1], 16)
            if (high < 0 || low < 0) throw IllegalArgumentException("非法十六进制字符：$hex")
            out[i] = ((high shl 4) or low).toByte()
        }
        return out
    }

    private fun hex(bytes: ByteArray, length: Int): String {
        val n = minOf(length, bytes.size)
        return (0 until n).joinToString("") { "%02X".format(bytes[it]) }
    }

    private fun leInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
