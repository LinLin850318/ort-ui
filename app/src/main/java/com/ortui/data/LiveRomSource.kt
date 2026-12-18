// SPDX-License-Identifier: AGPL-3.0-or-later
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

    /** 实时源怎么用：GitHub Releases 能直接列附件；官网/厂商页只能打开浏览器。 */
    enum class Feed { GITHUB, PAGE, VENDOR }

    data class Source(
        val id: String,
        val label: String,
        val repo: String,
        val kind: String,
        val vendor: String,
        val note: String,
        val android: String = "",
        val feed: Feed = Feed.GITHUB,
        val page: String = ""
    ) {
        val refreshable: Boolean get() = feed == Feed.GITHUB && repo.isNotBlank()
    }

    data class Snapshot(
        val sourceId: String,
        val tag: String,
        val fetchedAt: Long,
        val entries: List<RomMarket.Entry>,
        val fromCache: Boolean = false
    )

    /**
     * 市场目录：认识的系统都列进来，但每条都写清楚自己属于哪种源。
     *
     * - GITHUB：项目把产物发在 GitHub Releases，能实时列出附件、直接下载。
     * - PAGE：官方下载页（SourceForge / 官网），按机型选包，本应用只把入口给你。
     * - VENDOR：厂商封闭包（OriginOS/Flyme/MagicOS/MIUI/HyperOS/ColorOS/OneUI），
     *   不公开直链，也不允许第三方分发，这里只做机型入口。
     *
     * 没有把 Android 18/17 之类单独列成"系统"，因为它们是版本不是发行方；
     * 版本写在每条的 android 字段里，界面按版本排序展示。
     */
    val sources: List<Source> = listOf(
        Source(
            id = "gsi-phh",
            label = "Android GSI · phhusson",
            repo = "phhusson/treble_experimentations",
            kind = "GSI",
            vendor = "phhusson",
            note = "AOSP 基础上的 GSI，arm64 / arm32_binder64 都有",
            android = "14–16"
        ),
        Source(
            id = "gsi-ponces",
            label = "AOSP GSI · ponces",
            repo = "ponces/treble_build_aosp",
            kind = "GSI",
            vendor = "ponces",
            note = "AOSP GSI 的另一条构建线",
            android = "13–16"
        ),
        Source(
            id = "infinity-x",
            label = "Project Infinity X",
            repo = "",
            kind = "ROM",
            vendor = "Infinity X",
            note = "有独立 GSI 页（/download/gsi），其余按机型选",
            android = "16–18",
            feed = Feed.PAGE,
            page = "https://projectinfinity-x.com/downloads/"
        ),
        Source(
            id = "axion",
            label = "AxionOS",
            repo = "",
            kind = "ROM",
            vendor = "Axion",
            note = "LineageOS 底子，官方站按机型给包",
            android = "16–17",
            feed = Feed.PAGE,
            page = "https://axionos.org/"
        ),
        Source(
            id = "evolution-x",
            label = "Evolution X",
            repo = "",
            kind = "ROM",
            vendor = "Evolution",
            note = "官网按机型列包，带 OTA",
            android = "13–17",
            feed = Feed.PAGE,
            page = "https://evolution-x.org/downloads"
        ),
        Source(
            id = "crdroid",
            label = "crDroid",
            repo = "",
            kind = "ROM",
            vendor = "crDroid",
            note = "官网按机型 / 版本给包",
            android = "11–18",
            feed = Feed.PAGE,
            page = "https://crdroid.net/"
        ),
        Source(
            id = "lineage",
            label = "LineageOS",
            repo = "",
            kind = "ROM",
            vendor = "Lineage",
            note = "官方下载站，按机型给 nightly / 稳定版",
            android = "11–18",
            feed = Feed.PAGE,
            page = "https://download.lineageos.org/"
        ),
        Source(
            id = "pixelos",
            label = "PixelOS",
            repo = "",
            kind = "ROM",
            vendor = "PixelOS",
            note = "官网按机型给包（GApps / vanilla）",
            android = "13–17",
            feed = Feed.PAGE,
            page = "https://pixelos.net/"
        ),
        Source(
            id = "mistos",
            label = "MistOS",
            repo = "",
            kind = "ROM",
            vendor = "MistOS",
            note = "产物在 SourceForge，目录按 Android 大版本分层",
            android = "16–18",
            feed = Feed.PAGE,
            page = "https://sourceforge.net/projects/project-mistos/files/"
        ),
        Source(
            id = "lunaris",
            label = "Lunaris AOSP",
            repo = "",
            kind = "ROM",
            vendor = "Lunaris",
            note = "产物在 SourceForge（ghosuto），按机型分目录",
            android = "16–17",
            feed = Feed.PAGE,
            page = "https://sourceforge.net/projects/ghosuto/files/"
        ),
        Source(
            id = "aosp",
            label = "AOSP 源码（自建镜像）",
            repo = "",
            kind = "AOSP",
            vendor = "AOSP",
            note = "官方只发源码；要镜像得自己 build 或用上面的 GSI",
            android = "10–18",
            feed = Feed.PAGE,
            page = "https://source.android.com/docs/setup/build"
        ),
        Source(
            id = "originos",
            label = "OriginOS（vivo）",
            repo = "",
            kind = "厂商包",
            vendor = "OriginOS",
            note = "厂商封闭包：只在官方服务站按机型提供，需自备",
            android = "14–16",
            feed = Feed.VENDOR,
            page = "https://www.vivo.com.cn/originos"
        ),
        Source(
            id = "flyme",
            label = "Flyme（魅族）",
            repo = "",
            kind = "厂商包",
            vendor = "Flyme",
            note = "厂商封闭包：官网按机型给固件，需自备",
            android = "12–16",
            feed = Feed.VENDOR,
            page = "https://www.flyme.cn/"
        ),
        Source(
            id = "magicos",
            label = "MagicOS（荣耀）",
            repo = "",
            kind = "厂商包",
            vendor = "MagicOS",
            note = "厂商封闭包：官网/服务店给固件，需自备",
            android = "13–16",
            feed = Feed.VENDOR,
            page = "https://www.honor.com/cn/magic-os/"
        ),
        Source(
            id = "miui",
            label = "MIUI（小米）",
            repo = "",
            kind = "厂商包",
            vendor = "MIUI",
            note = "厂商封闭包：MIUI 论坛按机型给线刷/卡刷包，需自备",
            android = "10–14",
            feed = Feed.VENDOR,
            page = "https://www.miui.com/"
        ),
        Source(
            id = "hyperos",
            label = "HyperOS（小米）",
            repo = "",
            kind = "厂商包",
            vendor = "HyperOS",
            note = "厂商封闭包：官网按机型给固件，需自备",
            android = "14–17",
            feed = Feed.VENDOR,
            page = "https://hyperos.mi.com/"
        ),
        Source(
            id = "coloros",
            label = "ColorOS（OPPO）",
            repo = "",
            kind = "厂商包",
            vendor = "ColorOS",
            note = "厂商封闭包：官网按机型给固件，需自备",
            android = "12–17",
            feed = Feed.VENDOR,
            page = "https://www.coloros.com/"
        ),
        Source(
            id = "oneui",
            label = "One UI（三星）",
            repo = "",
            kind = "厂商包",
            vendor = "One UI",
            note = "厂商封闭包：官网/服务中心给固件，需自备",
            android = "12–17",
            feed = Feed.VENDOR,
            page = "https://www.samsung.com/cn/one-ui/"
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
        val finalUrl = resolve("https://github.com/$repo/releases/latest")
        val tag = finalUrl.substringAfter("/releases/tag/", "").substringBefore('?').trim()
        if (tag.isBlank()) error("看不出最新版本号（$finalUrl）")
        return URLDecoder.decode(tag, "UTF-8")
    }

    /**
     * 跟随 302 拿到最终地址。
     *
     * Android 的 HttpURLConnection（okhttp 后端）在 `instanceFollowRedirects` 打开时，
     * 有时候会在 302 之后复用一条已经被服务端半关的连接，读 body 时抛
     * "unexpected end of stream"。所以这里自己走跳转、每次都是新连接，并且
     * Connection: close + Accept-Encoding: identity，避免连接池和压缩流带来的半截响应。
     */
    private fun resolve(url: String, hops: Int = 5): String {
        var current = url
        repeat(hops) {
            val conn = open(current, accept = "text/html")
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: error("跳转没有 Location（HTTP $code）")
                    current = absolute(current, location)
                    return@repeat
                }
                if (code !in 200..299) error("最新版本页返回 HTTP $code")
                return current
            } finally {
                runCatching { conn.inputStream?.close() }
                conn.disconnect()
            }
        }
        error("跳转次数超过上限（$url）")
    }

    private fun open(url: String, accept: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("User-Agent", "ORT-UI/0.0.1 (+android)")
            setRequestProperty("Accept", accept)
            // 关键三行：不复用连接、不要压缩流、不要 keep-alive。
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Connection", "close")
        }

    /** 相对 Location 拼成绝对地址；测试里直接验证这一步。 */
    internal fun absolute(base: String, location: String): String {
        if (location.startsWith("http://") || location.startsWith("https://")) return location
        val root = Regex("^(https?://[^/]+)").find(base)?.groupValues?.get(1) ?: return location
        return if (location.startsWith("/")) root + location else root + "/" + location
    }

    private fun httpText(url: String, attempts: Int = 3): String {
        var last: Throwable? = null
        repeat(attempts) { attempt ->
            if (attempt > 0) runCatching { Thread.sleep(400L * attempt) }
            try {
                val conn = open(url, accept = "text/html")
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        // 4xx/5xx 重试也没用，直接说清楚。
                        error("附件列表返回 HTTP $code")
                    }
                    val expected = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (expected >= 0 && bytes.size.toLong() < expected) {
                        throw java.io.EOFException("只读到 ${bytes.size}/$expected 字节")
                    }
                    return String(bytes, Charsets.UTF_8)
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                last = e
                if (e.message?.contains("HTTP 4") == true || e.message?.contains("HTTP 5") == true) throw e
            }
        }
        error(
            "实时源连接中断（已试 $attempts 次）：" +
                (last?.message ?: last?.javaClass?.simpleName ?: "未知原因") +
                "。多半是到 GitHub 的连接被中途关掉，可稍后再试或用缓存"
        )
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