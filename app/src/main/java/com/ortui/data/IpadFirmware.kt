package com.ortui.data

import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * iPadOS firmware from Apple's own CDN.
 *
 * The list of current releases comes from the public ipsw.me index, which only mirrors
 * Apple's catalogue; every download URL in it points at `updates.cdn-apple.com`, so the
 * bytes are Apple's. The archive is read the same way the iPhone path does: only the three
 * members fwprep needs, with HTTP range requests against the zip's central directory.
 */
object IpadFirmware {

    data class Release(
        val identifier: String,
        val name: String,
        val version: String,
        val build: String,
        val url: String,
        val size: Long,
        val board: String
    ) {
        val display: String get() = "$name · iPadOS $version ($build)"
    }

    data class Member(val name: String, val size: Long, val compressed: Long, val offset: Long, val method: Int)

    private const val INDEX_IPAD = "https://api.ipsw.me/v4/ipad?type=ipsw"

    /** The iPads this can prepare: identifier → board config used for the device tree name. */
    val devices: Map<String, String> = mapOf(
        "iPad14,3" to "t8020ap",
        "iPad14,4" to "t8020ap",
        "iPad14,5" to "t8130ap",
        "iPad14,6" to "t8130ap",
        "iPad16,3" to "t8130ap",
        "iPad16,4" to "t8130ap",
        "iPad13,18" to "t8103ap",
        "iPad13,19" to "t8103ap"
    )

    fun installed(context: android.content.Context): Boolean {
        val dir = File(context.filesDir, "firmware-ipad")
        return dir.isDirectory && dir.listFiles()?.any { it.name.endsWith(".dmg.aea") } == true
    }

    fun dir(context: android.content.Context): File =
        File(context.filesDir, "firmware-ipad").apply { mkdirs() }

    /** Current releases, newest first; empty with the reason when the index is unreachable. */
    fun latest(limit: Int = 12): Pair<List<Release>, String?> {
        val text = runCatching { http(INDEX_IPAD) }.getOrElse { return emptyList<Release>() to "无法连接更新索引：${it.message}" }
        val list = runCatching { parse(text) }.getOrElse { return emptyList<Release>() to "索引格式无法解析：${it.message}" }
        if (list.isEmpty()) return emptyList<Release>() to "索引里没有 iPadOS 版本"
        val newest = list.groupBy { it.version }.toSortedMap(compareByDescending { it }).values
            .mapNotNull { group -> group.maxByOrNull { it.size } }
        return newest.take(limit) to null
    }

    internal fun parse(json: String): List<Release> {
        val array = JSONArray(json)
        val out = mutableListOf<Release>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (!url.contains("apple.com")) continue
            val identifier = o.optString("identifier")
            out += Release(
                identifier = identifier,
                name = o.optString("name"),
                version = o.optString("version"),
                build = o.optString("buildid"),
                url = url,
                size = o.optLong("size"),
                board = devices[identifier] ?: ""
            )
        }
        return out
    }

    /**
     * Downloads the three members fwprep installs. Progress is (label, 0..100); the caller
     * runs this off the main thread.
     */
    fun download(
        release: Release,
        into: File,
        onProgress: (String, Int) -> Unit = { _, _ -> },
        isActive: () -> Boolean = { true }
    ): String {
        into.mkdirs()
        val total = release.size
        val tailStart = (total - 1 - 128 * 1024).coerceAtLeast(0)
        val tail = fetch(release.url, tailStart, total - 1) ?: return "无法读取固件目录"
        val directory = runCatching { ZipDirectory.read(tail.first, tailStart) }
            .getOrElse { return "固件目录无法解析：${it.message}" }
        val cd = fetch(release.url, directory.cdOffset, directory.cdOffset + directory.cdSize - 1)
            ?: return "无法读取固件条目表"
        val entries = runCatching { ZipDirectory.entries(cd.first) }
            .getOrElse { return "固件条目表无法解析：${it.message}" }
        val chosen = choose(entries.mapNotNull { entry ->
            val name = entry.name
            if (!(name.endsWith(".dmg.aea") || (name.contains("DeviceTree") && name.endsWith(".im4p")))) return@mapNotNull null
            val local = fetch(release.url, entry.localHeader, entry.localHeader + 29)?.first ?: return@mapNotNull null
            val b = java.nio.ByteBuffer.wrap(local).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (local.size < 30 || b.getInt(0) != 0x04034b50) return@mapNotNull null
            val nameLen = b.getShort(26).toInt() and 0xffff
            val extraLen = b.getShort(28).toInt() and 0xffff
            Member(name, entry.size, entry.compressed, entry.localHeader + 30 + nameLen + extraLen, entry.method)
        }) ?: return "固件里没有 System/cryptex/DeviceTree"

        var done = 0L
        val bytes = chosen.sumOf { it.compressed }
        chosen.forEach { member ->
            if (!isActive()) return "已取消"
            val target = File(into, member.name.substringAfterLast('/'))
            if (target.isFile && target.length() == member.compressed) {
                done += member.compressed
                return@forEach
            }
            val part = File(target.path + ".part")
            var have = part.length()
            if (have > member.compressed) {
                part.delete()
                have = 0
            }
            if (have == 0L) part.delete()
            val connection = openRange(release.url, member.offset + have, member.offset + member.compressed - 1)
                ?: return "无法下载 ${target.name}"
            try {
                connection.inputStream.use { input ->
                    java.io.FileOutputStream(part, true).use { output ->
                        val buffer = ByteArray(1 shl 20)
                        var inMember = have
                        while (inMember < member.compressed) {
                            if (!isActive()) {
                                connection.disconnect()
                                return "已取消"
                            }
                            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), member.compressed - inMember).toInt())
                            if (n <= 0) break
                            output.write(buffer, 0, n)
                            inMember += n
                            done += n
                            onProgress("下载 ${target.name}", ((done * 100) / bytes.coerceAtLeast(1)).toInt())
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
            if (part.length() != member.compressed) return "${target.name} 下载不完整，可重试续传"
            if (!part.renameTo(target)) return "${target.name} 无法写入"
        }
        onProgress("固件已就绪", 100)
        return ""
    }

    /** System is the largest dmg, cryptex the next, the device tree the only .im4p. */
    internal fun choose(members: List<Member>): List<Member>? {
        val dmgs = members.filter { it.name.endsWith(".dmg.aea") }.sortedByDescending { it.compressed }
        val tree = members.firstOrNull { it.name.contains("DeviceTree") && it.name.endsWith(".im4p") }
        if (dmgs.isEmpty() || tree == null) return null
        return listOfNotNull(dmgs.first(), dmgs.getOrNull(1), tree)
    }

    private fun http(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "ORT-UI")
        return try {
            c.inputStream.bufferedReader().readText()
        } finally {
            c.disconnect()
        }
    }

    private fun openRange(url: String, start: Long, end: Long): HttpURLConnection? = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("Range", "bytes=$start-$end")
        c.setRequestProperty("User-Agent", "ORT-UI")
        if (c.responseCode !in 200..299) {
            c.disconnect()
            return null
        }
        c
    }.getOrNull()

    internal fun fetch(url: String, start: Long, end: Long): Pair<ByteArray, Long>? = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("Range", "bytes=$start-$end")
        c.setRequestProperty("User-Agent", "ORT-UI")
        if (c.responseCode !in 200..299) {
            c.disconnect()
            return null
        }
        val total = c.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: 0L
        val bytes = c.inputStream.readBytes()
        c.disconnect()
        bytes to total
    }.getOrNull()

    /**
     * The zip's end record and central directory. Split out so a test can drive it with a
     * real archive built in memory: the index maps byte offsets to bytes.
     */
    internal object ZipDirectory {
        data class End(val cdOffset: Long, val cdSize: Long)
        data class Entry(
            val name: String,
            val size: Long,
            val compressed: Long,
            val localHeader: Long,
            val method: Int
        )

        fun read(tail: ByteArray, tailStart: Long): End {
            val b = java.nio.ByteBuffer.wrap(tail).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            var eocd = -1
            for (i in tail.size - 22 downTo 0) if (b.getInt(i) == 0x06054b50) {
                eocd = i
                break
            }
            require(eocd >= 0) { "没有 zip 结束记录" }
            var cdSize = b.getInt(eocd + 12).toLong() and 0xFFFFFFFFL
            var cdOffset = b.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
            if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL) {
                require(eocd >= 20 && b.getInt(eocd - 20) == 0x07064b50) { "ZIP64 定位记录缺失" }
                val z = b.getLong(eocd - 20 + 8)
                val recStart = (z - tailStart).toInt()
                require(recStart >= 0 && recStart + 56 <= tail.size) { "ZIP64 结束记录不在读取范围内" }
                require(b.getInt(recStart) == 0x06064b50) { "ZIP64 结束记录无效" }
                cdSize = b.getLong(recStart + 40)
                cdOffset = b.getLong(recStart + 48)
            }
            return End(cdOffset, cdSize)
        }

        fun entries(cd: ByteArray): List<Entry> {
            val b = java.nio.ByteBuffer.wrap(cd).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val out = mutableListOf<Entry>()
            var p = 0
            while (p + 46 <= cd.size && b.getInt(p) == 0x02014b50) {
                val method = b.getShort(p + 10).toInt() and 0xffff
                var compressed = b.getInt(p + 20).toLong() and 0xFFFFFFFFL
                var size = b.getInt(p + 24).toLong() and 0xFFFFFFFFL
                val nameLen = b.getShort(p + 28).toInt() and 0xffff
                val extraLen = b.getShort(p + 30).toInt() and 0xffff
                val commentLen = b.getShort(p + 32).toInt() and 0xffff
                var local = b.getInt(p + 42).toLong() and 0xFFFFFFFFL
                val name = String(cd, p + 46, nameLen, Charsets.UTF_8)
                // ZIP64 extra: only the fields that did not fit, in this order.
                var e = p + 46 + nameLen
                val extraEnd = e + extraLen
                while (e + 4 <= extraEnd) {
                    val id = b.getShort(e).toInt() and 0xffff
                    val len = b.getShort(e + 2).toInt() and 0xffff
                    if (id == 1) {
                        var f = e + 4
                        if (size == 0xFFFFFFFFL && f + 8 <= e + 4 + len) { size = b.getLong(f); f += 8 }
                        if (compressed == 0xFFFFFFFFL && f + 8 <= e + 4 + len) { compressed = b.getLong(f); f += 8 }
                        if (local == 0xFFFFFFFFL && f + 8 <= e + 4 + len) local = b.getLong(f)
                    }
                    e += 4 + len
                }
                out += Entry(name, size, compressed, local, method)
                p += 46 + nameLen + extraLen + commentLen
            }
            return out
        }
    }
}
