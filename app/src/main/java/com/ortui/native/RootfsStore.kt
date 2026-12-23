// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import android.net.Uri
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 用户空间（rootfs）管理：一个目录就是一套 Linux 系统。
 *
 * 这里没有"镜像 + 分区 + 目标盘"：就是一个 tar.gz 解出来的目录树，里面有什么二进制
 * 就跑什么二进制。中文、locale、包管理都在树里，跟着一起走。
 *
 * 安装是**事务式**的：先解到 `guest/.staging-*`，验过关键文件才原子换上去；中途失败
 * 只删半成品，原来那套一个字节都不动。手机上最贵的就是用户已经装好的那套环境，不能
 * 因为一次下载失败就没了。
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

    /** 体检结果：issues 为空才算健康。 */
    data class Health(val ok: Boolean, val issues: List<String>, val detail: String)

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
            val arr = JSONArray(indexFile.readText())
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
        // 顺手把上次崩在半路的半成品扫掉（超过 1 小时的 staging/trash）。
        runCatching { sweepStaging() }
    }

    private fun sweepStaging() {
        val now = System.currentTimeMillis()
        root.listFiles()?.forEach { f ->
            val name = f.name
            if ((name.startsWith(".staging-") || name.startsWith(".trash-")) &&
                now - f.lastModified() > 3600_000L
            ) {
                runCatching { f.deleteRecursively() }
            }
        }
    }

    /** 内置 Alpine：解压到 guest/alpine，装完就能用（事务式，失败回滚）。 */
    suspend fun installBuiltin(onStep: (String) -> Unit = {}) = withContext(Dispatchers.IO) {
        _busy.value = "解包 Alpine"
        try {
            requireSpace(need = 60L * 1024 * 1024)
            onStep("准备临时目录…")
            val staging = freshStaging("alpine")
            try {
                context.assets.open("native/alpine-minirootfs.tgz").use { input ->
                    TarExtractor.extractGz(input, staging) { count ->
                        if (count > 0 && count % 200 == 0) onStep("已解出 $count 个文件")
                    }
                }
                val problem = sanity(staging)
                if (problem != null) throw IllegalStateException("解包结果不完整：$problem")
                onStep("写入 DNS、apk 镜像、yg 工具")
                prepare(staging)
                swapIn(staging, File(root, "alpine"))
            } catch (t: Throwable) {
                runCatching { staging.deleteRecursively() }
                throw t
            }
            register("alpine", "Alpine Linux", File(root, "alpine"), "Alpine 3.20 · arm64 · musl")
        } finally {
            _busy.value = null
        }
        reload()
    }

    /** 导入外部 rootfs（tar.gz / tgz），比如 Debian、Ubuntu 的 minirootfs。 */
    suspend fun importArchive(uri: Uri, displayName: String, onStep: (String) -> Unit = {}) =
        withContext(Dispatchers.IO) {
            val clean = displayName.substringBeforeLast('.').ifBlank { "导入的系统" }
            val id = "guest-" + digest(clean + displayName).take(8)
            _busy.value = "导入 $clean"
            try {
                requireSpace(need = 400L * 1024 * 1024)
                val staging = freshStaging(id)
                try {
                    onStep("解包…")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        if (displayName.endsWith(".tar.gz") || displayName.endsWith(".tgz") ||
                            displayName.endsWith(".tar.xz") || displayName.endsWith(".tgz.part")
                        ) {
                            TarExtractor.extractGz(input, staging) { count ->
                                if (count > 0 && count % 200 == 0) onStep("已解出 $count 个文件")
                            }
                        } else {
                            TarExtractor.extract(input, staging) { count ->
                                if (count > 0 && count % 200 == 0) onStep("已解出 $count 个文件")
                            }
                        }
                    } ?: throw IllegalStateException("读不到所选文件")
                    val problem = sanity(staging)
                    if (problem != null) throw IllegalStateException("这不是一套能跑的 rootfs：$problem")
                    prepare(staging)
                    swapIn(staging, File(root, id))
                } catch (t: Throwable) {
                    runCatching { staging.deleteRecursively() }
                    throw t
                }
                register(id, clean, File(root, id), detectDistro(File(root, id)))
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

    fun rename(id: String, newName: String) {
        val list = _entries.value.map { if (it.id == id) it.copy(name = newName) else it }
        _entries.value = list
        persist(list)
    }

    fun sizeOf(dir: File): Long = runCatching {
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    /** 体检：关键文件在不在，脚本还能不能跑。 */
    fun healthOf(entry: Entry): Health = runCatching {
        val dir = File(entry.dir)
        val issues = mutableListOf<String>()
        if (!dir.isDirectory) issues += "目录不见了"
        listOf("bin/sh", "etc/os-release", "usr/local/bin/yg", "usr/local/bin/yg-desktop").forEach { p ->
            if (!File(dir, p).exists()) issues += "缺 $p"
        }
        if (!File(dir, "etc/resolv.conf").isFile) issues += "缺 DNS 配置"
        val repos = File(dir, "etc/apk/repositories")
        if (!repos.isFile) issues += "缺 apk 源"
        val frees = dir.usableSpace
        if (dir.isDirectory && frees < 200L * 1024 * 1024) issues += "剩余空间不足 200 MB"
        Health(issues.isEmpty(), issues, "PRoot · ${entry.distro.ifBlank { "未知" }}")
    }.getOrElse { Health(false, listOf(it.message ?: "读不了这个目录"), "—") }

    /** 修一遍能修的：脚本、DNS、镜像源、目录权限。不动用户的软件与文件。 */
    fun repair(entry: Entry): List<String> {
        val dir = File(entry.dir)
        val done = mutableListOf<String>()
        runCatching {
            if (!dir.isDirectory) return listOf("目录不存在，修不了")
            ensureDirs(dir)
            writeGuestScripts(dir)
            writeDns(dir); done += "DNS"
            writeMirrors(dir); done += "apk 镜像"
            writeProfile(dir); done += "profile"
            writeBridgeEnvFor(dir); done += "桥地址"
        }
        reload()
        return done
    }

    /** 重新挂上桥地址（token 变了或用户手动改过）。 */
    fun refreshBridgeEnv() {
        _entries.value.forEach { writeBridgeEnvFor(File(it.dir)) }
    }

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
        val arr = JSONArray()
        list.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id).put("name", e.name).put("dir", e.dir)
                    .put("distro", e.distro).put("installedAt", e.installedAt).put("bytes", e.bytes)
            )
        }
        indexFile.writeText(arr.toString())
    }

    private fun freshStaging(tag: String): File {
        val dir = File(root, ".staging-$tag-${System.currentTimeMillis()}")
        dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    /** 原子换上：旧目录先改名进 .trash，再把新目录改名到位，最后删 trash。 */
    private fun swapIn(staging: File, target: File) {
        val trash = File(root, ".trash-${target.name}-${System.currentTimeMillis()}")
        if (target.exists() && !target.renameTo(trash)) {
            // 极少数文件系统不允许改名，退化成"删了再放"。
            target.deleteRecursively()
        }
        if (!staging.renameTo(target)) {
            // 改名失败（跨设备），只能拷。
            staging.copyRecursively(target, overwrite = true)
            staging.deleteRecursively()
        }
        runCatching { trash.deleteRecursively() }
    }

    /** 解包后最起码要有的东西：没有 /bin/sh 的 rootfs 是坏的。 */
    private fun sanity(dir: File): String? = when {
        !File(dir, "bin/sh").exists() && !File(dir, "usr/bin/sh").exists() -> "没有 /bin/sh"
        !File(dir, "etc").isDirectory -> "没有 /etc"
        dir.walkTopDown().take(64).count() < 8 -> "文件太少，解包不完整"
        else -> null
    }

    private fun requireSpace(need: Long) {
        val free = root.usableSpace
        if (free in 1 until need) {
            throw IllegalStateException(
                "空间不够：还需要约 ${need / 1024 / 1024} MB，现有 ${free / 1024 / 1024} MB"
            )
        }
    }

    /** 解包之后的收尾：DNS、apk 镜像、hostname、必要的目录。 */
    private fun prepare(dir: File) {
        ensureDirs(dir)
        writeDns(dir)
        writeMirrors(dir)
        writeGuestScripts(dir)
        writeProfile(dir)
        runCatching { File(dir, "etc/hostname").writeText("youguest\n") }
        runCatching { File(dir, "etc/hosts").writeText("127.0.0.1 localhost youguest\n::1 localhost\n") }
    }

    private fun ensureDirs(dir: File) {
        listOf(
            "dev", "proc", "sys", "tmp", "run", "var/log", "var/cache/apk", "etc/apk",
            "root", "home", "mnt/share", "usr/local/bin", "tmp/.X11-unix", "tmp/.xdg"
        ).forEach { File(dir, it).mkdirs() }
        runCatching { File(dir, "dev/shm").mkdirs() }
        // X 服务器的套接字目录必须是 1777，否则非 root 起的客户端连不上。
        runCatching { Os.chmod(File(dir, "tmp").absolutePath, 511) }        // 0777
        runCatching { Os.chmod(File(dir, "tmp/.X11-unix").absolutePath, 1023) } // 1777
        runCatching { Os.chmod(File(dir, "tmp/.xdg").absolutePath, 493) }    // 0755
    }

    private fun writeDns(dir: File) {
        runCatching { File(dir, "etc/resolv.conf").writeText(hostDns()) }
    }

    /**
     * 国内网络下 Alpine 官方源慢得没法用。写三个镜像，第一个不通时 yg-desktop 会依次换。
     * apk 自己会校验签名，换镜像不影响完整性。
     */
    private fun writeMirrors(dir: File) {
        runCatching {
            val repos = File(dir, "etc/apk/repositories")
            val current = if (repos.isFile) repos.readText() else ""
            // 已经是镜像站的不动，只把官方源换掉。
            val swapped = current
                .replace("https://dl-cdn.alpinelinux.org", "https://mirrors.tuna.tsinghua.edu.cn/alpine")
                .replace("http://dl-cdn.alpinelinux.org", "https://mirrors.tuna.tsinghua.edu.cn/alpine")
                .trim()
            val text = swapped.ifBlank {
                "https://mirrors.tuna.tsinghua.edu.cn/alpine/v3.20/main\n" +
                    "https://mirrors.tuna.tsinghua.edu.cn/alpine/v3.20/community\n"
            }
            repos.parentFile?.mkdirs()
            repos.writeText(text + "\n")
        }
    }

    private fun writeProfile(dir: File) {
        runCatching {
            val profile = File(dir, "etc/profile.d/youguest.sh")
            profile.parentFile?.mkdirs()
            profile.writeText(
                """
                export PS1='\[\e[36m\]youguest\[\e[0m\]:\[\e[33m\]\w\[\e[0m\]# '
                export EDITOR=vi
                export LANG=C.UTF-8
                export PATH=/usr/local/bin:${'$'}PATH
                [ -f /etc/youguest.env ] && . /etc/youguest.env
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
        _entries.value.forEach { entry ->
            runCatching { File(entry.dir, "etc/youguest.env").writeText(GuestScripts.bridgeEnv(url, token)) }
        }
    }

    private fun writeBridgeEnvFor(dir: File) {
        runCatching {
            val env = File(dir, "etc/youguest.env")
            if (!env.isFile || env.readText().isBlank()) {
                env.parentFile?.mkdirs()
                env.writeText(GuestScripts.bridgeEnv("http://127.0.0.1:7801", ""))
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
        val fallback = listOf("223.5.5.5", "119.29.29.29", "1.1.1.1")
        val servers = mutableListOf<String>()
        try {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            cm?.activeNetwork?.let { net ->
                cm.getLinkProperties(net)?.dnsServers?.forEach { addr ->
                    addr.hostAddress?.let { servers += it }
                }
            }
        } catch (_: Throwable) {
            // 没有网络或没授权读网络属性时退回公共 DNS。
        }
        val list = if (servers.isEmpty()) fallback else servers.distinct()
        return list.joinToString("\n") { "nameserver $it" } + "\n"
    }

    private fun digest(text: String): String = runCatching {
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(text.hashCode().toString())

    fun installedAtText(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(millis))
}
