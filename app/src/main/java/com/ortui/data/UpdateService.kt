// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 更新检查：数据源是墨云统一更新服务仓库（Gitee 静态 JSON）。
 *
 * 地址：https://gitee.com/Xie-2010/MoYun-UpdateService/raw/master/config/ort-ui.json
 * 同一套 schema 和墨云其它应用一致，换应用只换配置文件名，不改代码。
 */
object UpdateService {

    const val REPO = "Xie-2010/MoYun-UpdateService"
    const val CONFIG_PATH = "config/ort-ui.json"

    /**
     * 多源取同一份配置：Gitee raw（会 302 到 raw.giteeusercontent）→ Gitee API（base64）
     * → GitHub 镜像仓库的 jsDelivr → raw.githubusercontent。
     *
     * 为什么要四个：只挂一个源的时候，某个域名在你那条运营商线路上不通，就成了
     * "永远没有新版本"，而且界面上还看不出是"没更新"还是"根本没查到"。
     */
    private val SOURCES = listOf(
        // ① 更新服务仓库（配置与发行版同一个仓库，自己发版时首选这条）
        Source(
            "GitHub raw",
            "https://raw.githubusercontent.com/LinLin850318/youguest-release/main/$CONFIG_PATH",
            json = true
        ),
        Source(
            "jsDelivr",
            "https://cdn.jsdelivr.net/gh/LinLin850318/youguest-release@main/$CONFIG_PATH",
            json = true
        ),
        // ② 主仓库里的镜像配置
        Source(
            "主仓 jsDelivr",
            "https://cdn.jsdelivr.net/gh/LinLin850318/ort-ui@main/$CONFIG_PATH",
            json = true
        ),
        Source(
            "主仓 raw",
            "https://raw.githubusercontent.com/LinLin850318/ort-ui/main/$CONFIG_PATH",
            json = true
        ),
        // ③ 国内兜底：Gitee raw 会 302 到 raw.giteeusercontent，再不行走 API
        Source("Gitee raw", "https://gitee.com/$REPO/raw/master/$CONFIG_PATH", json = true),
        Source(
            "Gitee API",
            "https://gitee.com/api/v5/repos/$REPO/contents/$CONFIG_PATH",
            json = false
        )
    )

    private data class Source(val label: String, val url: String, val json: Boolean)

    data class Release(
        val versionName: String,
        val versionCode: Int,
        val notes: String,
        val downloadUrl: String,
        val releasePage: String,
        val size: Long,
        val sha256: String,
        val force: Boolean,
        /** 这份数据是从哪个源拿到的，界面上会显示，排查时不用猜。 */
        val source: String = ""
    ) {
        fun newerThan(current: Int) = versionCode > current
    }

    /** 依次试每个源，第一个解析成功的赢；全失败时把每个源的失败原因拼起来。 */
    fun fetch(timeoutMs: Int = 6000): Result<Release> {
        val errors = mutableListOf<String>()
        for (source in SOURCES) {
            val text = runCatching { readText(source.url, timeoutMs) }
                .getOrElse {
                    errors += "${source.label}: ${it.message ?: "失败"}"
                    continue
                }
            val json = if (source.json) text else decodeContentApi(text)
            if (json == null) {
                errors += "${source.label}: 返回内容不是配置"
                continue
            }
            val parsed = runCatching { parse(json) }
            if (parsed.isSuccess) return Result.success(parsed.getOrThrow().copy(source = source.label))
            errors += "${source.label}: ${parsed.exceptionOrNull()?.message ?: "解析失败"}"
        }
        return Result.failure(IllegalStateException(errors.joinToString("；")))
    }

    private fun readText(url: String, timeoutMs: Int): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "YouGuest-Update/2")
        }
        return try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Gitee API 的 contents 接口返回 {"content":"<base64>","encoding":"base64"}。 */
    private fun decodeContentApi(text: String): String? = runCatching {
        val o = JSONObject(text)
        val raw = o.optString("content")
        if (raw.isBlank()) return null
        val cleaned = raw.replace("\n", "").replace("\r", "").filterNot { it == '\n' || it == '\r' }
        String(android.util.Base64.decode(cleaned, android.util.Base64.DEFAULT), Charsets.UTF_8)
    }.getOrNull()

    fun parse(text: String): Release {
        val o = JSONObject(text)
        val links = o.optJSONArray("downloadLinks")
        val firstLink = if (links != null && links.length() > 0) {
            links.optJSONObject(0)?.optString("url").orEmpty()
        } else ""
        val url = o.optString("downloadUrl").ifBlank {
            o.optString("apkUrl").ifBlank { o.optString("url").ifBlank { firstLink } }
        }
        return Release(
            versionName = o.optString("versionName", o.optString("latestVersion", "?")),
            versionCode = o.optInt("versionCode", 0),
            notes = o.optString("changelog").ifBlank { o.optString("releaseNotes") },
            downloadUrl = url,
            releasePage = o.optString("releasePage"),
            size = o.optLong("size", o.optLong("fileSize", 0L)),
            sha256 = o.optString("sha256"),
            force = o.optBoolean("force", o.optBoolean("forceUpdate", false))
        )
    }
}
