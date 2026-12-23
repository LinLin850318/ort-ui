// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import android.system.Os
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 用户空间（rootfs）管理：一个目录就是一套 Linux 系统。
 *
 * 不再有"镜像 + 分区 + 目标盘"这一套：这里就是一个 tar.gz 解出来的目录树，
 * 里面有什么二进制就跑什么二进制。中文、locale、包管理都在树里，跟着一起走。
 */
class RootfsStore(private val context: Context) {

    data class Entry(
        val id: String,
        val name: String,
        val dir: String,
        val distro: String,
        val installedAt: Long,
        val bytes: Long
    )

    private val root = File(context.filesDir, "guest").apply { mkdirs() }
    private val indexFile = File(root, "index.json")

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    fun rootDir(): File = root

    fun dirOf(id: String): File = File(root, id)

    fun reload() {
        val list: List<Entry> = runCatching {
            if (!indexFile.isFile) return@runCatching emptyList()
            val arr = org.json.JSONArray(indexFile.readText())
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Entry(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    dir = o.optString("dir"),
                    distro = o.optString("distro"),
                    installedAt = o.optLong("installedAt"),
                    bytes = o.optLong("bytes")
                )
            }
        }.getOrDefault(emptyList())
        _entries.value = list.filter { File(it.dir).isDirectory }
    }

    /** 内置 Alpine：解压到 guest/alpine，装完就能用。 */
    suspend fun installBuiltin(onStep: (String) -> Unit = {}) = withContext(Dispatchers.IO) {
        val dir = File(root, "alpine")
        _busy.value = "解包 Alpine"
        try {
            if (dir.exists()) dir.deleteRecursively()
            dir.mkdirs()
            onStep("解开 500 个文件…")
            context.assets.open("native/alpine-minirootfs.tgz").use { input ->
                TarExtractor.extractGz(input, dir) { count ->
                    if (count > 0 && count % 200 == 0) onStep("已解出 $count 个文件")
                }
            }
            onStep("写入 DNS 与 APK 镜像")
            prepare(dir)
            register("alpine", "Alpine Linux", dir, "Alpine 3.20 · arm64 · musl")
        } finally {
            _busy.value = null
        }
        reload()
    }

    /** 导入外部 rootfs（tar.gz / tgz），比如 Debian、Ubuntu 的 minirootfs。 */
    suspend fun importArchive(uri: Uri, displayName: String, onStep: (String) -> Unit = {}) =
        withContext(Dispatchers.IO) {
            val id = "guest-" + Integer.toHexString(displayName.hashCode())
            val dir = File(root, id)
            _busy.value = "导入 $displayName"
            try {
                if (dir.exists()) dir.deleteRecursively()
                dir.mkdirs()
                onStep("解包…")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    if (displayName.endsWith(".tar.gz") || displayName.endsWith(".tgz")) {
                        TarExtractor.extractGz(input, dir) { count ->
                            if (count > 0 && count % 200 == 0) onStep("已解出 $count 个文件")
                        }
                    } else {
                        TarExtractor.extract(input, dir) { count ->
                            if (count > 0 && count % 200 == 0) onStep("已解出 $count 个文件")
                        }
                    }
                } ?: throw IllegalStateException("读不到所选文件")
                prepare(dir)
                register(id, displayName.substringBeforeLast('.'), dir, detectDistro(dir))
            } finally {
                _busy.value = null
            }
            reload()
        }

    fun remove(id: String) {
        val dir = dirOf(id)
        if (dir.canonicalPath.startsWith(root.canonicalPath)) dir.deleteRecursively()
        reload()
    }

    fun sizeOf(dir: File): Long = runCatching {
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    private fun register(id: String, name: String, dir: File, distro: String): Entry {
        val entry = Entry(
            id = id,
            name = name,
            dir = dir.absolutePath,
            distro = distro,
            installedAt = System.currentTimeMillis(),
            bytes = sizeOf(dir)
        )
        val kept = _entries.value.filterNot { it.id == id } + entry
        _entries.value = kept
        persist(kept)
        return entry
    }

    private fun persist(list: List<Entry>) {
        val arr = org.json.JSONArray()
        list.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id).put("name", e.name).put("dir", e.dir)
                    .put("distro", e.distro).put("installedAt", e.installedAt).put("bytes", e.bytes)
            )
        }
        indexFile.writeText(arr.toString())
    }

    /** 解包之后的收尾：DNS、apk 镜像、hostname、必要的目录。 */
    private fun prepare(dir: File) {
        listOf("dev", "proc", "sys", "tmp", "root", "home", "etc/apk", "var/cache/apk").forEach {
            File(dir, it).mkdirs()
        }
        runCatching { File(dir, "dev/shm").mkdirs() }
        val dns = hostDns()
        runCatching { File(dir, "etc/resolv.conf").writeText(dns) }
        runCatching { File(dir, "etc/hostname").writeText("youguest\n") }
        runCatching { File(dir, "etc/hosts").writeText("127.0.0.1 localhost youguest\n::1 localhost\n") }
        // 国内网络下 Alpine 官方源慢，换成清华镜像（apk 会自己校验签名）。
        runCatching {
            val repos = File(dir, "etc/apk/repositories")
            if (repos.isFile) {
                val text = repos.readText()
                    .replace("https://dl-cdn.alpinelinux.org", "https://mirrors.tuna.tsinghua.edu.cn/alpine")
                repos.writeText(text)
            }
        }
        writeGuestScripts(dir)
        runCatching {
            val profile = File(dir, "etc/profile.d/youguest.sh")
            profile.parentFile?.mkdirs()
            profile.writeText(
                """
                export PS1='\[\e[36m\]youguest\[\e[0m\]:\[\e[33m\]\w\[\e[0m\]# '
                export EDITOR=vi
                export LANG=C.UTF-8
                cd /root 2>/dev/null || true
                """.trimIndent() + "\n"
            )
        }
    }

    /** 把 yg 与 yg-desktop 装进客机，权限 0755（PRoot 里不需要可执行位也能跑，但带上的更符合直觉）。 */
    private fun writeGuestScripts(dir: File) {
        runCatching {
            val bin = File(dir, "usr/local/bin").apply { mkdirs() }
            listOf(
                "yg" to GuestScripts.cli,
                "yg-desktop" to GuestScripts.desktop
            ).forEach { (name, text) ->
                val f = File(bin, name)
                f.writeText(text)
                runCatching { Os.chmod(f.absolutePath, 493) }   // 0755
            }
            val env = File(dir, "etc/youguest.env")
            if (!env.isFile) {
                env.writeText("# 桥启动后自动更新；也可以手动改\nYG_URL=http://127.0.0.1:7801\nYG_TOKEN=\n")
            }
        }
    }

    /** 桥每次启动（token 变化）后，把所有 rootfs 的 /etc/youguest.env 刷新一遍。 */
    fun writeBridgeEnv(url: String, token: String) {
        val text = GuestScripts.bridgeEnv(url, token)
        _entries.value.forEach { entry ->
            runCatching {
                File(entry.dir, "etc/youguest.env").writeText(text)
            }
        }
    }

    private fun detectDistro(dir: File): String = runCatching {
        val os = File(dir, "etc/os-release")
        if (!os.isFile) return@runCatching "未知 rootfs"
        val map = os.readLines().filter { '=' in it }.associate {
            it.substringBefore('=').trim() to it.substringAfter('=').trim().trim('"')
        }
        listOfNotNull(map["PRETTY_NAME"], map["ID"], map["VERSION_ID"]).distinct().joinToString(" ")
    }.getOrDefault("未知 rootfs")

    /** 宿主现在能用的 DNS，直接抄给客机，省得 apk 解析不了域名。 */
    private fun hostDns(): String {
        val fallback = listOf("223.5.5.5", "119.29.29.29")
        val servers = mutableListOf<String>()
        try {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            val net = cm?.activeNetwork
            val lp = if (cm != null && net != null) cm.getLinkProperties(net) else null
            lp?.dnsServers?.forEach { addr ->
                addr.hostAddress?.let { servers += it }
            }
        } catch (_: Throwable) {
            // 没有网络或没授权读网络属性时退回公共 DNS。
        }
        val list = if (servers.isEmpty()) fallback else servers.distinct()
        return list.joinToString("\n") { "nameserver $it" } + "\n"
    }

    fun installedAtText(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(millis))
}
