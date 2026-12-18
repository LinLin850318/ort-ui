// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * ROM 市场：一份可配置的索引 + 一组官方入口。
 *
 * 两条原则，写在代码里而不是文案里：
 * 1. 只有索引真的给了直链才会下载；内置条目只有落地页，点开是浏览器，不假装能"一键装"。
 * 2. 索引给了 SHA-256 就必须对得上，对不上就删文件报错。
 */
object RomMarket {

    /** 一条可下载或可跳转的镜像条目。 */
    data class Entry(
        val id: String,
        val title: String,
        val vendor: String,
        val kind: String,
        val api: Int?,
        val sizeBytes: Long,
        val url: String?,
        val page: String?,
        val sha256: String?,
        val note: String,
        val official: Boolean
    ) {
        val downloadable: Boolean get() = !url.isNullOrBlank() && url.startsWith("http")
    }

    /** 内置：只放官方落地页。没有直链，所以界面上是"打开来源"。 */
    val builtin: List<Entry> = listOf(
        Entry(
            "gsi", "Android GSI", "Google", "GSI", null, 0, null,
            "https://developer.android.com/topic/generic-system-image/releases",
            null, "官方 GSI 只发 system，boot 与 vendor_boot 要用本机的", true
        ),
        Entry(
            "aosp", "AOSP 构建", "AOSP", "通用安卓", null, 0, null,
            "https://source.android.com/docs/setup/build", null,
            "自己编 system.img，产物可直接导入", true
        ),
        Entry(
            "lineage", "LineageOS", "LineageOS", "厂商 ROM", null, 0, null,
            "https://download.lineageos.org/", null,
            "按机型下载卡刷包，导入时走 payload / system.new.dat 解析", true
        ),
        Entry(
            "ohos", "OpenHarmony", "开放原子基金会", "开源鸿蒙", null, 0, null,
            "https://gitee.com/openharmony/docs", null,
            "标准系统需要 image 目录里完整的 vendor 与 hdfconfig", true
        ),
        Entry(
            "ipsw", "iOS / iPadOS", "Apple", "iOS", null, 0, null,
            "https://ipsw.me/", null,
            "取内核与设备树；整机固件由本应用按机型下载", true
        ),
        Entry(
            "debian", "Debian arm64", "Debian", "Linux", null, 0, null,
            "https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/", null,
            "netinst 与 DVD 都能起，建议 netinst", true
        ),
        Entry(
            "ubuntu", "Ubuntu arm64", "Canonical", "Linux", null, 0, null,
            "https://cdimage.ubuntu.com/releases/24.04/release/", null,
            "server 版比 desktop 轻，串口能拿到登录", true
        ),
        Entry(
            "fedora", "Fedora aarch64", "Fedora", "Linux", null, 0, null,
            "https://download.fedoraproject.org/pub/fedora/linux/releases/", null,
            "与 RHEL 系同源，适合验证 dnf 与内核模块", true
        ),
        Entry(
            "alpine", "Alpine", "Alpine", "Linux", null, 0, null,
            "https://alpinelinux.org/downloads/", null,
            "aarch64 virt 镜像最小，起得最快", true
        ),
        Entry(
            "archarm", "Arch Linux ARM", "Arch", "Linux", null, 0, null,
            "https://archlinuxarm.org/", null,
            "滚动发行版，只有 rootfs 时需要自备内核", true
        ),
        Entry(
            "winarm", "Windows 11 ARM64", "Microsoft", "Windows", null, 0, null,
            "https://www.microsoft.com/software-download/windows11arm64", null,
            "ISO 需自备 ARM64 版；x86 版在这个引擎里跑不起来", true
        )
    )

    /** 索引的 JSON 结构；字段缺了就用空值，不因为少一个字段拒绝整份索引。 */
    fun parseIndex(json: String): List<Entry> {
        val arr = JSONObject(json).optJSONArray("entries") ?: JSONArray()
        return List(arr.length()) { i ->
            val o = arr.optJSONObject(i) ?: JSONObject()
            Entry(
                id = o.optString("id").ifBlank { "e$i" },
                title = o.optString("title").ifBlank { "未命名" },
                vendor = o.optString("vendor"),
                kind = o.optString("kind").ifBlank { "镜像" },
                api = if (o.has("api")) o.optInt("api") else null,
                sizeBytes = o.optLong("size"),
                url = o.optString("url").ifBlank { null },
                page = o.optString("page").ifBlank { null },
                sha256 = o.optString("sha256").lowercase(Locale.US).ifBlank { null },
                note = o.optString("note"),
                official = o.optBoolean("official", false)
            )
        }
    }

    suspend fun fetch(indexUrl: String): Result<List<Entry>> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(indexUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", "ORT-UI/0.0.1")
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = conn.responseCode
                if (code != 200) error("索引返回 HTTP $code")
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                parseIndex(text).also { if (it.isEmpty()) error("索引里没有条目") }
            } finally {
                conn.disconnect()
            }
        }
    }

    /** 下载到 [dir]，按需校验 SHA-256；任何一步不对都删掉半成品再报错。 */
    suspend fun download(
        entry: Entry,
        dir: File,
        onProgress: (Int, Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val url = entry.url ?: error("这条没有直链")
        dir.mkdirs()
        val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "${entry.id}.img" }
        val out = File(dir, "${entry.id}-$name")
        val part = File(dir, "${out.name}.part")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "ORT-UI/0.0.1")
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("下载返回 HTTP $code")
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(part).use { sink ->
                conn.inputStream.use { source ->
                    val buf = ByteArray(256 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val read = source.read(buf)
                        if (read <= 0) break
                        sink.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        done += read
                        val pct = if (total > 0) ((done * 100) / total).toInt() else 0
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct, done)
                        }
                    }
                    if (total > 0 && done != total) error("下载不完整：$done / $total")
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (entry.sha256 != null && sha != entry.sha256) {
                part.delete()
                error("SHA-256 不匹配\n期望 ${entry.sha256}\n实际 $sha")
            }
            if (out.exists()) out.delete()
            part.renameTo(out)
            out
        } finally {
            conn.disconnect()
        }
    }
}