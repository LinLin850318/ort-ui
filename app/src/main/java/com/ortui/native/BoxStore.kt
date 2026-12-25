// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 应用容器：一个应用一个容器，容器之间互不影响。
 *
 * 为什么不做"一套系统跑所有应用"：装三个应用就互相顶依赖，一个卸不掉就全烂；
 * 而整套系统复制三份又要几十 GB。这里走中间那条路——
 * **系统文件共享只读，容器只拥有自己的 /opt、/usr/local、/root、/tmp**：
 *
 * ```
 * base rootfs（只读共享）       容器 <id>/
 *   /usr  /lib  /etc      ←——   opt/        应用本体（WPS、CAD 之类装在这里）
 *                               usrlocal/   prefix 安装的软件
 *                               home/       这个应用的配置（拷出来就是迁移包）
 *                               tmp/        它的 /tmp（X 套接字、锁文件各归各家）
 * ```
 *
 * 每个容器还有自己的显示号与 RFB 端口，所以可以同时开多个，互不抢屏幕：
 * Linux 容器 `:21+n` / 端口 `6000+n`，Windows 容器再往后排。
 */
class BoxStore(private val context: Context) {

    /** 容器在跑什么：Linux 应用还是 Windows 应用（后者走 Wine + Box64）。 */
    enum class Kind { LINUX, WINDOWS }

    data class Box(
        val id: String,
        val name: String,
        val kind: Kind,
        /** 用哪套系统做底座（RootfsStore 的 id）。 */
        val baseId: String,
        /** 模板 id；空表示"空容器"，自己去终端里装。 */
        val template: String = "",
        /** 启动命令（模板给的，或在容器里自己填）。 */
        val command: String = "",
        val display: Int = 21,
        val rfbPort: Int = 6000,
        val createdAt: Long = System.currentTimeMillis(),
        /** 安装进度标记：pending / installing / ready / failed。 */
        val stage: String = "pending",
        /** 建容器时带的自定义前奏（如从链接下 exe 到 /opt），在模板脚本之前跑。 */
        val extra: String = ""
    )

    /** 一个可装的 PC 应用。`install` 是客机里执行的安装脚本，`command` 是装完之后怎么起。 */
    data class Template(
        val id: String,
        val name: String,
        val subtitle: String,
        val kind: Kind,
        val install: String,
        val command: String,
        /** 大约多大（MB），只是提示，不参与判断。 */
        val approxMb: Int = 0,
        /** 需要哪类底座：deb / rpm / any。 */
        val needs: String = "any",
        /** 已知问题，如实在界面上写出来。 */
        val caveat: String = ""
    )

    private val root = File(context.filesDir, "boxes").apply { mkdirs() }
    private val indexFile = File(root, "index.json")
    private val _boxes = MutableStateFlow<List<Box>>(emptyList())
    val boxes: StateFlow<List<Box>> = _boxes.asStateFlow()

    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    init { reload() }

    fun dirOf(id: String): File = File(root, id)

    fun reload() {
        val list = runCatching {
            if (!indexFile.isFile) emptyList() else {
                val arr = JSONArray(indexFile.readText())
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    Box(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        kind = if (o.optString("kind") == "windows") Kind.WINDOWS else Kind.LINUX,
                        baseId = o.getString("baseId"),
                        template = o.optString("template"),
                        command = o.optString("command"),
                        display = o.optInt("display", 21),
                        rfbPort = o.optInt("rfbPort", 6000),
                        createdAt = o.optLong("createdAt"),
                        stage = o.optString("stage", "pending"),
                        extra = o.optString("extra", "")
                    )
                }
            }
        }.getOrDefault(emptyList())
        _boxes.value = list
    }

    private fun persist(list: List<Box>) {
        val arr = JSONArray()
        list.forEach { b ->
            arr.put(JSONObject().apply {
                put("id", b.id); put("name", b.name)
                put("kind", if (b.kind == Kind.WINDOWS) "windows" else "linux")
                put("baseId", b.baseId); put("template", b.template)
                put("command", b.command); put("display", b.display)
                put("rfbPort", b.rfbPort); put("createdAt", b.createdAt)
                put("stage", b.stage)
                if (b.extra.isNotEmpty()) put("extra", b.extra)
            })
        }
        runCatching { indexFile.writeText(arr.toString()) }
    }

    /** 建一个容器：分配显示号与端口，把目录骨架搭好。 */
    fun create(name: String, kind: Kind, baseId: String, template: Template?, extra: String = ""): Box {
        val taken = _boxes.value.map { it.rfbPort }.toSet()
        var port = 6000
        while (taken.contains(port)) port++
        val box = Box(
            id = "box-" + System.currentTimeMillis().toString(36),
            name = name.ifBlank { template?.name ?: "新容器" },
            kind = kind,
            baseId = baseId,
            template = template?.id ?: "",
            command = template?.command ?: "",
            display = 21 + (port - 6000),
            rfbPort = port,
            stage = if (template == null) "ready" else "pending",
            extra = extra
        )
        val dir = dirOf(box.id)
        listOf("opt", "usrlocal", "home", "tmp", "wine").forEach { File(dir, it).mkdirs() }
        File(dir, "tmp").let { t ->
            File(t, ".X11-unix").mkdirs()
            File(t, ".xdg").mkdirs()
        }
        runCatching { File(dir, "meta").writeText("id=${box.id}\nbase=$baseId\nkind=${box.kind}\n") }
        val list = _boxes.value + box
        _boxes.value = list
        persist(list)
        return box
    }

    fun update(box: Box) {
        val list = _boxes.value.map { if (it.id == box.id) box else it }
        _boxes.value = list
        persist(list)
    }

    fun remove(id: String) {
        dirOf(id).deleteRecursively()
        val list = _boxes.value.filterNot { it.id == id }
        _boxes.value = list
        persist(list)
    }

    companion object {
        /**
         * 内置的 PC 应用清单。全部是官方源里的包名，装不上的会明说装不上，不做假。
         * Windows 那几项走 Wine，能力边界写在 caveat 里，不吹。
         */
        val TEMPLATES = listOf(
            Template(
                "wps", "WPS Office（Linux 版）", "文字 / 表格 / 演示 · 中文排版最稳",
                Kind.LINUX,
                // WPS 官方只发 deb/rpm 包，apt 源里没有。装不上就直接说，别静默失败。
                install = """
                    if command -v dpkg >/dev/null 2>&1; then
                      pkg_try wps-office || true
                      if ! command -v wps >/dev/null 2>&1; then
                        echo "源里没有 wps-office：请把 WPS 官方 deb 拷进容器后 dpkg -i 安装"
                        exit 4
                      fi
                    fi
                """.trimIndent(),
                command = "wps", approxMb = 380,
                needs = "deb",
                caveat = "官方 deb 需自行下载；源里通常没有这个包"
            ),
            Template(
                "libreoffice", "LibreOffice", "文字 / 表格 / 演示 · 源里就有，装完即用",
                Kind.LINUX, install = "pkg_try libreoffice-writer libreoffice",
                command = "libreoffice --writer", approxMb = 320
            ),
            Template(
                "gimp", "GIMP", "位图修图 · 与 Photoshop 同级的开源方案",
                Kind.LINUX, install = "pkg_try gimp", command = "gimp", approxMb = 180
            ),
            Template(
                "krita", "Krita", "绘画 / 数位板 · 压感与笔刷齐全",
                Kind.LINUX, install = "pkg_try krita", command = "krita", approxMb = 210
            ),
            Template(
                "inkscape", "Inkscape", "矢量绘图 · SVG 编辑",
                Kind.LINUX, install = "pkg_try inkscape", command = "inkscape", approxMb = 120
            ),
            Template(
                "freecad", "FreeCAD", "三维 CAD 建模 · 工程图",
                Kind.LINUX, install = "pkg_try freecad freecad-daily", command = "freecad", approxMb = 450,
                caveat = "软件渲染，复杂装配体偏慢"
            ),
            Template(
                "kicad", "KiCad", "PCB / 原理图设计",
                Kind.LINUX, install = "pkg_try kicad", command = "kicad", approxMb = 380
            ),
            Template(
                "vscode", "VS Code", "代码编辑 · 扩展市场可用",
                Kind.LINUX,
                install = "pkg_try code code-insiders || (echo '需要手动装 VS Code 的 arm64 deb'; exit 4)",
                command = "code", approxMb = 260,
                caveat = "源里没有时需要手动装官方 arm64 deb"
            ),
            Template(
                "firefox", "Firefox", "浏览器 · 桌面版完整渲染",
                Kind.LINUX, install = "pkg_try firefox firefox-esr", command = "firefox", approxMb = 220
            ),
            Template(
                "vlc", "VLC", "播放器 · 几乎什么格式都能放",
                Kind.LINUX, install = "pkg_try vlc", command = "vlc", approxMb = 90
            ),
            Template(
                "blender", "Blender", "三维建模 / 渲染",
                Kind.LINUX, install = "pkg_try blender", command = "blender", approxMb = 600,
                caveat = "软件渲染，渲染一张图比真机慢很多"
            ),
            Template(
                "thunderbird", "Thunderbird", "邮件客户端 · 收发与本地归档",
                Kind.LINUX, install = "pkg_try thunderbird", command = "thunderbird", approxMb = 180
            ),
            Template(
                "kdenlive", "Kdenlive", "视频剪辑 · 多轨时间线",
                Kind.LINUX, install = "pkg_try kdenlive", command = "kdenlive", approxMb = 320,
                caveat = "剪 1080p 预览会掉帧，导出慢；软件渲染的通病"
            ),
            Template(
                "audacity", "Audacity", "音频录制 / 剪辑",
                Kind.LINUX, install = "pkg_try audacity", command = "audacity", approxMb = 120
            ),
            Template(
                "filezilla", "FileZilla", "FTP / SFTP 传文件",
                Kind.LINUX, install = "pkg_try filezilla", command = "filezilla", approxMb = 60
            ),
            Template(
                "okular", "Okular", "PDF / 文档阅读 · KDE 出品",
                Kind.LINUX, install = "pkg_try okular", command = "okular", approxMb = 140
            ),
            Template(
                "xarchiver", "Xarchiver", "压缩包管理 · zip/7z/rar",
                Kind.LINUX, install = "pkg_try xarchiver", command = "xarchiver", approxMb = 40,
                caveat = "rar 需要额外装 unrar（源里可能没有）"
            ),
            Template(
                "wine-app", "Windows 应用（.exe）", "Wine + Box64 · 一个 exe 一个容器",
                Kind.WINDOWS,
                install = """
                    # 底座（box64 + amd64 wine）由「应用」页的 Wine 底座卡片负责，
                    # 这里只初始化这个容器自己的前缀（相当于它自己的 C 盘）。
                    /usr/local/bin/yg-wine status || true
                    /usr/local/bin/yg-wine prefix /opt/wine-prefix
                    ls -l /opt/*.exe 2>/dev/null || echo "提醒：容器 /opt 里还没有 exe"
                """.trimIndent(),
                command = "yg-wine run /opt/wine-prefix /opt/app.exe", approxMb = 300,
                caveat = "需要先装 Wine 底座（同页上方）；2D 办公类可用，三维重负载会掉帧"
            )
        )
    }
}
