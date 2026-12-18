// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import org.json.JSONArray
import org.json.JSONObject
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

    private const val DEVICE = "https://api.ipsw.me/v4/device"
    private const val DEVICES = "https://api.ipsw.me/v4/devices"

    data class Model(val identifier: String, val name: String, val board: String) {
        val display: String get() = if (name.isBlank()) identifier else "$name · $identifier"
    }

    fun installed(context: android.content.Context): Boolean {
        val dir = dir(context)
        return dir.isDirectory && dir.listFiles()?.any { it.name.endsWith(".dmg.aea") } == true
    }

    fun dir(context: android.content.Context): File =
        File(context.filesDir, "firmware-ipad").apply { mkdirs() }

    /**
     * The iPads the index knows about, newest generation first. Uses the device list and then
     * the per-device firmware list, which are the two endpoints ipsw.me actually serves —
     * `/v4/ipad` does not exist and answers plain text, which used to surface as
     * "Value … of type java.lang.String cannot be converted to JSONArray".
     */
    fun models(limit: Int = 40): Pair<List<Model>, String?> {
        val text = runCatching { http(DEVICES) }.getOrElse {
            return emptyList<Model>() to "无法连接更新索引：${it.message}"
        }
        val list = runCatching { parseDevices(text) }.getOrElse {
            return emptyList<Model>() to "索引格式无法解析：${it.message}"
        }
        if (list.isEmpty()) return emptyList<Model>() to "索引里没有 iPad"
        return list.sortedByDescending { generation(it.identifier) }.take(limit) to null
    }

    /** The current releases of one iPad, newest version first. */
    fun releases(model: Model, limit: Int = 3): Pair<List<Release>, String?> {
        val text = runCatching { http("$DEVICE/${model.identifier}?type=ipsw") }.getOrElse {
            return emptyList<Release>() to "无法读取 ${model.identifier}：${it.message}"
        }
        val list = runCatching { parseFirmwares(text, model) }.getOrElse {
            return emptyList<Release>() to "版本列表无法解析：${it.message}"
        }
        if (list.isEmpty()) return emptyList<Release>() to "${model.identifier} 没有可用的固件"
        // "9.3.5" sorts above "26.1" as text; compare the dotted numbers instead.
        val newest = list.groupBy { it.version }
            .toSortedMap(compareByDescending { versionKey(it) }).values
            .mapNotNull { group -> group.maxByOrNull { it.size } }
        return newest.take(limit) to null
    }

    internal fun parseDevices(json: String, prefix: String = "iPad"): List<Model> {
        val array = JSONArray(json.trim())
        val out = mutableListOf<Model>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val identifier = o.optString("identifier")
            if (!identifier.startsWith(prefix)) continue
            out += Model(
                identifier = identifier,
                name = o.optString("name"),
                board = o.optString("boardconfig").lowercase(java.util.Locale.US)
            )
        }
        return out
    }

    internal fun parseFirmwares(json: String, model: Model): List<Release> {
        val root = JSONObject(json.trim())
        val firmwares = root.optJSONArray("firmwares") ?: JSONArray()
        val out = mutableListOf<Release>()
        for (i in 0 until firmwares.length()) {
            val o = firmwares.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (!url.contains("apple.com")) continue
            out += Release(
                identifier = model.identifier,
                name = model.name,
                version = o.optString("version"),
                build = o.optString("buildid"),
                url = url,
                size = o.optLong("size"),
                board = model.board
            )
        }
        return out
    }

    /** 26.1.2 → 260102; wider than any version Apple has shipped. */
    internal fun versionKey(version: String): Long {
        val parts = version.split('.').mapNotNull { it.toIntOrNull() }
        return (parts.getOrElse(0) { 0 } * 10_000L) + (parts.getOrElse(1) { 0 } * 100L) + parts.getOrElse(2) { 0 }
    }

    /**
     * iPad14,3 → 14 * 100 + 3. Comparing "14.3" as a decimal breaks as soon as the second
     * number reaches two digits (iPad16,10 would sort below iPad16,4), which is exactly what
     * pushed the newest machines off the list. Used only to order models, never to claim support.
     */
    internal fun generation(identifier: String): Double {
        val body = identifier.replace(Regex("^[A-Za-z]+"), "")
        val major = body.substringBefore(',').toDoubleOrNull() ?: return 0.0
        val minor = body.substringAfter(',', "0").toDoubleOrNull() ?: 0.0
        return major * 100 + minor
    }

    /**
     * The models named by the packaged device tree, not by the live index. A model is listed
     * because its board is in `assets/qemu/ios/devices.json`, so the picker never promises a
     * machine the kernel cannot be handed. Releases still come from Apple's own catalogue.
     */
    fun treeModels(context: android.content.Context, kind: String): Pair<List<Model>, String?> {
        val devices = com.ortui.qemu.IosDevices.ofKind(context, kind)
        if (devices.isEmpty()) return emptyList<Model>() to "内置设备树里没有 $kind"
        return devices.map { Model(it.identifier, it.name, it.chip) } to null
    }

    /** The iPhones the index knows, newest first, with the same endpoints as the iPads. */
    fun phones(limit: Int = 40): Pair<List<Model>, String?> {
        val text = runCatching { http(DEVICES) }.getOrElse {
            return emptyList<Model>() to "无法连接更新索引：${it.message}"
        }
        val list = runCatching { parseDevices(text, "iPhone") }.getOrElse {
            return emptyList<Model>() to "索引格式无法解析：${it.message}"
        }
        if (list.isEmpty()) return emptyList<Model>() to "索引里没有 iPhone"
        return list.sortedByDescending { generation(it.identifier) }.take(limit) to null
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
        val members = members(release) ?: return "无法读取固件目录"
        val chosen = choose(members) ?: return "固件里没有 System/cryptex/DeviceTree"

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
            val body = openRange(release.url, member.offset + have, member.offset + member.compressed - 1)
                ?: return "无法下载 ${target.name}"
            val connection = body.connection
            try {
                connection.inputStream.use { raw ->
                    if (!skipFully(raw, body.skip)) {
                        return "下载 ${target.name} 时服务器未按范围返回"
                    }
                    val input = raw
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

    /**
     * The zip's members that matter, with the offset their data starts at. Costs one range
     * request for the end record, one for the central directory and one 30-byte header per
     * candidate — no part of the 8 GB is read to know what is inside.
     */
    private fun members(release: Release): List<Member>? {
        // The index does not always carry the size; Apple's Content-Range does.
        val total = release.size.takeIf { it > 1024 * 1024 }
            ?: fetch(release.url, 0, 0)?.second?.takeIf { it > 1024 * 1024 }
            ?: return null
        val tailStart = (total - 1 - 128 * 1024).coerceAtLeast(0)
        val tail = fetch(release.url, tailStart, total - 1) ?: return null
        val directory = runCatching { ZipDirectory.read(tail.first, tailStart) }.getOrNull() ?: return null
        val cd = fetch(release.url, directory.cdOffset, directory.cdOffset + directory.cdSize - 1)
            ?: return null
        val entries = runCatching { ZipDirectory.entries(cd.first) }.getOrNull() ?: return null
        return entries.mapNotNull { entry ->
            val name = entry.name
            if (!(name.endsWith(".dmg.aea") || (name.contains("DeviceTree") && name.endsWith(".im4p")))) return@mapNotNull null
            val local = fetch(release.url, entry.localHeader, entry.localHeader + 29)?.first ?: return@mapNotNull null
            val b = java.nio.ByteBuffer.wrap(local).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (local.size < 30 || b.getInt(0) != 0x04034b50) return@mapNotNull null
            val nameLen = b.getShort(26).toInt() and 0xffff
            val extraLen = b.getShort(28).toInt() and 0xffff
            Member(name, entry.size, entry.compressed, entry.localHeader + 30 + nameLen + extraLen, entry.method)
        }
    }

    /**
     * Only `DeviceTree.<board>.im4p`: the one member that decides whether the kernel can be
     * handed this board, and a few hundred KB instead of the whole firmware. What is written
     * is Apple's own signed file, picked out of their zip by range request.
     */
    fun downloadDeviceTree(
        release: Release,
        into: File,
        onProgress: (String, Int) -> Unit = { _, _ -> }
    ): TreeDownload {
        val members = members(release) ?: return TreeDownload("无法读取固件目录", null, "")
        val tree = members.firstOrNull { DeviceTreeStore.isTree(it.name) }
            ?: return TreeDownload("这个固件里没有 DeviceTree.*.im4p", null, "")
        into.mkdirs()
        val memberName = tree.name.substringAfterLast('/')
        val target = File(into, memberName)
        if (target.isFile && target.length() == tree.compressed && DeviceTreeStore.magicOk(target)) {
            onProgress("设备树已就绪", 100)
            return TreeDownload("", target, memberName)
        }
        val part = File(target.path + ".part")
        part.delete()
        val body = openRange(release.url, tree.offset, tree.offset + tree.compressed - 1)
            ?: return TreeDownload("无法下载 ${target.name}", null, memberName)
        val connection = body.connection
        try {
            connection.inputStream.use { raw ->
                if (!skipFully(raw, body.skip)) {
                    return TreeDownload("${target.name} 下载时服务器未按范围返回，可重试", null, memberName)
                }
                val input = raw
                java.io.FileOutputStream(part).use { output ->
                    val buffer = ByteArray(1 shl 16)
                    var done = 0L
                    while (done < tree.compressed) {
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), tree.compressed - done).toInt())
                        if (n <= 0) break
                        output.write(buffer, 0, n)
                        done += n
                        onProgress("下载 ${target.name}", ((done * 100) / tree.compressed.coerceAtLeast(1)).toInt())
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        if (part.length() != tree.compressed) {
            part.delete()
            return TreeDownload("${target.name} 下载不完整，可重试", null, memberName)
        }
        if (!DeviceTreeStore.magicOk(part)) {
            part.delete()
            return TreeDownload("${target.name} 不是 IM4P（内容与范围对不上），已删除，可重试", null, memberName)
        }
        if (!part.renameTo(target)) return TreeDownload("${target.name} 无法写入", null, memberName)
        onProgress("设备树已就绪", 100)
        return TreeDownload("", target, memberName)
    }

    /**
     * 设备树下载结果带上真实文件。
     *
     * 之前只返回错误串，界面自己拼 `DeviceTree.<板号>.im4p` 再去找文件，而 Apple 对
     * M 系列 iPad 用的是 `DeviceTree.apple.m5.im4p` 这种 SoC 命名 —— 文件明明下到了目录里，
     * 界面还是报"下载目录里没有 DeviceTree.xxx.im4p"。
     */
    data class TreeDownload(val error: String, val file: File?, val memberName: String) {
        val ok: Boolean get() = error.isEmpty() && file != null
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

    /**
     * 一次 Range 请求。[skip] 是服务器忽略 Range、改回 200 整包时要先丢掉的字节数。
     * Apple 的 CDN 在重定向链上也偶尔回 200：以前直接在 0 位置开始读，写出来的文件
     * 长度对、内容错，DeviceTree 就不是 IM4P 了。
     */
    private class RangeBody(val connection: HttpURLConnection, val skip: Long)

    private fun openRange(url: String, start: Long, end: Long): RangeBody? = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("Range", "bytes=$start-$end")
        c.setRequestProperty("User-Agent", "ORT-UI")
        when (c.responseCode) {
            206 -> RangeBody(c, 0)
            200 -> RangeBody(c, start) // 服务器没按 Range 返回：自己跳过前面的字节
            else -> {
                c.disconnect()
                null
            }
        }
    }.getOrNull()

    /** 跳过 [bytes] 字节，读不满就返回 false。 */
    private fun skipFully(input: java.io.InputStream, bytes: Long): Boolean {
        var left = bytes
        val sink = ByteArray(64 * 1024)
        while (left > 0) {
            val n = input.read(sink, 0, minOf(sink.size.toLong(), left).toInt())
            if (n <= 0) return false
            left -= n
        }
        return true
    }

    /**
     * 读 [start]..[end]（闭区间）的字节。服务器按 Range 回 206 就直接读；回 200 就先跳过
     * 前 [start] 字节，绝不把整包开头当成这一段。返回长度与 Content-Range 里的总长。
     */
    internal fun fetch(url: String, start: Long, end: Long): Pair<ByteArray, Long>? = runCatching {
        val body = openRange(url, start, end) ?: return null
        val connection = body.connection
        try {
            val total = connection.getHeaderField("Content-Range")
                ?.substringAfterLast('/')?.toLongOrNull() ?: 0L
            val want = (end - start + 1).coerceAtLeast(0).toInt()
            connection.inputStream.use { input ->
                if (!skipFully(input, body.skip)) return null
                val buffer = ByteArray(want)
                var done = 0
                while (done < want) {
                    val n = input.read(buffer, done, want - done)
                    if (n <= 0) break
                    done += n
                }
                if (done != want) return null
                buffer to total
            }
        } finally {
            connection.disconnect()
        }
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
