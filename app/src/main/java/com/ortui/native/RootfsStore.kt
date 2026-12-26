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
        val bytes: Long,
        /** 客机指令集：aarch64 原生，x86_64 / i386 需要指令转换。 */
        val arch: String = "aarch64"
    )

    /** 体检结果：issues 为空才算健康。 */
    data class Health(
        val ok: Boolean,
        val issues: List<String>,
        val detail: String,
        /** 现场量出来的占用（不是安装时那一份，装完东西之后会变）。 */
        val bytes: Long = 0L
    )

    /**
     * 可以直接在应用里装的系统。下载地址都实测过（2026-12）：
     * - Alpine 走内置包，不联网也能装；
     * - Ubuntu 24.04 base arm64 在阿里云的 ubuntu-cdimage 镜像上，29.9 MB；
     * - Arch Linux ARM aarch64 在中科大 archlinuxarm 镜像上，gz 直链；
     * - deepin、openKylin 没有单独的 arm64 rootfs 包，只能走 OCI 镜像（见 [oci] 字段）。
     * 地址放在这里而不是写死在脚本里，是为了将来换发行版只改一处。
     */
    data class Distro(
        val id: String,
        val name: String,
        val subtitle: String,
        val url: String?,
        val approxMb: Int,
        val pkg: String,
        /** `repo:tag`，非空表示走 Docker Registry 拉镜像（TarExtractor 按 OCI 白化语义解包）。 */
        val oci: String? = null,
        /** 分组用：国外 / 国产 / 需指令转换。 */
        val region: String = "global",
        /** 客机指令集；不是 aarch64 的装完会自动配指令转换引擎。 */
        val arch: String = "aarch64",
        /**
         * 同一份包的其他镜像。装的时候先并行测速，挑最快的那个开 6 条 Range 连接拉，
         * 这是国内下 rootfs 慢的主要解法：单流被丢包按着打，多流才吃得满带宽。
         */
        val mirrors: List<String> = emptyList()
    )

    companion object {
        const val DISTRO_ALPINE = "alpine"
        val DISTROS = listOf(
            Distro(
                DISTRO_ALPINE, "Ubuntu 24.04 amd64 桌面版",
                "glibc · x86_64 · 内置 88 MB · Xvfb + x11vnc + IceWM 已装好，离线直接开机（经 Box64 转换，慢一截）",
                null, 88, "apt", arch = "x86_64"
            ),
            Distro(
                "ubuntu", "Ubuntu 24.04 LTS", "noble · glibc · 下载 30 MB · 装桌面约 400 MB",
                "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/" +
                    "ubuntu-base-24.04.5-base-arm64.tar.gz",
                30, "apt",
                mirrors = listOf(
                    "https://mirrors.huaweicloud.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                    "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                    "https://mirrors.ustc.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                    "https://mirror.nju.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                    "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"
                )
            ),
            Distro(
                "arch", "Arch Linux ARM", "滚动版 · glibc · 下载约 830 MB · 装桌面约 1 GB",
                "https://mirrors.aliyun.com/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz",
                830, "pacman",
                mirrors = listOf(
                    "https://mirror.sjtu.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz",
                    "https://mirrors.ustc.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz",
                    "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz",
                    "https://mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz"
                )
            ),
            Distro(
                "debian12", "Debian 12（bookworm）", "glibc · 镜像 47 MB · 最稳的通用底子，apt 生态全",
                null, 47, "apt", oci = "library/debian:12"
            ),
            Distro(
                "debian13", "Debian 13（trixie）", "glibc · 镜像 50 MB · 内核 6.12 时代的用户空间",
                null, 50, "apt", oci = "library/debian:13"
            ),
            Distro(
                "kali", "Kali Linux（rolling）", "glibc · 镜像 60 MB · 渗透测试工具链，装完 yg 里能直接 apt 装工具",
                null, 60, "apt", oci = "kalilinux/kali-rolling:latest"
            ),
            // —— rpm 系：Fedora / openSUSE / Rocky，走各自官方 arm64 镜像 ——
            // 这三个的包名跟 Debian 系不同（xorg-x11-server-Xvfb / xvfb），
            // 客机脚本里按 pkg_kind 分 dnf 与 zypper 两条路装，缺什么 yg-desktop status 会直接说。
            Distro(
                "fedora", "Fedora 42", "dnf · 镜像 70 MB · 最新的 glibc 与内核用户空间",
                null, 70, "dnf", oci = "library/fedora:42"
            ),
            Distro(
                "opensuse", "openSUSE Tumbleweed", "zypper · 镜像 80 MB · 滚动版，YaST 生态",
                null, 80, "zypper", oci = "opensuse/tumbleweed:latest"
            ),
            Distro(
                "rocky9", "Rocky Linux 9", "dnf · 镜像 65 MB · RHEL 9 兼容，企业软件首选",
                null, 65, "dnf", oci = "rockylinux/rockylinux:9"
            ),
            // —— 国产发行版 ——
            // 这几个只发整机镜像、不发 rootfs 包，所以走 Docker Hub 的 arm64 镜像（官方维护的）。
            Distro(
                "deepin", "Deepin 25（深度）", "crimson · apt · 镜像 91 MB · DDE 桌面，完整中文环境",
                null, 91, "apt", oci = "linuxdeepin/deepin:arm64", region = "cn"
            ),
            Distro(
                "openkylin", "openKylin 3.0（开放麒麟）", "huanghe · apt · 镜像 34 MB · UKUI 桌面",
                null, 34, "apt", oci = "openkylin/openkylin:3.0", region = "cn"
            ),
            Distro(
                "openkylin2", "openKylin 2.0（开放麒麟）", "nile · apt · 镜像 46 MB · UKUI 桌面（稳）",
                null, 46, "apt", oci = "openkylin/openkylin:2.0", region = "cn"
            ),
            // —— 需要指令转换（x86_64 → arm64）——
            // 这套的用处有两个：一是给"必须跑 amd64 软件"的场景，二是验证转换链路本身。
            // 麒麟 / UOS 的公开镜像基本只有 amd64，导入后走的就是同一条路。
            Distro(
                "ubuntu-amd64", "Ubuntu 24.04 amd64（需转换）",
                "noble · x86_64 · 下载 30 MB · 经 qemu-user 逐条翻译，慢 4–8 倍",
                "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/" +
                    "ubuntu-base-24.04.5-base-amd64.tar.gz",
                30, "apt", region = "emu", arch = "x86_64",
                mirrors = listOf(
                    "https://mirrors.huaweicloud.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
                    "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
                    "https://mirrors.ustc.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz"
                )
            )
        )

        /**
         * 只有自家 rootfs 才能跑的发行版：银河麒麟（Kylin V10）与统信 UOS 的商业源要授权，
         * 公开网络上没有可匿名拉的 arm64 镜像（`kylinlinux/kylin`、`uniontech/uos` 均 UNAUTHORIZED），
         * 所以这里只声明"导入后会按 apt 认它"，不提供一键装——UI 上如实写清楚。
         */
        val IMPORT_ONLY = listOf(
            "银河麒麟 Kylin V10" to "商业源需授权。用系统自带的 arm64 rootfs 打包成 tar.gz 导入即可，本应用按 apt 接管。",
            "统信 UOS" to "同上，无公开 arm64 rootfs。导入后会自动识别 UOS 的 apt 源，不覆盖授权源。"
        )
    }

    /** 指令转换引擎的入口（OrtApp 注入，避免这里再造一个它的实例）。 */
    var engines: EngineStore? = null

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
                    bytes = o.optLong("bytes"),
                    arch = o.optString("arch").ifBlank { GuestArch.of(File(o.optString("dir"))) }
                )
            }
        }.getOrDefault(emptyList())
        _entries.value = list.filter { File(it.dir).isDirectory }
        // 顺手把上次崩在半路的半成品扫掉（超过 1 小时的 staging/trash）。
        runCatching { sweepStaging() }
        // 占用在后台重算（装过软件之后会变；walk 整棵树不能在 UI 线程上做）。
        Thread({ runCatching { recountSizes() } }, "yg-size").apply { isDaemon = true }.start()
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
        _busy.value = "解包桌面系统"
        try {
            // 这套内置镜像自带 129 个包（X 图形栈 + 字体 + mesa），解开约 300 MB。
            requireSpace(need = 700L * 1024 * 1024)
            onStep("准备临时目录…")
            val staging = freshStaging("alpine")
            try {
                context.assets.open("native/alpine-minirootfs.tgz").use { input ->
                    TarExtractor.extractGz(input, staging) { count ->
                        if (count > 0 && count % 200 == 0) onStep("已解出 $count 个文件")
                    }
                }
                normalizePermissions(staging)
                val problem = sanity(staging)
                if (problem != null) throw IllegalStateException("解包结果不完整：$problem")
                onStep("写入 DNS、apk 镜像、yg 工具")
                prepare(staging)
                swapIn(staging, File(root, "alpine"))
            } catch (t: Throwable) {
                runCatching { staging.deleteRecursively() }
                throw t
            }
            register("alpine", "Ubuntu 24.04 amd64 桌面版", File(root, "alpine"), "Ubuntu 24.04 · x86_64 · glibc")
        } finally {
            _busy.value = null
        }
        reload()
    }

    /**
     * 在线装一套系统：下载 → 解包 → 收尾 → 原子换上。
     *
     * 下载失败、解包失败都不会动已经装好的那套（走的还是 staging + swapIn），这一点
     * 跟 proot-distro 的语义一致：装坏了最多是白下一个包，不会连累旧环境。
     */
    suspend fun installDistro(
        distro: Distro,
        onStep: (String) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        if (distro.url == null && distro.oci == null) {
            installBuiltin(onStep)
            return@withContext
        }
        val id = distro.id
        _busy.value = "下载 ${distro.name}"
        try {
            requireSpace(need = (distro.approxMb.toLong() * 3 + 300) * 1024 * 1024)
            _busy.value = "解包 ${distro.name}"
            val staging = freshStaging(id)
            try {
                if (distro.oci != null) {
                    installOciInto(staging, distro, onStep)
                } else {
                    val cache = File(context.cacheDir, "rootfs-$id.tar.gz")
                    var reuse = cache.isFile && cache.length() > 1024 * 1024
                    if (reuse) {
                        // 上次下坏了的包必须丢掉，否则解包每次都报同一个 ZLIB 错，用户怎么点都好不了。
                        val bad = Net.verifyGzip(cache)
                        if (bad != null) {
                            onStep("上次的包是坏的（$bad），重新下")
                            runCatching { cache.delete() }
                            reuse = false
                        }
                    }
                    if (!reuse) download(distro, cache, onStep) else {
                        onStep("用上次下好的包（${cache.length() / 1024 / 1024} MB，已校验）")
                    }
                    onStep("解包…")
                    cache.inputStream().use { input ->
                        TarExtractor.extractGz(input, staging) { count ->
                            if (count > 0 && count % 200 == 0) onStep("已解出 $count 个文件")
                        }
                    }
                    runCatching { cache.delete() }
                    normalizePermissions(staging)
                }
                val problem = sanity(staging)
                if (problem != null) throw IllegalStateException("解包结果不完整：$problem")
                onStep("写入软件源、DNS、yg 工具")
                prepare(staging)
                swapIn(staging, File(root, id))
            } catch (t: Throwable) {
                runCatching { staging.deleteRecursively() }
                throw t
            }
            register(id, distro.name, File(root, id), detectDistro(File(root, id)))
            provisionEngineIfNeeded(File(root, id), onStep)
        } finally {
            _busy.value = null
        }
        reload()
    }

    /**
     * 装完/导入后如果客机不是 arm64，顺手把指令转换引擎准备好。
     * 失败不推翻安装：系统本身是好的，只是暂时跑不了命令，界面会把这条列成"需修复"。
     */
    private suspend fun provisionEngineIfNeeded(dir: File, onStep: (String) -> Unit) {
        val arch = GuestArch.of(dir)
        if (!GuestArch.needsTranslation(arch)) return
        _busy.value = "准备 $arch 指令转换"
        runCatching {
            engines?.ensure(arch) { onStep(it) }
                ?: runCatching { onStep("没有引擎管理器，跳过转换引擎") }
        }.onFailure { onStep("转换引擎没装上：${it.message}（系统页可重试）") }
    }

    /**
     * 从 Docker Registry 拉一整套镜像解开。层是叠出来的，必须按顺序解到同一个目录，
     * 白化条目由 [TarExtractor] 按 OCI 语义处理。进度按"已下载字节 / 总字节"报。
     */
    private fun installOciInto(staging: File, distro: Distro, onStep: (String) -> Unit) {
        val spec = distro.oci ?: throw IllegalStateException("没有镜像地址")
        val repo = spec.substringBefore(':')
        val tag = spec.substringAfter(':', "latest")
        onStep("解析镜像 $repo:$tag …")
        val plan = OciImage.resolve(repo, tag)
        onStep(
            "镜像就绪：${plan.layers.size} 层 · 共 ${plan.totalBytes / 1024 / 1024} MB"
        )
        OciImage.extract(
            plan = plan,
            target = staging,
            onStep = onStep,
            onProgress = { _, _ -> },
            cacheDir = File(context.cacheDir, "oci")
        )
    }

    /** 带进度的下载；每 4 MB 报一次，顺便体面地失败（HTTP 码、超时都说清楚）。 */
    /**
     * 下 rootfs 包：先测速挑镜像，再开 6 条 Range 连接并行拉。
     *
     * 进度按"已下载 / 总长 + 瞬时速度"报，用户能看出是在跑还是卡住；失败会把真实报错
     * 抛出去（HTTP 码 / 断流），不糊一句"网络错误"。
     */
    private fun download(distro: Distro, target: File, onStep: (String) -> Unit) {
        val urls = (listOfNotNull(distro.url) + distro.mirrors).distinct()
        val start = Net.pickFastest(urls, onStep)
        val ordered = listOf(start) + urls.filter { it != start }
        var last: Throwable? = null
        val failures = mutableListOf<String>()
        for ((index, url) in ordered.withIndex()) {
            try {
                val host = url.substringAfter("://").substringBefore('/')
                onStep("从 $host 下载（6 线程）")
                val bytes = Net.download(
                    url = url,
                    target = target,
                    connections = 6,
                    onStage = { onStep("$host：$it") }
                ) { got, total, speed ->
                    onStep(
                        when {
                            speed <= 0.0 && got > 0 -> "已下载 ${mb(got)} / ${mb(total)} · 服务器暂时没数据，在等"
                            total > 0 -> "已下载 ${mb(got)} / ${mb(total)} · ${Net.fmtSpeed(speed)}"
                            else -> "已下载 ${mb(got)} · ${Net.fmtSpeed(speed)}"
                        }
                    )
                }
                if (bytes < 1024 * 1024) {
                    throw IllegalStateException("只下到 $bytes 字节，镜像返回的不是 rootfs")
                }
                // 下完先整包解一遍验 CRC：坏包在这里换镜像，不要留给解包去报 ZLIB 错。
                onStep("校验完整性（整包解一遍，大包要等一会儿）…")
                val bad = Net.verifyGzip(target)
                if (bad != null) {
                    throw IllegalStateException("包是坏的：$bad")
                }
                onStep("下载完成：${mb(bytes)}（$host）")
                return
            } catch (t: Throwable) {
                last = t
                val host = url.substringAfter("://").substringBefore('/')
                failures += "$host: ${t.message ?: t.javaClass.simpleName}"
                runCatching { target.delete() }
                if (index < ordered.lastIndex) onStep("$host 不行（${t.message}），换下一个")
            }
        }
        throw IllegalStateException(
            "下载失败：${last?.message ?: "所有镜像都连不上"}。" +
                if (failures.size > 1) "（${failures.joinToString("；").take(240)}）" else ""
        )
    }

    private fun mb(bytes: Long): String =
        if (bytes >= 1024L * 1024 * 1024) String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        else String.format("%.0f MB", bytes / 1024.0 / 1024)

    /** 导入外部 rootfs（tar.gz / tgz），比如 Debian、Ubuntu 的 minirootfs。 */    suspend fun importArchive(uri: Uri, displayName: String, onStep: (String) -> Unit = {}) =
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
                    normalizePermissions(staging)
                    val problem = sanity(staging)
                    if (problem != null) throw IllegalStateException("这不是一套能跑的 rootfs：$problem")
                    prepare(staging)
                    swapIn(staging, File(root, id))
                } catch (t: Throwable) {
                    runCatching { staging.deleteRecursively() }
                    throw t
                }
                register(id, clean, File(root, id), detectDistro(File(root, id)))
                provisionEngineIfNeeded(File(root, id), onStep)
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

    /** 占用缓存：id → (采样时刻, 字节)。1 GB 的 rootfs 走一遍 walk 要几百毫秒，别每帧量。 */
    private val sizeCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()

    fun recountSizes() {
        _entries.value.forEach { e -> runCatching { measureSize(e, maxAgeMs = 60_000L) } }
    }

    fun measureSize(entry: Entry, maxAgeMs: Long = 10 * 60_000L): Long {
        val now = System.currentTimeMillis()
        sizeCache[entry.id]?.let { (at, bytes) ->
            if (now - at < maxAgeMs && bytes > 0) return bytes
        }
        val live = sizeOf(File(entry.dir))
        if (live > 0) {
            sizeCache[entry.id] = now to live
            // 顺手把索引里的数字也刷新一次，下次冷启动不用再量。
            if (live != entry.bytes) {
                val list = _entries.value.map { if (it.id == entry.id) it.copy(bytes = live) else it }
                _entries.value = list
                runCatching { persist(list) }
            }
        }
        return if (live > 0) live else entry.bytes
    }

    /**
     * 量这套系统占多少空间。
     *
     * 跳过 `tmp / proc / sys / dev / run`：这些是 PRoot 里的临时挂载点，装桌面、解包、
     * 下软件包的中间文件都堆在 /tmp，算进来会让"占用"凭空多出几百 MB，跟用户在文件管理器
     * 里看到的完全对不上。
     */
    fun sizeOf(dir: File): Long = runCatching {
        val skip = setOf("tmp", "proc", "sys", "dev", "run")
        dir.walkTopDown()
            .onEnter { it == dir || it.name !in skip }
            .filter { it.isFile }
            .sumOf { it.length() }
    }.getOrDefault(0L)

    /** 体检：关键文件在不在，脚本还能不能跑。 */
    fun healthOf(entry: Entry): Health = runCatching {
        val dir = File(entry.dir)
        val issues = mutableListOf<String>()
        if (!dir.isDirectory) issues += "目录不见了"
        listOf("bin/sh", "etc/os-release", "usr/local/bin/yg", "usr/local/bin/yg-desktop", "usr/local/bin/yg-box", "usr/local/bin/yg-wine").forEach { p ->
            if (!File(dir, p).exists()) issues += "缺 $p"
        }
        if (!File(dir, "etc/resolv.conf").isFile) issues += "缺 DNS 配置"
        // 客机不是 arm64 就必须有指令转换引擎，否则每一条命令都 exec 不了。
        val arch = GuestArch.of(dir)
        if (GuestArch.needsTranslation(arch)) {
            val name = EngineStore.binaryName(arch)
            val engine = name?.let { File(context.filesDir, "engines/$it") }
            if (engine == null || !engine.isFile || engine.length() < 1024 * 1024) {
                issues += "缺 $arch 指令转换引擎（系统页点「准备转换引擎」）"
            }
        }
        // 软件源按发行版查，别拿 apk 去要求 Ubuntu。
        val hasSource = when (pkgKindOf(dir)) {
            "apk" -> File(dir, "etc/apk/repositories").isFile
            "apt" -> File(dir, "etc/apt/sources.list").isFile ||
                File(dir, "etc/apt/sources.list.d").listFiles()?.isNotEmpty() == true
            "pacman" -> File(dir, "etc/pacman.d/mirrorlist").isFile
            "rpm" -> File(dir, "etc/yum.repos.d").listFiles()?.isNotEmpty() == true
            else -> true
        }
        if (!hasSource) issues += "缺软件源"
        val frees = dir.usableSpace
        if (dir.isDirectory && frees < 200L * 1024 * 1024) issues += "剩余空间不足 200 MB"
        Health(
            issues.isEmpty(), issues, "PRoot · ${entry.distro.ifBlank { "未知" }}",
            bytes = sizeCache[entry.id]?.second ?: 0L
        )
    }.getOrElse { Health(false, listOf(it.message ?: "读不了这个目录"), "—") }

    /** 修一遍能修的：脚本、DNS、镜像源、目录权限。不动用户的软件与文件。 */
    fun repair(entry: Entry): List<String> {
        val dir = File(entry.dir)
        val done = mutableListOf<String>()
        runCatching {
            if (!dir.isDirectory) return listOf("目录不存在，修不了")
            normalizePermissions(dir)
            val shell = verifyShell(dir)
            if (shell != null) return listOf("这套 rootfs 的 shell 是坏的：$shell（建议删掉重装）")
            done += "权限与 shell"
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
        val arch = GuestArch.of(dir)
        val entry = Entry(
            id = id,
            name = name,
            dir = dir.absolutePath,
            distro = if (arch == GuestArch.AARCH64) distro else "$distro · ${GuestArch.label(arch)}",
            installedAt = System.currentTimeMillis(),
            bytes = sizeOf(dir),
            arch = arch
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
                    .put("arch", e.arch)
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

    /**
     * 解包后最起码要有的东西：没有 /bin/sh 的 rootfs 是坏的。
     *
     * 注意必须用 lstat 判定：Alpine 的 /bin/sh 是指向 /bin/busybox 的绝对符号链接，
     * 在宿主上解析会跑到 Android 自己的 /bin 去，`exists()` 永远 false —— 这正是上一版
     * "装不上：解包结果不完整：没有 /bin/sh" 的真正原因（包其实是好的）。
     */
    private fun sanity(dir: File): String? = when {
        !existsEntry(dir, "bin/sh") && !existsEntry(dir, "usr/bin/sh") -> "没有 /bin/sh"
        !File(dir, "etc").isDirectory -> "没有 /etc"
        dir.walkTopDown().take(64).count() < 8 -> "文件太少，解包不完整"
        // 关键一步：符号链接存在 ≠ 能跑。Alpine 的 /bin/sh → /bin/busybox，如果 busybox
        // 没解出来、或者没有执行位，proot 会"启动成功但一个字都不输出"。
        else -> verifyShell(dir)
    }

    /** 这套 rootfs 的 shell 到底能不能跑（实现在 [RootfsCheck]，这里只是给实例用）。 */
    fun verifyShell(dir: File): String? = RootfsCheck.shellIssue(dir)

    /** 便宜版判断：给容器/底座用，不去做完整校验。 */
    fun hasRunnableShell(dir: File, allowRepair: Boolean = true): Boolean {
        if (!dir.isDirectory) return false
        if (verifyShell(dir) == null) return true
        if (!allowRepair) return false
        normalizePermissions(dir)
        return verifyShell(dir) == null
    }

    /**
     * 把 bin/sbin/usr/bin/usr/sbin 里的文件权限摆正。
     *
     * 为什么要专门干这件事：tar 里的 mode 我们已经照搬了，但 Android 的应用目录在某些
     * 文件系统/存储层上会丢位；一旦 busybox 丢了 0755，整套系统就是"装上了、按什么都没反应"。
     * 这一步是幂等的，装完、修的时候都跑一次，代价只是几百次 chmod。
     */
    fun normalizePermissions(dir: File) {
        // 先过一遍 ELF 兜底（只补丢了执行位的），再按目录摆正权限。
        runCatching { TarExtractor.fixExecBits(dir) }
        val execDirs = listOf("bin", "sbin", "usr/bin", "usr/sbin", "usr/local/bin", "usr/local/sbin")
        runCatching {
            File(dir, "tmp").mkdirs()
            runCatching { Os.chmod(File(dir, "tmp").absolutePath, 0x1FF) }
            runCatching { Os.chmod(File(dir, "root").absolutePath, 0x1C0) }
            execDirs.forEach { rel ->
                val d = File(dir, rel)
                if (!d.isDirectory) return@forEach
                runCatching { Os.chmod(d.absolutePath, 0x1ED) }
                d.listFiles()?.forEach { f ->
                    if (f.isFile && f.length() > 0) runCatching { Os.chmod(f.absolutePath, 0x1ED) }
                }
            }
            // /etc、/var、/opt 至少要让 root 能写，否则 apt/apk 的第一次写入就失败。
            listOf("etc", "var", "opt", "usr", "home", "mnt").forEach { rel ->
                val d = File(dir, rel)
                if (d.isDirectory) runCatching { Os.chmod(d.absolutePath, 0x1ED) }
            }
        }
    }

    /** 连符号链接本身算存在（lstat），不管它指向的目标在宿主上解不解析得到。 */
    private fun existsEntry(dir: File, path: String): Boolean {
        val f = File(dir, path)
        if (f.exists()) return true
        return runCatching { Os.lstat(f.absolutePath); true }.getOrDefault(false)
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
        writeAptTweaks(dir)
        writeGuestScripts(dir)
        writeProfile(dir)
        runCatching { File(dir, "etc/hostname").writeText("youguest\n") }
        runCatching { File(dir, "etc/hosts").writeText("127.0.0.1 localhost youguest\n::1 localhost\n") }
    }

    /**
     * apt 在 PRoot 里有两个必踩的坎：apt 会切到 `_apt` 用户做下载（rootfs 里根本没有这个
     * 用户），dpkg 又要一个已存在的 status 文件。两行配置 + 一个空文件，能把
     * "Could not resolve / Sandbox user" 这类报错挡在门外。
     */
    private fun writeAptTweaks(dir: File) {
        if (pkgKindOf(dir) != "apt") return
        runCatching {
            val conf = File(dir, "etc/apt/apt.conf.d/99youguest")
            conf.parentFile?.mkdirs()
            conf.writeText(
                """
                APT::Sandbox::User "root";
                Acquire::Retries "2";
                Acquire::http::Timeout "20";
                Acquire::https::Timeout "20";
                """.trimIndent() + "\n"
            )
            val status = File(dir, "var/lib/dpkg/status")
            if (!status.isFile) {
                status.parentFile?.mkdirs()
                status.writeText("")
            }
            File(dir, "var/lib/dpkg/updates").mkdirs()
        }
    }

    private fun ensureDirs(dir: File) {
        listOf(
            "dev", "proc", "sys", "tmp", "run", "var/log", "var/cache/apk", "etc/apk",
            "root", "home", "mnt/share", "usr/local/bin", "tmp/.X11-unix", "tmp/.xdg",
            // apt / dpkg 在没有 root 的 PRoot 里也需要自己的状态目录，否则 install 直接报错。
            "var/lib/apt/lists/partial", "var/cache/apt/archives/partial", "var/lib/dpkg",
            // pacman 同理。
            "var/lib/pacman", "var/cache/pacman/pkg", "etc/pacman.d", "var/lib/dbus"
        ).forEach { File(dir, it).mkdirs() }
        runCatching { File(dir, "dev/shm").mkdirs() }
        // 内置 busybox 的绑定目标：PRoot 把 APK 里的 libygsh.so 绑到 /ygsh/busybox。
        // 名字必须以 busybox 结尾——busybox 只在 argv[0] 认得出自己是 busybox 时才接受
        // `busybox <applet>` 这种调用，叫别的名字会直接 "applet not found"。
        runCatching {
            File(dir, "ygsh").mkdirs()
            val placeholder = File(dir, "ygsh/busybox")
            if (!placeholder.exists()) placeholder.writeText("")
        }
        // X 服务器的套接字目录必须是 1777，否则非 root 起的客户端连不上。
        runCatching { Os.chmod(File(dir, "tmp").absolutePath, 511) }        // 0777
        runCatching { Os.chmod(File(dir, "tmp/.X11-unix").absolutePath, 1023) } // 1777
        runCatching { Os.chmod(File(dir, "tmp/.xdg").absolutePath, 493) }    // 0755
    }

    /**
     * 写 DNS，并在客机里留一份 `/etc/yg-dns`。
     *
     * OCI 镜像里的 /etc/resolv.conf 是给 Docker 运行时注入的占位：ubuntu / fedora / rocky /
     * opensuse 的官方镜像里它是**空文件**，kali 是 169.254.169.254，deepin 系的镜像里是 WSL 的
     * 10.255.255.254。不解包后重写，客机里所有 apt/dnf/zypper 都是 "Temporary failure
     * resolving"，表现就是"一直下载中"。留副本是为了客机内脚本能自愈。
     */
    private fun writeDns(dir: File) {
        val text = hostDns()
        runCatching { File(dir, "etc/resolv.conf").writeText(text) }
        runCatching { File(dir, "etc/yg-dns").writeText(text) }
    }

    /** 启动客机前重写一次 DNS：装过软件、升过级之后 resolv.conf 常被 dhcp/resolvconf 清掉。 */
    fun refreshDns(id: String): Boolean = runCatching {
        val dir = dirOf(id)
        if (dir.isDirectory) {
            writeDns(dir)
            true
        } else false
    }.getOrDefault(false)

    /**
     * 软件源按发行版写，不硬塞 apk。
     *
     * Ubuntu 24.04 的 arm64 在 ports 上（archive.ubuntu.com 没有 arm64），而且是 deb822
     * 格式的 ubuntu.sources；Debian 用老的 sources.list；Arch 只认 pacman.d/mirrorlist。
     * 写错这几行，装桌面一定卡在 apt-get update / pacman -Sy 上。
     */
    private fun writeMirrors(dir: File) {
        when (pkgKindOf(dir)) {
            "apk" -> writeApkMirrors(dir)
            "apt" -> writeAptSources(dir)
            "pacman" -> writePacmanMirror(dir)
            // openEuler / 麒麟服务器版这类 rpm 系：只保证目录在，源是用户自己的。
            "rpm" -> File(dir, "etc/yum.repos.d").mkdirs()
            else -> writeApkMirrors(dir)
        }
    }

    private fun writeApkMirrors(dir: File) {
        runCatching {
            val repos = File(dir, "etc/apk/repositories")
            val current = if (repos.isFile) repos.readText() else ""
            // 已经是镜像站的不动，只把官方源换掉。
            val swapped = current
                .replace("https://dl-cdn.alpinelinux.org", "https://mirrors.aliyun.com/alpine")
                .replace("http://dl-cdn.alpinelinux.org", "https://mirrors.aliyun.com/alpine")
                .trim()
            val text = swapped.ifBlank {
                "https://mirrors.aliyun.com/alpine/v3.20/main\n" +
                    "https://mirrors.aliyun.com/alpine/v3.20/community\n"
            }
            repos.parentFile?.mkdirs()
            repos.writeText(text + "\n")
        }
    }

    /**
     * 软件源按发行版写，**不能一把梭**。这里是全局唯一会改 sources 的地方，规则是：
     *
     * - 只给"我们清楚它在哪"的系统写源：Ubuntu（ports，deb822）、Debian（sources.list）；
     * - 国产系统里，deepin 20.x（apricot）和 openKylin（nile / yangtze）阿里云有镜像，换过去更快；
     *   deepin 25（crimson）、openKylin 3.0（huanghe）等镜像站还没同步，保留镜像自带的官方源；
     * - 银河麒麟、UOS 的商业源要授权，**一律不动**，只保证文件存在（见 [keepOrStubSources]）。
     *
     * 之前这里对任何 apt 系统都写 ubuntu-ports，导入一套麒麟之后一 `update` 就 404，属于把
     * 别人的系统改坏了——这条规则就是为了钉住这个错。
     */
    private fun writeAptSources(dir: File) {
        runCatching {
            val os = osRelease(dir)
            val id = os["ID"]?.lowercase().orEmpty()
            val code = os["VERSION_CODENAME"].orEmpty()
                .ifBlank { os["SUITE"].orEmpty() }
                .ifBlank { os["VERSION_ID"].orEmpty() }
            when (id) {
                "debian" -> writeDebianSources(dir, code.ifBlank { "bookworm" })
                "deepin" -> if (code == "apricot") {
                    writeDebianLikeSource(
                        dir,
                        listOf(
                            "deb http://mirrors.aliyun.com/deepin apricot main contrib non-free",
                            "deb http://mirrors.aliyun.com/deepin apricot-updates main contrib non-free"
                        )
                    )
                } else {
                    keepOrStubSources(dir, "deepin ${code.ifBlank { "未知版本" }}")
                }
                "openkylin" -> if (code == "nile" || code == "yangtze") {
                    writeDebianLikeSource(
                        dir,
                        listOf(
                            "deb http://mirrors.aliyun.com/openkylin $code main cross pty",
                            "deb http://mirrors.aliyun.com/openkylin $code-updates main cross pty"
                        )
                    )
                } else {
                    keepOrStubSources(dir, "openKylin ${code.ifBlank { "未知版本" }}")
                }
                "kylin", "uos", "uniontech", "openeuler", "anolis", "rocky" ->
                    keepOrStubSources(dir, id)
                else -> writeUbuntuSources(dir, code.ifBlank { "noble" })
            }
        }
    }

    /**
     * Ubuntu 用 http，不用 https。
     *
     * ubuntu-base 和 docker 的 ubuntu 镜像里都没有 ca-certificates，https 源第一次
     * `apt update` 就是 "Certificate verification failed"，四个镜像全判不通。apt 对 http
     * 一样校验 GPG 签名，包不会因此变形；ca-certificates 是换源成功后装的第一批包。
     */
    private fun writeUbuntuSources(dir: File, code: String) {
        writeDebianLikeSource(
            dir,
            listOf(
                "deb http://mirrors.aliyun.com/ubuntu-ports/ $code main universe restricted multiverse",
                "deb http://mirrors.aliyun.com/ubuntu-ports/ $code-updates main universe restricted multiverse",
                "deb http://mirrors.aliyun.com/ubuntu-ports/ $code-security main universe restricted multiverse"
            )
        )
    }

    /**
     * Debian 的 security 是独立域名（`debian-security`），拼在 `debian/` 下面一定 404。
     * 一起走 http，理由同 [writeUbuntuSources]。
     */
    private fun writeDebianSources(dir: File, code: String) {
        writeDebianLikeSource(
            dir,
            listOf(
                "deb http://mirrors.aliyun.com/debian/ $code main contrib non-free non-free-firmware",
                "deb http://mirrors.aliyun.com/debian/ $code-updates main contrib non-free non-free-firmware",
                "deb http://mirrors.aliyun.com/debian-security/ $code-security main contrib non-free non-free-firmware"
            )
        )
    }

    /**
     * 写老式 sources.list 并把 deb822 的 *.sources 清掉。
     *
     * Debian 12+ / Ubuntu 24.04+ / Kali 的源在 `/etc/apt/sources.list.d/` 下的 `.sources` 文件里（deb822）。
     * 只写 sources.list 而留着 debian.sources，apt 会同时拉国内镜像和国外官方两套源，
     * 慢的那套把它拖到超时——真机上看到的就是"一直下载中"。这里必须先清再用。
     */
    private fun writeDebianLikeSource(dir: File, lines: List<String>) {
        runCatching {
            val d = File(dir, "etc/apt/sources.list.d")
            d.listFiles()?.forEach { f ->
                if (f.name.endsWith(".sources") || f.name.endsWith(".list")) f.delete()
            }
        }
        File(dir, "etc/apt/sources.list").apply {
            parentFile?.mkdirs()
            writeText(lines.joinToString("\n") + "\n")
        }
    }

    /**
     * 商业发行版（麒麟 / UOS）与镜像站还没同步的版本：一个字节都不改。
     * 只有确实一条源都没有时，才写一份带说明的占位，避免体检把它们判成"缺软件源"。
     */
    private fun keepOrStubSources(dir: File, label: String) {
        val listFile = File(dir, "etc/apt/sources.list")
        val dropIns = File(dir, "etc/apt/sources.list.d")
            .listFiles()?.filter { it.name.endsWith(".list") || it.name.endsWith(".sources") }
            .orEmpty()
        val hasReal = (listFile.isFile && listFile.readLines().any {
            it.trim().startsWith("deb ") || it.trim().startsWith("Types:")
        }) || dropIns.any { f -> f.readLines().any { it.trim().startsWith("deb ") || it.trim().startsWith("Types:") } }
        if (hasReal) return
        listFile.parentFile?.mkdirs()
        listFile.writeText(
            "# $label 没有公开软件源，本应用不会替你写一个。\n" +
                "# 请把授权源放到这里（deb https://... suite component），或把已配好的\n" +
                "# /etc/apt/sources.list.d/*.list 一起打进导入的 rootfs。\n"
        )
    }

    private fun writePacmanMirror(dir: File) {
        runCatching {
            File(dir, "etc/pacman.d").mkdirs()
            File(dir, "etc/pacman.d/mirrorlist").writeText(
                "Server = https://mirrors.ustc.edu.cn/archlinuxarm/\$arch/\$repo\n"
            )
            // Arch ARM 的密钥环要 pacman-key --init 才有，PRoot 里熵不够容易卡住；
            // 这里把签名策略降到 Optional，装包不至于整条卡死。装完想严格可以自己改回来。
            val conf = File(dir, "etc/pacman.conf")
            if (conf.isFile) {
                val text = conf.readText()
                if (!text.contains("SigLevel = Optional TrustAll")) {
                    conf.writeText(
                        text.replace(Regex("(?m)^SigLevel\\s*=.*$"), "SigLevel = Optional TrustAll")
                    )
                }
            }
        }
    }

    /** 一眼看出这套系统用哪个包管理器。 */
    fun pkgKindOf(dir: File): String = when {
        File(dir, "sbin/apk").exists() || File(dir, "usr/sbin/apk").exists() -> "apk"
        File(dir, "usr/bin/apt-get").exists() || File(dir, "bin/apt-get").exists() -> "apt"
        File(dir, "usr/bin/pacman").exists() -> "pacman"
        File(dir, "usr/bin/dnf").exists() || File(dir, "usr/bin/yum").exists() -> "rpm"
        else -> File(dir, "etc/apk").exists().let { if (it) "apk" else "unknown" }
    }

    private fun osRelease(dir: File): Map<String, String> = runCatching {
        val f = File(dir, "etc/os-release")
        if (!f.isFile) return@runCatching emptyMap<String, String>()
        f.readLines().filter { '=' in it }.associate {
            it.substringBefore('=').trim() to it.substringAfter('=').trim().trim('"')
        }
    }.getOrDefault(emptyMap())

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
                "yg-desktop" to GuestScripts.desktop,
                "yg-box" to GuestScripts.box,
                "yg-wine" to GuestScripts.wine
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

    /**
     * 认系统只认 /etc/os-release，不认文件名——`kylin-rootfs.tar.gz` 也可能其实是 Ubuntu。
     * 顺手把"用哪个包管理器"写进标签，导入完用户就知道哪些命令能用（apt / dnf / zypper / pacman / apk）。
     */
    private fun detectDistro(dir: File): String = runCatching {
        val map = osRelease(dir)
        if (map.isEmpty()) return@runCatching "未知 rootfs（没有 /etc/os-release）"
        val id = map["ID"].orEmpty().lowercase()
        val pretty = map["PRETTY_NAME"] ?: map["NAME"] ?: id
        val family = when {
            id == "kylin" || id.contains("kylin") -> "麒麟 · apt · 商业源需授权"
            id == "uos" || id.contains("uniontech") || id.contains("deepin-union") -> "统信 UOS · apt · 商业源需授权"
            id == "fedora" -> "Fedora · dnf"
            id.startsWith("opensuse") || id == "suse" || id == "sles" -> "openSUSE · zypper"
            id.startsWith("rocky") || id in setOf("rhel", "centos", "almalinux", "ol") -> "RHEL 系 · dnf"
            id == "debian" -> "Debian · apt"
            id == "kali" -> "Kali · apt"
            id == "ubuntu" -> "Ubuntu · apt"
            id == "arch" || id == "archarm" -> "Arch · pacman"
            id == "alpine" -> "Alpine · apk"
            else -> null
        }
        listOfNotNull(pretty, family).distinct().joinToString(" · ")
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

/**
 * rootfs 本体校验（不依赖 context，自检和容器都能用）。
 *
 * 判"shell 能不能跑"而不是"文件在不在"：Alpine 的 /bin/sh 是绝对符号链接，
 * 目标没解出来、或丢了执行位，proot 启动后会一个字都不输出——这种"装上了但全哑"的状态
 * 只看 exists() 是抓不到的。
 */
object RootfsCheck {

    fun existsEntry(dir: File, path: String): Boolean {
        val f = File(dir, path)
        if (f.exists()) return true
        return runCatching { android.system.Os.lstat(f.absolutePath); true }.getOrDefault(false)
    }

    fun shellIssue(dir: File): String? {
        if (!dir.isDirectory) return "rootfs 目录不存在"
        var cur = File(dir, "bin/sh")
        if (!existsEntry(dir, "bin/sh")) cur = File(dir, "usr/bin/sh")
        if (!existsEntry(dir, "bin/sh") && !existsEntry(dir, "usr/bin/sh")) return "没有 /bin/sh"
        repeat(8) {
            val target = runCatching { android.system.Os.readlink(cur.absolutePath) }.getOrNull()
                ?: return@repeat
            cur = if (target.startsWith("/")) File(dir, target.trimStart('/'))
            else File(cur.parentFile, target)
        }
        if (!cur.isFile || cur.length() == 0L) {
            return "shell 链接指向的文件不存在或为空（${cur.absolutePath.removePrefix(dir.absolutePath)}）"
        }
        if (!cur.canExecute() && !runCatching { cur.setExecutable(true, false) }.getOrElse { false }) {
            return "shell 本体没有执行位（${cur.name}）"
        }
        return null
    }

    /** 一句话说清 shell 是怎么通的：`/bin/sh → /usr/bin/dash`、`/bin/sh → busybox`。 */
    fun shellSummary(dir: File): String {
        val link = when {
            existsEntry(dir, "bin/sh") -> "bin/sh"
            existsEntry(dir, "usr/bin/sh") -> "usr/bin/sh"
            else -> return "没有 /bin/sh"
        }
        var cur = File(dir, link)
        val chain = mutableListOf(link)
        repeat(4) {
            val target = runCatching { android.system.Os.readlink(cur.absolutePath) }.getOrNull()
                ?: return@repeat
            chain += target.substringAfterLast('/')
            cur = if (target.startsWith("/")) File(dir, target.trimStart('/'))
            else File(cur.parentFile, target)
        }
        val mode = runCatching { android.system.Os.stat(cur.absolutePath).st_mode and 0x1FF }
            .getOrDefault(0)
        return chain.joinToString(" → ") + " · ${Integer.toOctalString(mode)}"
    }
}
