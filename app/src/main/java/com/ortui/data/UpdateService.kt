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
    private const val RAW = "https://gitee.com/$REPO/raw/master/"

    data class Release(
        val versionName: String,
        val versionCode: Int,
        val notes: String,
        val downloadUrl: String,
        val releasePage: String,
        val size: Long,
        val sha256: String,
        val force: Boolean
    ) {
        fun newerThan(current: Int) = versionCode > current
    }

    fun fetch(timeoutMs: Int = 6000): Result<Release> = runCatching {
        val conn = (URL(RAW + CONFIG_PATH).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
        }
        val text = try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        parse(text)
    }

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