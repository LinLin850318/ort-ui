// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 极简 OCI / Docker Registry v2 客户端：只做一件事——把一个 arm64 镜像的层，边下边解到目录里。
 *
 * 为什么需要它：deepin、openKylin 这些发行版**没有**单独的 arm64 rootfs 压缩包，它们只发镜像
 * （而镜像本身就是一层层 tar 叠出来的 rootfs）。要想"一键装"，就得自己会讲 Registry 协议。
 *
 * 协议链路（匿名可拉，不需要任何 token 账号）：
 *   1. `auth.docker.io/token?scope=repository:<repo>:pull` 换 Bearer token；
 *   2. `GET /v2/<repo>/manifests/<tag>`，可能是 index（多架构）也可能是单架构 manifest；
 *   3. index 里挑 `platform.architecture == arm64 && os == linux`，再取那份 manifest；
 *   4. 对每个 layer `GET /v2/<repo>/blobs/<digest>`，写成 `tar.gz` 流直接喂给 TarExtractor。
 *
 * 三个坑：
 * - 层是有顺序的、且带白化条目，必须**按顺序解到同一个目录**，不能并行；
 * - 请求要 `Accept-Encoding: identity`，层本身已经是 gzip，让 HTTP 层再压一遍只是白烧 CPU；
 * - 国内直连 registry-1.docker.io 经常超时，所以带一组反代回退（见 [HOSTS]）。
 */
object OciImage {

    data class Layer(val digest: String, val size: Long, val gzip: Boolean)

    /** 解析好的拉取计划：host + token + 层清单，三者一起用。 */
    data class Plan(
        val host: String,
        val token: String?,
        val repo: String,
        val layers: List<Layer>
    ) {
        val totalBytes: Long get() = layers.sumOf { it.size }
    }

    /**
     * 主机回退顺序：官方 → 公益反代。2026-12 实测 `dockerproxy.net` 匿名可读 manifest 与 blob，
     * 用来兜住国内网络下 registry-1 连不上的情况。
     */
    private val HOSTS = listOf(
        "registry-1.docker.io" to true,
        "dockerproxy.net" to false,
        "docker.m.daocloud.io" to true
    )

    private const val MANIFEST_ACCEPT =
        "application/vnd.oci.image.index.v1+json," +
            "application/vnd.docker.distribution.manifest.list.v2+json," +
            "application/vnd.oci.image.manifest.v1+json," +
            "application/vnd.docker.distribution.manifest.v2+json"

    /** 依次试每个主机，第一个成功的赢。 */
    fun resolve(repo: String, tag: String, arch: String = "arm64"): Plan {
        var last: Throwable? = null
        for ((host, needsToken) in HOSTS) {
            try {
                return resolveOn(host, needsToken, repo, tag, arch)
            } catch (t: Throwable) {
                last = t
            }
        }
        throw IllegalStateException(
            "拉不到镜像 $repo:$tag（${last?.message ?: "网络不通"}）。" +
                "换一个系统，或检查网络后重试。"
        )
    }

    private fun resolveOn(
        host: String,
        needsToken: Boolean,
        repo: String,
        tag: String,
        arch: String
    ): Plan {
        val token = runCatching { token(repo) }.getOrNull()
        if (needsToken && token.isNullOrBlank()) throw IllegalStateException("拿不到镜像 token")
        val body = getText(host, "/v2/$repo/manifests/$tag", token, MANIFEST_ACCEPT)
        val root = JSONObject(body)
        if (root.has("manifests")) {
            val arr = root.getJSONArray("manifests")
            var digest: String? = null
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val p = o.optJSONObject("platform") ?: continue
                val a = p.optString("architecture")
                val os = p.optString("os").ifBlank { "linux" }
                if (a == arch && os == "linux") {
                    digest = o.optString("digest").takeIf { it.isNotBlank() }
                    if (digest != null) break
                }
            }
            if (digest == null) {
                throw IllegalStateException("这个镜像没有 $arch 版本（多半只发了 amd64）")
            }
            val sub = JSONObject(getText(host, "/v2/$repo/manifests/$digest", token, MANIFEST_ACCEPT))
            return planOf(host, token, repo, sub)
        }
        return planOf(host, token, repo, root)
    }

    private fun planOf(host: String, token: String?, repo: String, manifest: JSONObject): Plan {
        val arr = manifest.optJSONArray("layers")
            ?: throw IllegalStateException("镜像 manifest 里没有 layers")
        val layers = ArrayList<Layer>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val type = o.optString("mediaType")
            if (type.contains("zstd")) {
                throw IllegalStateException("这个镜像用了 zstd 层，当前解包器不支持")
            }
            layers += Layer(
                digest = o.getString("digest"),
                size = o.optLong("size"),
                gzip = !type.endsWith("tar") // tar+gzip / diff.tar.gzip 都是 gzip
            )
        }
        if (layers.isEmpty()) throw IllegalStateException("镜像里没有可解包的内容")
        return Plan(host, token, repo, layers)
    }

    /**
     * 按顺序把每层解到 [target]。
     *
     * 层先落盘再解，不是图省事：一个 debian 层 30–80 MB，边下边解只有一条 TCP 流，
     * 实测被丢包压到 300 KB/s 上下；落盘走 [Net] 的 6 路 Range，能到十几 MB/s，
     * 多花一份临时空间换十几倍时间，划算。
     */
    fun extract(
        plan: Plan,
        target: File,
        onStep: (String) -> Unit,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        cacheDir: File? = null
    ) {
        val total = plan.totalBytes
        var done = 0L
        val scratch = cacheDir ?: File(target, ".yg-layer.tmp").apply { parentFile?.mkdirs() }
        plan.layers.forEachIndexed { index, layer ->
            onStep(
                "展开第 ${index + 1}/${plan.layers.size} 层" +
                    if (layer.size > 0) "（${layer.size / 1024 / 1024} MB）" else ""
            )
            val blob = File(scratch, "layer-${index}-${layer.digest.substringAfter(':').take(12)}.blob")
            try {
                val headers = buildMap {
                    if (plan.token != null) put("Authorization", "Bearer ${plan.token}")
                }
                Net.download(
                    "https://${plan.host}/v2/${plan.repo}/blobs/${layer.digest}",
                    blob,
                    connections = 6,
                    headers = headers
                ) { got, len, speed ->
                    val base = done
                    onProgress(base + got, total)
                    if (layer.size > 8L * 1024 * 1024) {
                        onStep(
                            "第 ${index + 1} 层 ${got / 1024 / 1024} / ${layer.size / 1024 / 1024} MB" +
                                " · ${Net.fmtSpeed(speed)}"
                        )
                    }
                }
                onStep("解包第 ${index + 1} 层…")
                blob.inputStream().buffered(256 * 1024).use { input ->
                    if (layer.gzip) {
                        TarExtractor.extractGz(input, target, oci = true)
                    } else {
                        TarExtractor.extract(input, target, oci = true)
                    }
                }
            } finally {
                runCatching { blob.delete() }
            }
            done += layer.size.coerceAtLeast(0)
        }
        onProgress(total, total)
    }

    private fun token(repo: String): String {
        val url = "https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repo:pull"
        val c = open(url, null, "application/json")
        try {
            if (c.responseCode !in 200..299) throw IllegalStateException("token HTTP ${c.responseCode}")
            val text = c.inputStream.bufferedReader().readText()
            return JSONObject(text).optString("token").ifBlank {
                JSONObject(text).optString("access_token")
            }
        } finally {
            runCatching { c.disconnect() }
        }
    }

    private fun getText(host: String, path: String, token: String?, accept: String): String {
        val c = open("https://$host$path", token, accept)
        try {
            val code = c.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("$host 返回 HTTP $code")
            }
            return c.inputStream.bufferedReader().readText()
        } finally {
            runCatching { c.disconnect() }
        }
    }

    private fun open(url: String, token: String?, accept: String?): HttpURLConnection {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "YouGuest/1.0 (Android)")
            setRequestProperty("Accept-Encoding", "identity")
        }
        if (!token.isNullOrBlank()) c.setRequestProperty("Authorization", "Bearer $token")
        if (accept != null) c.setRequestProperty("Accept", accept)
        return c
    }

    /** 只数读了多少字节，用来算跨层的总进度。 */
    private class CountingStream(
        input: InputStream,
        private val onRead: (Long) -> Unit
    ) : FilterInputStream(input) {
        private var read = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                read++
                maybeReport()
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                read += n
                maybeReport()
            }
            return n
        }

        private var step = 0L
        private fun maybeReport() {
            if (read - step > 8L * 1024 * 1024) {
                step = read
                onRead(read)
            }
        }
    }
}
