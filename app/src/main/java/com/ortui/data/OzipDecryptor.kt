package com.ortui.data

import java.io.File
import java.io.RandomAccessFile
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** OZIP 不是已知格式，或找不到对应版本的 AES key。 */
class OzipException(message: String) : Exception(message)

/**
 * OPPO / realme .ozip 的公开格式解密（B. Kerler 公开研究中的 AES-128-ECB 方案）。
 *
 * 这里只实现“整个文件是 OPPOENCRYPT! 容器”的 OTA 形式：
 *   - 前 12 字节 magic `OPPOENCRYPT!`；
 *   - 0x10 处 16 字节 ASCII 十进制明文长度；
 *   - 0x1050 起，每 0x10 字节 AES 块用 16 字节 key 解密，后续 0x3FF0 字节保持原样。
 *
 * 新版 / ZIP 内嵌 OPPOENCRYPT 的包没有公开统一 key，会明确报错，不会假装成功。
 * key 来自公开研究，不是从设备提取的私有密钥。
 */
object OzipDecryptor {

    const val MAGIC = "OPPOENCRYPT!"
    private const val DATA_START = 0x1050L
    private const val BLOCK = 0x4000
    private const val AES_BLOCK = 0x10

    private val publicKeys = listOf(
        "D6EECF0AE5ACD4E0E9FE522DE7CE381E" to "mnkey",
        "D6ECCF0AE5ACD4E0E92E522DE7C1381E" to "mkey",
        "D6DCCF0AD5ACD4E0292E522DB7C1381E" to "realkey",
        "D7DCCE1AD4AFDCE2393E5161CBDC4321" to "testkey",
        "D7DBCE2AD4ADDCE1393E5521CBDC4321" to "utilkey",
        "D7DBCE1AD4AFDCE1393E5121CBDC4321" to "R11s",
        "D4D2CD61D4AFDCE13B5E01221BD14D20" to "FindX",
        "261CC7131D7C1481294E532DB752381E" to "FindX2",
        "1CA21E12271335AE33AB81B2A7B14622" to "Realme2Pro",
        "D4D2CE11D4AFDCE13B3E0121CBD14D20" to "K1",
        "1C4C1EA3A12531AE491B21BB31613C11" to "Realme3Pro/XT",
        "1C4C1EA3A12531AE4A1B21BB31C13C21" to "Reno10x",
        "1C4A11A3A12513AE441B23BB31513121" to "Reno2",
        "1C4A11A3A12589AE441A23BB31517733" to "RealmeX2",
        "1C4A11A3A22513AE541B53BB31513121" to "Realme5",
        "2442CE821A4F352E33AE81B22BC1462E" to "R17Pro",
        "14C2CD6214CFDC2733AE81B22BC1462C" to "A3s",
        "1E38C1B72D522E29E0D4ACD50ACFDCD6" to "extra1",
        "12341EAAC4C123CE193556A1BBCC232D" to "extra2",
        "2143DCCB21513E39E1DCAFD41ACEDBD7" to "extra3",
        "2D23CCBBA1563519CE23C1C4AA1E3412" to "A77",
        "172B3E14E46F3CE13E2B5121CBDC4321" to "Realme1",
        "ACAA1E12A71431CE4A1B21BBA1C1C6A2" to "RealmeU1",
        "ACAC1E13A72531AE4A1B22BB31C1CC22" to "Realme3",
        "1C4411A3A12533AE441B21BB31613C11" to "A1k",
        "1C4416A8A42717AE441523B336513121" to "Reno3/A92",
        "55EEAA33112133AE441B23BB31513121" to "RenoAce",
        "ACAC1E13A12531AE4A1B21BB31C13C21" to "Reno/K3",
        "ACAC1E13A72431AE4A1B22BBA1C1C6A2" to "A9",
        "12CAC11211AAC3AEA2658690122C1E81" to "A1/A83t",
        "1CA21E12271435AE331B81BBA7C14612" to "A5s",
        "D1DACF24351CE428A9CE32ED87323216" to "Realme1-reserved",
        "A1CC75115CAECB890E4A563CA1AC67C8" to "A73-reserved",
        "2132321EA2CA86621A11241ABA512722" to "Realme3-reserved",
        "22A21E821743E5EE33AE81B227B1462E" to "F3Plus"
    )

    data class Result(val output: File, val keyName: String, val plainBytes: Long)

    fun isOzip(file: File): Boolean {
        if (!file.isFile || file.length() < DATA_START) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(MAGIC.length)
                raf.readFully(head)
                String(head, Charsets.US_ASCII) == MAGIC
            }
        } catch (_: Exception) {
            false
        }
    }

    fun decrypt(file: File, output: File): Result {
        if (!isOzip(file)) {
            throw OzipException(
                "不是 OPPOENCRYPT! 容器；若是 ZIP 内嵌加密条目，当前没有公开统一 key，无法解密"
            )
        }
        RandomAccessFile(file, "r").use { raf ->
            val declared = readDeclaredSize(raf)
            if (declared <= 0 || declared > file.length()) {
                throw OzipException("OZIP 头中的明文长度异常：$declared")
            }
            val first = ByteArray(16)
            raf.seek(DATA_START)
            raf.readFully(first)
            val found = findKey(first)
                ?: throw OzipException(
                    "未找到匹配的 OPPO OZIP AES key（公开 key 表 ${publicKeys.size} 个）。" +
                        "该版本/机型需要从对应 recovery 或 libapplypatch_jni.so 提取 key，当前不会伪造解密。"
                )
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(found.first, "AES"))

            output.parentFile?.mkdirs()
            var written = 0L
            raf.seek(DATA_START)
            output.outputStream().use { out ->
                var remains = declared
                while (remains > 0) {
                    val encrypted = ByteArray(AES_BLOCK)
                    val read = readAsMuch(raf, encrypted)
                    if (read <= 0) break
                    val plainBlock = if (read == AES_BLOCK) {
                        cipher.doFinal(encrypted)
                    } else {
                        cipher.doFinal(encrypted.copyOf(AES_BLOCK))
                    }
                    val n = minOf(read.toLong(), remains).toInt()
                    out.write(plainBlock, 0, n)
                    written += n
                    remains -= n
                    val plainTail = ByteArray(BLOCK - AES_BLOCK)
                    val tailRead = readAsMuch(raf, plainTail)
                    if (tailRead <= 0) break
                    val tail = minOf(tailRead.toLong(), remains).toInt()
                    out.write(plainTail, 0, tail)
                    written += tail
                    remains -= tail
                }
            }
            if (written < declared) {
                output.delete()
                throw OzipException("OZIP 数据截断：声明 $declared 字节，只解出 $written 字节")
            }
            val magic = output.inputStream().use { input ->
                val b = ByteArray(4)
                input.read(b)
                b
            }
            if (magic.size < 4 || !(magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte())) {
                output.delete()
                throw OzipException("OZIP 解密结果不是 ZIP（PK 头），key 可能不匹配")
            }
            return Result(output, found.second, written)
        }
    }

    private fun readDeclaredSize(raf: RandomAccessFile): Long {
        raf.seek(0x10)
        val bytes = ByteArray(16)
        raf.readFully(bytes)
        val digits = bytes.filter { it.toInt() in '0'.code..'9'.code }
            .joinToString("") { (it.toInt() and 0xFF).toChar().toString() }
        return digits.toLongOrNull() ?: -1
    }

    private fun findKey(firstBlock: ByteArray): Pair<ByteArray, String>? {
        for ((hex, name) in publicKeys) {
            try {
                val key = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                val cipher = Cipher.getInstance("AES/ECB/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
                val plain = cipher.doFinal(firstBlock)
                if (plain.size >= 4 &&
                    ((plain[0] == 'P'.code.toByte() && plain[1] == 'K'.code.toByte()) ||
                        String(plain, 0, 4, Charsets.US_ASCII) == "AVB0" ||
                        String(plain, 0, 4, Charsets.US_ASCII) == "ANDR")
                ) {
                    return key to name
                }
            } catch (_: Exception) {
                // 错误的 key 会抛 BadPadding 或产生乱码；继续试下一个。
            }
        }
        return null
    }

    private fun readAsMuch(raf: RandomAccessFile, buffer: ByteArray): Int {
        var done = 0
        while (done < buffer.size) {
            val n = raf.read(buffer, done, buffer.size - done)
            if (n <= 0) break
            done += n
        }
        return done
    }
}
