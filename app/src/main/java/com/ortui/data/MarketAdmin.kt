// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The market's own shelf: entries the maintainer writes on the phone, kept in the config
 * repository (`ort-ui-config`) so every install sees the same list and the images are hosted
 * beside it. Editing is behind the developer password and a long press on the market title;
 * the app never ships that password in a readable resource — it is compared here, in code.
 */
object MarketAdmin {

    const val PASSWORD = "Snowy"
    const val REPO = "Xie-2010/ort-ui-config"
    const val FILE = "roms.json"
    /* 写操作令牌不落库：由 local.properties / 环境变量 MARKET_TOKEN 注入 BuildConfig，
     * 公开源码里为空字符串，此时只读浏览可用，保存/上传返回未配置错误。 */
    private val TOKEN: String get() = com.ortui.BuildConfig.MARKET_TOKEN
    fun hasToken(): Boolean = TOKEN.isNotBlank()
    private const val BRANCH = "main"
    private const val RAW = "https://gitee.com/$REPO/raw/$BRANCH/"

    data class Entry(
        val id: String,
        val name: String,
        val vendor: String,
        val version: String,
        val sizeBytes: Long,
        val android: String,
        val tags: List<String>,
        val description: String,
        val url: String,
        val images: List<String>
    ) {
        fun sizeText(): String = when {
            sizeBytes >= 1L shl 30 -> String.format("%.2f GB", sizeBytes / (1L shl 30).toDouble())
            sizeBytes >= 1L shl 20 -> String.format("%.0f MB", sizeBytes / (1L shl 20).toDouble())
            sizeBytes > 0 -> "${sizeBytes / 1024} KB"
            else -> ""
        }
    }

    fun passwordOk(input: String): Boolean = input.trim() == PASSWORD

    // ---- network (blocking; call off the main thread) ----

    private fun open(url: String, method: String, body: ByteArray? = null): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "ORT-UI/0.0.1 (+android)")
        c.setRequestProperty("Accept", "application/json, */*")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(body) }
        }
        return c
    }

    private fun read(c: HttpURLConnection): String =
        (if (c.responseCode in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()

    /** The repository's file: its entries and its blob sha (needed to replace it). */
    private fun fetchFile(): Pair<List<Entry>, String?> {
        val c = open(
            "https://gitee.com/api/v5/repos/$REPO/contents/$FILE?access_token=$TOKEN&ref=$BRANCH",
            "GET"
        )
        val text = read(c)
        if (c.responseCode !in 200..299) return emptyList<Entry>() to null
        val json = JSONObject(text)
        val sha = json.optString("sha").takeIf { it.isNotBlank() }
        val content = json.optString("content").replace("\n", "")
        if (content.isBlank()) return emptyList<Entry>() to sha
        val decoded = String(Base64.decode(content, Base64.DEFAULT), Charsets.UTF_8)
        return parse(decoded) to sha
    }

    fun load(context: Context): List<Entry> {
        val (remote, _) = try {
            fetchFile()
        } catch (t: Throwable) {
            emptyList<Entry>() to null
        }
        if (remote.isNotEmpty()) {
            cache(context, serialize(remote))
            return remote
        }
        return parse(context.getSharedPreferences("market-admin", Context.MODE_PRIVATE)
            .getString("cache", "") ?: "")
    }

    private fun cache(context: Context, json: String) {
        context.getSharedPreferences("market-admin", Context.MODE_PRIVATE).edit()
            .putString("cache", json).apply()
    }

    fun parse(json: String): List<Entry> = try {
        val array = if (json.trimStart().startsWith("[")) JSONArray(json) else JSONObject(json).optJSONArray("entries") ?: JSONArray()
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("url")
            if (url.isBlank()) return@mapNotNull null
            Entry(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = o.optString("name"),
                vendor = o.optString("vendor"),
                version = o.optString("version"),
                sizeBytes = o.optLong("size"),
                android = o.optString("android"),
                tags = o.optJSONArray("tags")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList(),
                description = o.optString("description"),
                url = url,
                images = o.optJSONArray("images")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            )
        }
    } catch (t: Throwable) {
        emptyList()
    }

    fun serialize(entries: List<Entry>): String {
        val array = JSONArray()
        entries.forEach { e ->
            array.put(JSONObject().apply {
                put("id", e.id)
                put("name", e.name)
                put("vendor", e.vendor)
                put("version", e.version)
                put("size", e.sizeBytes)
                put("android", e.android)
                put("tags", JSONArray(e.tags))
                put("description", e.description)
                put("url", e.url)
                put("images", JSONArray(e.images))
            })
        }
        return array.toString(2)
    }

    /** Adds or replaces one entry (same id) and writes the whole list back. */
    fun save(context: Context, entry: Entry): String {
        val (current, sha) = fetchFile()
        val merged = current.filterNot { it.id == entry.id } + entry
        val body = JSONObject().apply {
            put("access_token", TOKEN)
            put("content", Base64.encodeToString(serialize(merged).toByteArray(), Base64.NO_WRAP))
            put("message", "market: ${if (sha == null) "add" else "update"} ${entry.name}")
            put("branch", BRANCH)
            if (sha != null) put("sha", sha)
        }.toString().toByteArray()
        val c = open("https://gitee.com/api/v5/repos/$REPO/contents/$FILE", "PUT", body)
        val text = read(c)
        if (c.responseCode !in 200..299) throw IllegalStateException("保存失败 ${c.responseCode}: ${text.take(160)}")
        cache(context, serialize(merged))
        return "已保存 ${merged.size} 条"
    }

    /** Uploads one screenshot beside the list and returns the URL the entry should carry. */
    fun uploadImage(name: String, bytes: ByteArray): String {
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(48)
        val path = "roms/${System.currentTimeMillis()}-$safe"
        val body = JSONObject().apply {
            put("access_token", TOKEN)
            put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
            put("message", "market: image $safe")
            put("branch", BRANCH)
        }.toString().toByteArray()
        val c = open("https://gitee.com/api/v5/repos/$REPO/contents/$path", "PUT", body)
        val text = read(c)
        if (c.responseCode !in 200..299) throw IllegalStateException("图片上传失败 ${c.responseCode}: ${text.take(120)}")
        return RAW + path
    }
}