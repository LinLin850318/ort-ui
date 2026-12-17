// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.textfield.TextField
import com.ortui.OrtApp
import com.ortui.data.RomImporter
import com.ortui.data.LiveRomSource
import com.ortui.data.RomMarket
import com.ortui.data.MarketAdmin
import com.ortui.model.human
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * ROM 市场。索引是用户自己填的地址：填了才能下载直链，没填就只剩官方入口。
 * 这里不预置任何来路不明的直链——一条也编不出来，编出来就是坏包。
 */
@Composable
fun MarketPage(app: OrtApp, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by app.config.state.collectAsState()
    val main = remember { Handler(Looper.getMainLooper()) }

    val prefs = remember { context.getSharedPreferences("ort-market", Context.MODE_PRIVATE) }
    var saved by remember { mutableStateOf(savedSources(prefs)) }
    // 开发者状态长期保留：解锁一次之后重启仍然有效，普通用户看不到任何索引/录入入口。
    var devMode by remember { mutableStateOf(prefs.getBoolean("dev", false)) }
    var indexUrl by rememberSaveable { mutableStateOf(saved.firstOrNull()?.second.orEmpty()) }
    var remote by remember { mutableStateOf<List<RomMarket.Entry>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("内置 ${RomMarket.builtin.size} 个官方来源，正在加载在线索引…") }
    var progress by remember { mutableIntStateOf(0) }
    val live = remember { mutableStateOf<LiveRomSource.Snapshot?>(null) }
    var liveBusy by remember { mutableStateOf(false) }
    var liveSource by remember { mutableIntStateOf(0) }
    var askPassword by remember { mutableStateOf(false) }
    var adminOpen by remember { mutableStateOf(false) }
    var mine by remember { mutableStateOf<List<MarketAdmin.Entry>>(emptyList()) }
    var mineStatus by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        mine = withContext(kotlinx.coroutines.Dispatchers.IO) { MarketAdmin.load(context) }
    }
    LaunchedEffect(MarketAdminGate.requested) {
        if (MarketAdminGate.requested) {
            MarketAdminGate.consume()
            askPassword = true
        }
    }

    fun openUrl(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { status = "没有可用的浏览器：$url" }
    }

    fun pull(url: String) {
        if (url.isBlank()) {
            status = "先填索引地址"
            return
        }
        if (busy) return
        busy = true
        progress = 0
        status = "拉取索引…"
        scope.launch {
            val result = RomMarket.fetch(url)
            main.post {
                result.onSuccess {
                    remote = it
                    status = "索引 ${it.size} 条 · 可下载 ${it.count { e -> e.downloadable }} 条"
                }.onFailure {
                    remote = emptyList()
                    status = "索引取不到：${it.message}"
                }
                busy = false
            }
        }
    }

    // 索引地址写死成仓库里的 roms.json，用户不用再填任何地址。
    LaunchedEffect(Unit) {
        pull("https://gitee.com/Xie-2010/ort-ui-config/raw/main/roms.json")
    }

    LaunchedEffect(Unit) {
        live.value = LiveRomSource.cached(LiveRomSource.sources[liveSource], context.cacheDir)
    }

    fun refreshLive() {
        val source = LiveRomSource.sources[liveSource]
        liveBusy = true
        status = "正在拉取 ${source.label} 的最新版本…"
        scope.launch {
            val result = LiveRomSource.refresh(source, context.cacheDir)
            result.fold(
                onSuccess = { snap ->
                    live.value = snap
                    status = if (snap.fromCache) {
                        "网络不通，显示 ${snap.tag} 的上次快照"
                    } else {
                        "已同步 ${snap.tag} · ${snap.entries.size} 个镜像"
                    }
                },
                onFailure = { e ->
                    status = "实时源失败：${e.message ?: e.javaClass.simpleName}"
                }
            )
            liveBusy = false
        }
    }

    fun install(entry: RomMarket.Entry) {
        if (busy) return
        if (!entry.downloadable) {
            entry.page?.let { openUrl(it) } ?: run { status = "这条既没有直链也没有来源" }
            return
        }
        busy = true
        progress = 0
        status = "开始下载 ${entry.title}"
        scope.launch {
            try {
                val file = RomMarket.download(entry, File(context.filesDir, "market")) { pct, done ->
                    main.post {
                        progress = pct
                        status = "下载 ${entry.title} · ${human(done)}"
                    }
                }
                main.post {
                    status = "下载完成 · ${if (entry.sha256 != null) "SHA-256 已校验" else "索引未给 SHA-256"} · 导入中"
                    progress = 0
                }
                val image = RomImporter(context, app.repo).import(
                    uri = Uri.fromFile(file),
                    profiles = config.profiles,
                    onProgress = { pct, message ->
                        main.post {
                            progress = pct
                            status = message
                        }
                    }
                )
                main.post {
                    status = "已入库 · ${image.name} · ${image.kind.label} · " +
                        if (image.bootable) "可启动" else "只能查看"
                    progress = 0
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                main.post {
                    status = "失败：${e.message ?: e.javaClass.simpleName}"
                    progress = 0
                }
            } finally {
                main.post { busy = false }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            // 弹层打开时页面本身实时做一次模糊（RenderEffect），不是盖一层半透明色，
            // 这样背后内容在动也能看出来是"毛玻璃"，关掉弹层立刻恢复清晰。
            .blur(if (askPassword || adminOpen) 18.dp else 0.dp)
            .verticalScroll(rememberScrollState())
            // 长按页面任意位置（条目上的上传链接、固件信息都算）：没解锁就先要密码，
            // 解锁了才直接进录入表单。普通用户不会碰到这一步。
            .pointerInput(devMode) {
                detectTapGestures(onLongPress = {
                    if (devMode) adminOpen = true else askPassword = true
                })
            }
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 24.dp)
    ) {
        if (devMode) {
            GlassPanel(Modifier.fillMaxWidth()) {
                Column {
                    BasicText(
                        "索引（开发者）",
                        style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace, letterSpacing = 1.4.sp)
                    )
                    Spacer(Modifier.height(6.dp))
                    TextField(
                        value = indexUrl,
                        onValueChange = { indexUrl = it },
                        maxLines = 1
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ActionButton(
                            text = if (busy) "处理中" else "拉取索引",
                            modifier = Modifier.weight(1f),
                            enabled = !busy
                        ) { pull(indexUrl) }
                        Spacer(Modifier.size(10.dp))
                        ActionButton(
                            text = "保存此索引",
                            modifier = Modifier.weight(1f),
                            primary = false,
                            enabled = !busy && indexUrl.isNotBlank()
                        ) {
                            saved = rememberSource(prefs, saved, indexUrl)
                            status = if (saved.any { it.second == indexUrl }) "已保存索引" else "这条已经在列表里"
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    BasicText(
                        status,
                        style = TextStyle(color = TextMain.copy(alpha = 0.82f), fontSize = 11.sp, lineHeight = 15.2.sp)
                    )
                    if (busy) {
                        Spacer(Modifier.height(8.dp))
                        OrtProgressBar(progress)
                    }
                }
            }
        } else {
            GlassPanel(Modifier.fillMaxWidth()) {
                Column {
                    BasicText(
                        "在线索引",
                        style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace, letterSpacing = 1.4.sp)
                    )
                    Spacer(Modifier.height(6.dp))
                    BasicText(
                        status,
                        style = TextStyle(color = TextMain.copy(alpha = 0.82f), fontSize = 11.sp, lineHeight = 15.2.sp)
                    )
                    if (busy) {
                        Spacer(Modifier.height(8.dp))
                        OrtProgressBar(progress)
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        if (devMode) {
        SectionLabel("我的条目", if (mine.isEmpty()) "长按标题录入" else "${mine.size} ITEMS")
        if (mine.isEmpty()) {
            GlassPanel(Modifier.fillMaxWidth()) {
                BasicText(
                    "这里放维护者自己录入的系统（名称、版本、大小、标签、介绍、截图、直链）。长按页面标题并输入开发者密码即可新增。",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 15.2.sp)
                )
            }
        } else {
            mine.forEachIndexed { index, entry ->
                if (index > 0) Spacer(Modifier.height(10.dp))
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column {
                        BasicText(
                            entry.name,
                            style = TextStyle(color = TextMain, fontSize = 15.sp, lineHeight = 20.7.sp, fontWeight = FontWeight.SemiBold)
                        )
                        BasicText(
                            listOfNotNull(
                                entry.vendor.ifBlank { null },
                                entry.version.ifBlank { null },
                                entry.sizeText().ifBlank { null },
                                entry.android.ifBlank { "Android ${entry.android}" }
                            ).joinToString(" · "),
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace)
                        )
                        if (entry.tags.isNotEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            BasicText(
                                entry.tags.joinToString("  /  "),
                                style = TextStyle(color = Jade, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                            )
                        }
                        if (entry.description.isNotBlank()) {
                            Spacer(Modifier.height(8.dp))
                            BasicText(
                                entry.description,
                                style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                            )
                        }
                        if (entry.images.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            BasicText(
                                "截图 ${entry.images.size} 张：" + entry.images.joinToString("\n"),
                                style = TextStyle(color = TextMuted.copy(alpha = 0.8f), fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        ActionButton(
                            text = "打开下载页",
                            modifier = Modifier.fillMaxWidth(),
                            primary = false
                        ) { openUrl(entry.url) }
                    }
                }
            }
        }
        }

        Spacer(Modifier.height(14.dp))
        SectionLabel("实时市场", "LATEST RELEASES")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                val source = LiveRomSource.sources[liveSource]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        BasicText(
                            source.label,
                            style = TextStyle(color = TextMain, fontSize = 13.sp, lineHeight = 17.9.sp, fontWeight = FontWeight.Medium)
                        )
                        BasicText(
                            (if (source.android.isNotBlank()) "Android ${source.android} · " else "") + source.note,
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp)
                        )
                    }
                    ActionButton(
                        text = when {
                            !source.refreshable -> "打开下载页"
                            liveBusy -> "同步中"
                            else -> "刷新"
                        },
                        modifier = Modifier,
                        enabled = !liveBusy,
                        onClick = {
                            if (source.refreshable) refreshLive() else openUrl(source.page)
                        }
                    )
                }
                val snap = live.value
                Spacer(Modifier.height(6.dp))
                BasicText(
                    when {
                        !source.refreshable -> "这条不是 GitHub 产物：只会打开官方下载页，按机型自己选包"
                        liveBusy -> "正在读 GitHub Releases…"
                        snap == null -> "还没同步过；点刷新会读这个项目当前最新一版"
                        snap.fromCache -> "${snap.tag} · 缓存于 ${timeLabel(snap.fetchedAt)}"
                        else -> "${snap.tag} · 同步于 ${timeLabel(snap.fetchedAt)} · ${snap.entries.size} 个镜像"
                    },
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                )
                if (LiveRomSource.sources.size > 1) {
                    Spacer(Modifier.height(8.dp))
                    // 目录里既有 GitHub 实时源，也有官网/厂商入口，条数多了横向滚动，
                    // 不再挤成一行小字按钮。
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        LiveRomSource.sources.forEachIndexed { index, item ->
                            if (index > 0) Spacer(Modifier.size(8.dp))
                            ActionButton(
                                text = when (item.feed) {
                                    LiveRomSource.Feed.GITHUB -> if (index == liveSource) "● ${item.vendor}" else item.vendor
                                    else -> (if (index == liveSource) "● " else "") + item.vendor
                                },
                                modifier = Modifier,
                                primary = index == liveSource,
                                enabled = !liveBusy
                            ) {
                                liveSource = index
                                live.value = LiveRomSource.cached(item, context.cacheDir)
                            }
                        }
                    }
                }
            }
        }
        live.value?.let { snap ->
            Spacer(Modifier.height(10.dp))
            snap.entries.forEachIndexed { index, entry ->
                if (index > 0) Spacer(Modifier.height(10.dp))
                EntryCard(entry, busy) { install(entry) }
            }
        }

        if (saved.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            SectionLabel("常用索引", "${saved.size} SOURCES")
            saved.forEachIndexed { index, source ->
                if (index > 0) Spacer(Modifier.height(8.dp))
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column {
                        BasicText(
                            source.first,
                            style = TextStyle(color = TextMain, fontSize = 13.sp, lineHeight = 17.9.sp, fontWeight = FontWeight.Medium),
                            maxLines = 1
                        )
                        BasicText(
                            source.second,
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace),
                            maxLines = 1
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ActionButton(
                                text = "载入",
                                modifier = Modifier.weight(1f),
                                enabled = !busy
                            ) {
                                indexUrl = source.second
                                pull(source.second)
                            }
                            Spacer(Modifier.size(10.dp))
                            ActionButton(
                                text = "删除",
                                modifier = Modifier.weight(1f),
                                primary = false,
                                enabled = !busy
                            ) {
                                saved = forgetSource(prefs, saved, source.second)
                                status = "已删除 ${source.first}"
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        SectionLabel("索引里的镜像", "${remote.size} ITEMS")
        if (remote.isEmpty()) {
            GlassPanel(Modifier.fillMaxWidth()) {
                BasicText(
                    "还没有索引条目。索引是一份 JSON：{\"entries\":[{\"id\",\"title\",\"vendor\",\"kind\",\"api\",\"size\",\"url\",\"sha256\",\"note\"}]}",
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 15.2.sp)
                )
            }
        } else {
            remote.forEachIndexed { index, entry ->
                if (index > 0) Spacer(Modifier.height(10.dp))
                EntryCard(entry, busy) { install(entry) }
            }
        }

        Spacer(Modifier.height(14.dp))
        SectionLabel("官方来源", "${RomMarket.builtin.size} SOURCES")
        RomMarket.builtin.forEachIndexed { index, entry ->
            if (index > 0) Spacer(Modifier.height(10.dp))
            EntryCard(entry, busy) {
                entry.url?.let { install(entry) } ?: entry.page?.let { openUrl(it) }
            }
        }
    }

    if (askPassword) {
        PasswordDialog(
            onDismiss = { askPassword = false },
            onOk = { input ->
                if (MarketAdmin.passwordOk(input)) {
                    askPassword = false
                    adminOpen = true
                    mineStatus = ""
                    devMode = true
                    prefs.edit().putBoolean("dev", true).apply()
                } else {
                    mineStatus = "密码不对"
                }
            },
            error = mineStatus
        )
    }

    if (adminOpen) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0B1220))
        ) {
            RomAdminSheet(
                onClose = { adminOpen = false },
                onSaved = {
                    mine = runCatching { MarketAdmin.load(context) }.getOrDefault(mine)
                }
            )
        }
    }
}

@Composable
private fun EntryCard(entry: RomMarket.Entry, busy: Boolean, onAction: () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth()) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.05f))
                        .border(1.dp, Color.White.copy(alpha = 0.07f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    BasicText(
                        entry.kind.take(2),
                        style = TextStyle(color = TextMain.copy(alpha = 0.8f), fontSize = 11.sp, lineHeight = 15.2.sp, fontFamily = FontFamily.Monospace)
                    )
                }
                Spacer(Modifier.size(10.dp))
                Column(Modifier.weight(1f)) {
                    BasicText(
                        entry.title,
                        style = TextStyle(color = TextMain, fontSize = 15.sp, lineHeight = 20.7.sp, fontWeight = FontWeight.SemiBold),
                        maxLines = 1
                    )
                    BasicText(
                        listOfNotNull(
                            entry.vendor.ifBlank { null },
                            entry.api?.let { "API $it" },
                            entry.sizeBytes.takeIf { it > 0 }?.let { human(it) },
                            if (entry.downloadable) "直链" else "来源页"
                        ).joinToString(" · "),
                        style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                    )
                }
            }
            if (entry.note.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                BasicText(
                    entry.note,
                    style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 15.2.sp)
                )
            }
            Spacer(Modifier.height(10.dp))
            ActionButton(
                text = if (entry.downloadable) "下载并导入" else "打开来源",
                modifier = Modifier.fillMaxWidth(),
                primary = entry.downloadable,
                enabled = !busy,
                onClick = onAction
            )
        }
    }
}

/** 常驻的索引列表：一份 JSON，读写都在这里，界面只拿 List。 */
private fun savedSources(prefs: SharedPreferences): List<Pair<String, String>> = runCatching {
    val raw = prefs.getString("sources", "[]") ?: "[]"
    val arr = JSONArray(raw)
    List(arr.length()) { i ->
        val o = arr.getJSONObject(i)
        o.optString("title").ifBlank { "索引 $i" } to o.optString("url")
    }.filter { it.second.isNotBlank() }
}.getOrDefault(emptyList())

private fun writeSources(prefs: SharedPreferences, list: List<Pair<String, String>>) {
    val arr = JSONArray()
    list.forEach { (title, url) ->
        arr.put(JSONObject().put("title", title).put("url", url))
    }
    prefs.edit().putString("sources", arr.toString()).apply()
}

private fun rememberSource(
    prefs: SharedPreferences,
    current: List<Pair<String, String>>,
    url: String
): List<Pair<String, String>> {
    if (current.any { it.second == url }) return current
    val title = runCatching { Uri.parse(url).host ?: "索引" }.getOrDefault("索引")
    val next = current + (title to url)
    writeSources(prefs, next)
    return next
}

private fun forgetSource(
    prefs: SharedPreferences,
    current: List<Pair<String, String>>,
    url: String
): List<Pair<String, String>> {
    val next = current.filterNot { it.second == url }
    writeSources(prefs, next)
    return next
}

/** 只用于市场页的"多久以前"，避免为一个字符串引一套格式化库。 */
private fun timeLabel(at: Long): String {
    if (at <= 0) return "未知"
    val diff = System.currentTimeMillis() - at
    return when {
        diff < 60_000 -> "刚刚"
        diff < 3_600_000 -> "${diff / 60_000} 分钟前"
        diff < 86_400_000 -> "${diff / 3_600_000} 小时前"
        else -> "${diff / 86_400_000} 天前"
    }
}
