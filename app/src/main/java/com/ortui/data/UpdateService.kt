// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import android.telephony.TelephonyManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 更新检查。
 *
 * 数据源分两类，**按用户所在网络挑顺序**：
 * - 国外网络（或 GitHub 能直连）：youguest-release 仓库的 raw / jsDelivr 优先，
 *   GitHub 上那份配置与发行版在同一个仓库里，最新最全。
 * - 国内网络：GitHub 的 raw 域名经常连不上或极慢，这时**先走国内镜像与 Gitee**，
 *   GitHub 只作为最后兜底，而不是"等它超时 6 秒 ×2 再换"。
 *
 * 取配置一律**并发**：六个源同时发，谁先成功用谁（同一优先级内按顺序挑），
 * 这样"某个域名在你这儿不通"只会让检查慢一点点，不会慢成半分钟。
 */
object UpdateService {

    const val REPO = "Xie-2010/MoYun-UpdateService"
    const val CONFIG_PATH = "config/ort-ui.json"

    private data class Source(
        val label: String,
        val url: String,
        /** Gitee contents 接口要 base64 解一层。 */
        val json: Boolean,
        /** true = 走 GitHub/海外 CDN，国内线路上经常不通。 */
        val overseas: Boolean
    )

    private val SOURCES = listOf(
        // ① 更新服务仓库（配置 + 发行版同一个仓库）
        Source(
            "GitHub raw",
            "https://raw.githubusercontent.com/LinLin850318/youguest-release/main/$CONFIG_PATH",
            json = true, overseas = true
        ),
        Source(
            "jsDelivr",
            "https://cdn.jsdelivr.net/gh/LinLin850318/youguest-release@main/$CONFIG_PATH",
            json = true, overseas = true
        ),
        // ② Gitee 更新服务（国内线路的首选）
        Source("Gitee raw", "https://gitee.com/$REPO/raw/master/$CONFIG_PATH", json = true, overseas = false),
        Source(
            "Gitee API",
            "https://gitee.com/api/v5/repos/$REPO/contents/$CONFIG_PATH",
            json = false, overseas = false
        ),
        // ③ 主仓库里的镜像配置
        Source(
            "主仓 jsDelivr",
            "https://cdn.jsdelivr.net/gh/LinLin850318/ort-ui@main/$CONFIG_PATH",
            json = true, overseas = true
        ),
        Source(
            "主仓 raw",
            "https://raw.githubusercontent.com/LinLin850318/ort-ui/main/$CONFIG_PATH",
            json = true, overseas = true
        )
    )

    data class Link(val name: String, val url: String)

    data class Release(
        val versionName: String,
        val versionCode: Int,
        val notes: String,
        val downloadUrl: String,
        val releasePage: String,
        val size: Long,
        val sha256: String,
        val force: Boolean,
        val links: List<Link> = emptyList(),
        /** 这份数据是从哪个源拿到的，界面上会显示，排查时不用猜。 */
        val source: String = "",
        /** 当前网络更适合用哪条下载链接（国内直链 / GitHub）。 */
        val preferOverseas: Boolean = false
    ) {
        fun newerThan(current: Int) = versionCode > current

        /** 按网络环境挑下载地址：国内走直链（豆包 CDN），国外走 GitHub Release。 */
        fun bestDownload(): String {
            if (links.isEmpty()) return downloadUrl
            val gh = links.firstOrNull { it.url.contains("github.com", true) }
            val cn = links.firstOrNull { !it.url.contains("github.com", true) }
            return when {
                preferOverseas -> (gh ?: cn)?.url ?: downloadUrl
                else -> (cn ?: gh)?.url ?: downloadUrl
            }
        }
    }

    /**
     * 当前网络算不算"国外"。
     *
     * 先用运营商给的网络国家码（不需要权限，漫游时也是对的），拿不到再看系统语言区域。
     * 两个都拿不到就按国内处理——国内用户是绝大多数，且国内源对国外网络同样能用，
     * 反过来（国外网络打国内源）会明显更慢，所以默认值取"国内优先"最稳。
     */
    fun isOverseas(context: Context): Boolean {
        val iso = runCatching {
            context.getSystemService(TelephonyManager::class.java)?.networkCountryIso
        }.getOrNull()
        if (!iso.isNullOrBlank() && iso.length == 2) return !iso.equals("cn", ignoreCase = true)
        val country = Locale.getDefault().country
        if (country.isNotBlank()) return !country.equals("CN", ignoreCase = true)
        return false
    }

    private fun ordered(context: Context?): List<Source> {
        val overseas = context != null && isOverseas(context)
        // 国外：GitHub 系在前；国内：Gitee 系在前，GitHub 只当兜底。
        return if (overseas) SOURCES else SOURCES.sortedBy { if (it.overseas) 1 else 0 }
    }

    /** 并发试所有源，取优先级最高（列表靠前）的成功结果；全失败时把每个源的原因拼起来。 */
    fun fetch(context: Context? = null, timeoutMs: Int = 8000): Result<Release> {
        val sources = ordered(context)
        val overseas = context != null && isOverseas(context)
        val pool = Executors.newFixedThreadPool(sources.size.coerceAtMost(6))
        return try {
            val futures = sources.map { source ->
                pool.submit(
                    Callable {
                        runCatching {
                            val text = readText(source.url, timeoutMs)
                            val json = if (source.json) text else decodeContentApi(text)
                            if (json == null) error("返回内容不是配置")
                            parse(json).copy(
                                source = source.label,
                                preferOverseas = overseas
                            )
                        }
                    }
                )
            }
            val deadline = System.currentTimeMillis() + timeoutMs + 2500L
            val errors = mutableListOf<String>()
            for ((index, future) in futures.withIndex()) {
                val source = sources[index]
                val left = deadline - System.currentTimeMillis()
                val got = runCatching { future.get(left.coerceAtLeast(200L), TimeUnit.MILLISECONDS) }.getOrNull()
                val value = got?.getOrNull()
                if (value != null) return Result.success(value)
                val why = got?.exceptionOrNull()?.message ?: "超时"
                errors += "${source.label}: $why"
            }
            Result.failure(IllegalStateException(errors.joinToString("；")))
        } finally {
            pool.shutdownNow()
        }
    }

    private fun readText(url: String, timeoutMs: Int): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "YouGuest-Update/3")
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
        val cleaned = raw.replace("\n", "").replace("\r", "")
        String(android.util.Base64.decode(cleaned, android.util.Base64.DEFAULT), Charsets.UTF_8)
    }.getOrNull()

    fun parse(text: String): Release {
        val o = JSONObject(text)
        val links = mutableListOf<Link>()
        o.optJSONArray("downloadLinks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val url = item.optString("url")
                if (url.isNotBlank()) links += Link(item.optString("name", "下载"), url)
            }
        }
        val firstLink = links.firstOrNull()?.url.orEmpty()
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
            force = o.optBoolean("force", o.optBoolean("forceUpdate", false)),
            links = links
        )
    }
}
