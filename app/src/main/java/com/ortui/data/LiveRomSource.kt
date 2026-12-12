package com.ortui.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

/**
 * 实时市场：不去猜别人的私有接口，而是直接读公开发布页。
 *
 * GitHub Releases 的最新版本页有两段可用信息：`/releases/latest` 会 302 到 `tag/<版本>`，
 * 而 `/releases/expanded_assets/<版本>` 是一段纯 HTML，每行一个附件（文件名 + 大小 + 下载链接）。
 * 这样拿到的就是"此刻的真实产物"，不需要账号，也不需要密钥；失败时退回上次缓存的快照，
 * 并且明确告诉用户这是缓存。
 */
object LiveRomSource {

    data class Source(
        val id: String,
        val label: String,
        val repo: String,
        val kind: String,
        val vendor: String,
        val note: String
    )

    data class Snapshot(
        val sourceId: String,
        val tag: String,
        val fetchedAt: Long,
        val entries: List<RomMarket.Entry>,
        val fromCache: Boolean = false
    )

    val sources: List<Source> = listOf(
        Source(
            id = "gsi-phh",
            label = "Android GSI · phhusson",
            repo = "phhusson/treble_experimentations",
            kind = "GSI",
            vendor = "phhusson",
            note = "AOSP 基础上的 GSI，arm64 / arm32_binder64 都有"
        ),
        Source(
            id = "gsi-ponces",
            label = "Android GSI · ponces",
            repo = "ponces/treble_build_aosp",
            kind = "GSI",
            vendor = "ponces",
            note = "AOSP GSI 的另一条构建线"
        )
    )

    /** 拉最新一版；网络失败时给缓存，缓存也没有才算失败。 */
    suspend fun refresh(source: Source, cacheDir: File): Result<Snapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val tag = latestTag(source.repo)
            val html = httpText("https://github.com/${source.repo}/releases/expanded_assets/$tag")
            val entries = parse(source, tag, html)
            if (entries.isEmpty()) error("$tag 里没有镜像附件")
            val snapshot = Snapshot(source.id, tag, System.currentTimeMillis(), entries)
            save(snapshot, cacheDir)
            snapshot
        }.recoverCatching { error ->
            cached(source, cacheDir) ?: throw error
        }
    }

    fun cached(source: Source, cacheDir: File): Snapshot? = runCatching {
        val file = cacheFile(source.id, cacheDir)
        if (!file.isFile) return null
        val o = JSONObject(file.readText())
        val arr = o.optJSONArray("entries") ?: JSONArray()
        val entries = List(arr.length()) { i ->
            val e = arr.getJSONObject(i)
            RomMarket.Entry(
                id = e.getString("id"),
                title = e.getString("title"),
                vendor = e.optString("vendor"),
                kind = e.optString("kind"),
                api = if (e.has("api")) e.optInt("api") else null,
                sizeBytes = e.optLong("size"),
                url = e.optString("url").ifBlank { null },
                page = e.optString("page").ifBlank { null },
                sha256 = null,
                note = e.optString("note"),
                official = false
            )
        }
        Snapshot(source.id, o.optString("tag"), o.optLong("fetchedAt"), entries, fromCache = true)
    }.getOrNull()

    private fun save(snapshot: Snapshot, cacheDir: File) {
        val arr = JSONArray()
        snapshot.entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("title", e.title)
                    .put("vendor", e.vendor)
                    .put("kind", e.kind)
                    .put("size", e.sizeBytes)
                    .put("url", e.url)
                    .put("note", e.note)
            )
        }
        val root = JSONObject()
            .put("tag", snapshot.tag)
            .put("fetchedAt", snapshot.fetchedAt)
            .put("entries", arr)
        cacheFile(snapshot.sourceId, cacheDir).writeText(root.toString())
    }

    private fun cacheFile(sourceId: String, cacheDir: File): File {
        val dir = File(cacheDir, "live")
        dir.mkdirs()
        return File(dir, "$sourceId.json")
    }

    private fun latestTag(repo: String): String {
        val conn = (URL("https://github.com/$repo/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ORT-UI/0.0.1")
        }
        try {
            if (conn.responseCode !in 200..299) error("最新版本页返回 HTTP ${conn.responseCode}")
            val finalUrl = conn.url.toString()
            val tag = finalUrl.substringAfter("/releases/tag/", "").substringBefore('?').trim()
            if (tag.isBlank()) error("看不出最新版本号（$finalUrl）")
            return URLDecoder.decode(tag, "UTF-8")
        } finally {
            conn.disconnect()
        }
    }

    private fun httpText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ORT-UI/0.0.1")
            setRequestProperty("Accept", "text/html")
        }
        try {
            if (conn.responseCode != 200) error("附件列表返回 HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private val linkPattern = Regex(
        "href=\"(/([^\"]+?)/releases/download/([^/\"]+)/([^\"#?]+))\"",
        RegexOption.IGNORE_CASE
    )
    private val sizePattern = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(Bytes|KB|MB|GB)", RegexOption.IGNORE_CASE)

    /** 从附件列表 HTML 里挑出镜像文件；目录、校验文件、补丁包都跳过。 */
    fun parse(source: Source, tag: String, html: String): List<RomMarket.Entry> {
        val out = LinkedHashMap<String, RomMarket.Entry>()
        linkPattern.findAll(html).forEach { match ->
            val path = match.groupValues[1]
            val repo = match.groupValues[2]
            val fileTag = match.groupValues[3]
            val rawName = match.groupValues[4]
            if (!repo.equals(source.repo, ignoreCase = true)) return@forEach
            val name = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            if (!looksLikeImage(name)) return@forEach
            val tail = html.substring(match.range.last + 1, minOf(html.length, match.range.last + 900))
            val size = sizePattern.find(tail)?.let { sizeOf(it.groupValues[1], it.groupValues[2]) } ?: 0L
            val id = "live-${source.id}-$fileTag-$name".replace(Regex("[^A-Za-z0-9._-]"), "_")
            out[id] = RomMarket.Entry(
                id = id,
                title = name,
                vendor = source.vendor,
                kind = source.kind,
                api = apiOf(name),
                sizeBytes = size,
                url = "https://github.com$path",
                page = null,
                sha256 = null,
                note = "实时 · $fileTag · " + variantOf(name),
                official = false
            )
        }
        return out.values.toList()
    }

    private fun looksLikeImage(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        if (!lower.contains(".img")) return false
        if (!lower.endsWith(".img") && !lower.endsWith(".img.xz") &&
            !lower.endsWith(".img.gz") && !lower.endsWith(".img.zip")
        ) return false
        return lower != "manifest.xml"
    }

    private fun sizeOf(value: String, unit: String): Long {
        val n = value.toDoubleOrNull() ?: return 0L
        val factor = when (unit.uppercase(Locale.US)) {
            "BYTES" -> 1L
            "KB" -> 1024L
            "MB" -> 1024L * 1024
            "GB" -> 1024L * 1024 * 1024
            else -> 1L
        }
        return (n * factor).toLong()
    }

    /** 文件名里带 "a13"/"a14" 的按 Android 版本折成 API 级别。 */
    private fun apiOf(name: String): Int? {
        val m = Regex("a(1[0-9])").find(name.lowercase(Locale.US)) ?: return null
        return when (m.groupValues[1]) {
            "10" -> 29
            "11" -> 30
            "12" -> 31
            "13" -> 33
            "14" -> 34
            "15" -> 35
            "16" -> 36
            else -> null
        }
    }

    /** 从文件名里挑出有意义的变体：架构、gapps、vndklite、secure。 */
    private fun variantOf(name: String): String {
        val lower = name.lowercase(Locale.US)
        val bits = mutableListOf<String>()
        listOf("arm64", "arm32_binder64", "x86_64", "x86").firstOrNull { lower.contains(it) }?.let { bits += it }
        if (lower.contains("gogapps")) bits += "gogapps" else if (lower.contains("gapps")) bits += "gapps"
        if (lower.contains("vanilla")) bits += "vanilla"
        if (lower.contains("vndklite")) bits += "vndklite"
        if (lower.contains("secure")) bits += "secure"
        return if (bits.isEmpty()) "标准" else bits.joinToString(" · ")
    }
}