// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

/**
 * LZ4 块解压（raw block 格式，不是 frame）。
 *
 * 为什么自己写：EROFS 的压缩簇是 LZ4 块，Android 上既没有 liblz4 的 JNI 绑定，也不想为
 * 一个解压器再引一份 .so。块格式本身很短：token 高 4 位是字面量长度、低 4 位是匹配长度减 4，
 * 中间是 2 字节小端偏移的匹配。
 *
 * 只做解压。压缩端由 mkfs.erofs / mksquashfs 之类负责，应用不需要。
 */
object Lz4Block {

    class Lz4Exception(message: String) : Exception(message)

    /**
     * @param src 缓冲区
     * @param offset 块起点
     * @param length 压缩块长度
     * @param expected 解压后应有的字节数（EROFS 的簇大小）
     */
    fun decompress(src: ByteArray, offset: Int, length: Int, expected: Int): ByteArray {
        val out = decompressTo(src, offset, length, expected)
        if (out.size != expected) throw Lz4Exception("解压得到 ${out.size} 字节，期望 $expected 字节")
        return out
    }

    /**
     * 解到上限为止，返回真实长度。
     *
     * EROFS 的 big pcluster 里，压缩块解出来的字节数要等算完下一个 HEAD 的位置才知道，
     * 所以先按上限开缓冲，再把真实长度裁出来。
     */
    fun decompressTo(src: ByteArray, offset: Int, length: Int, maxOutput: Int): ByteArray {
        if (offset < 0 || length < 0 || offset + length > src.size) {
            throw Lz4Exception("压缩块越界：offset=$offset length=$length buffer=${src.size}")
        }
        if (maxOutput < 0 || maxOutput > MAX_OUTPUT) {
            throw Lz4Exception("解压目标大小不合理：$maxOutput")
        }
        val out = ByteArray(maxOutput)
        var ip = offset
        val end = offset + length
        var op = 0

        while (ip < end) {
            val token = src[ip++].toInt() and 0xFF
            // 字面量长度：15 表示还要继续累加 255 的倍数。
            var literal = token ushr 4
            if (literal == 15) {
                while (true) {
                    if (ip >= end) throw Lz4Exception("字面量长度被截断")
                    val extra = src[ip++].toInt() and 0xFF
                    literal += extra
                    if (extra != 255) break
                }
            }
            if (literal > 0) {
                if (ip + literal > end) throw Lz4Exception("字面量超出压缩块")
                if (op + literal > out.size) throw Lz4Exception("字面量超出输出缓冲")
                System.arraycopy(src, ip, out, op, literal)
                ip += literal
                op += literal
            }
            // 块尾必然是纯字面量序列，没有匹配段。
            if (ip == end) break
            if (ip + 2 > end) throw Lz4Exception("匹配偏移被截断")
            val distance = (src[ip].toInt() and 0xFF) or ((src[ip + 1].toInt() and 0xFF) shl 8)
            ip += 2
            if (distance == 0) {
                // 老镜像（没开 LZ4_0PADDING）把压缩块写在块首、尾部补零，块长按整块算。
                // 补出来的零会被读成"距离 0"的匹配，遇到就先确认后面全是零再收尾。
                var k = ip - 2
                while (k < end && src[k].toInt() == 0) k++
                if (k < end) throw Lz4Exception("匹配偏移无效：0")
                break
            }
            if (distance > op) throw Lz4Exception("匹配偏移无效：$distance")

            var matchLength = token and 0x0F
            if (matchLength == 15) {
                while (true) {
                    if (ip >= end) throw Lz4Exception("匹配长度被截断")
                    val extra = src[ip++].toInt() and 0xFF
                    matchLength += extra
                    if (extra != 255) break
                }
            }
            matchLength += 4
            if (op + matchLength > out.size) throw Lz4Exception("匹配超出输出缓冲")
            // 允许重叠：LZ4 的 RLE 就是靠逐字节复制自己刚刚写出去的内容。
            var from = op - distance
            repeat(matchLength) {
                out[op++] = out[from++]
            }
        }
        return if (op == out.size) out else out.copyOf(op)
    }

    private const val MAX_OUTPUT = 1 shl 26
}