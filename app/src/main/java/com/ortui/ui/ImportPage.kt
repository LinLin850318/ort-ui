package com.ortui.ui

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import com.ortui.data.GsiCatalog
import java.io.File
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.icons.CouiIcons
import com.itos.coui.switch.Switch
import com.itos.coui.textfield.TextField
import com.ortui.OrtApp
import com.ortui.data.PackageInspector
import com.ortui.data.ProfileMatch
import com.ortui.data.ProfileMatcher
import com.ortui.data.RomImporter
import com.ortui.model.SystemImage
import com.ortui.model.human
import com.ortui.qemu.QemuLocator
import com.ortui.qemu.QemuVncActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun ImportPage(app: OrtApp, onOpenConsole: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val main = remember { Handler(Looper.getMainLooper()) }
    val config by app.config.state.collectAsState()

    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var progressText by remember { mutableStateOf("") }
    var report by remember { mutableStateOf("") }
    var pkg by remember { mutableStateOf<PackageInspector.InspectedPackage?>(null) }
    var match by remember { mutableStateOf<ProfileMatch?>(null) }
    var lastImage by remember { mutableStateOf<SystemImage?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var advanced by remember { mutableStateOf(false) }
    var overwriteConfig by remember { mutableStateOf(false) }

    var mVendor by remember { mutableStateOf("") }
    var mModel by remember { mutableStateOf("") }
    var mCodename by remember { mutableStateOf("") }
    var mOsVersion by remember { mutableStateOf("") }
    var mFingerprint by remember { mutableStateOf("") }
    var manualResult by remember { mutableStateOf<ProfileMatch?>(null) }

    val pickRom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        running = true
        progress = 0
        progressText = "准备中"
        report = ""
        pkg = null
        match = null
        lastImage = null
        job = scope.launch {
            try {
                val image = RomImporter(context, app.repo).import(
                    uri = uri,
                    profiles = config.profiles,
                    onProgress = { pct, message ->
                        main.post {
                            progress = pct
                            progressText = message
                        }
                    },
                    onPackage = { inspected, matched ->
                        main.post {
                            pkg = inspected
                            match = matched
                        }
                    }
                )
                lastImage = image
                report = "导入完成 · ${image.name} · ${image.kind.label} · ${image.bootDisk.ifBlank { "无主引导文件" }}"
            } catch (e: CancellationException) {
                report = "已取消"
                throw e
            } catch (e: Exception) {
                report = "导入失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                running = false
                progressText = ""
                job = null
            }
        }
    }

    val pickConfig = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) app.config.importUserConfig(uri, overwriteConfig)
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Jade.copy(alpha = 0.10f))
                        .border(1.dp, Jade.copy(alpha = 0.24f), RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    androidx.compose.foundation.Image(
                        imageVector = CouiIcons.Filled.CloudData,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Jade)
                    )
                }
                Spacer(Modifier.height(12.dp))
                BasicText(
                    "选择系统包",
                    style = TextStyle(color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                )
                Spacer(Modifier.height(4.dp))
                BasicText(
                    "ZIP · IMG · TAR · ISO · QCOW2 · VHD · IPSW · OZIP",
                    style = TextStyle(color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace, letterSpacing = 0.7.sp)
                )
                Spacer(Modifier.height(16.dp))
                ActionButton(
                    text = if (running) "导入中" else "选择文件",
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !running,
                    onClick = { pickRom.launch(arrayOf("*/*")) }
                )
            }
        }

        var gsiApi by rememberSaveable { mutableStateOf(17) }
        var bootUri by remember { mutableStateOf<String?>(null) }
        var systemUri by remember { mutableStateOf<String?>(null) }
        var pairLine by remember { mutableStateOf("") }
        var picking by remember { mutableStateOf("boot") }
        val gsiPick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            val name = uri.lastPathSegment ?: "image"
            val target = File(context.cacheDir, name.substringAfterLast('/'))
            Thread {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { input.copyTo(it, 1 shl 20) }
                    }
                }
                main.post {
                    if (picking == "boot") bootUri = target.absolutePath else systemUri = target.absolutePath
                    pairLine = "已选 ${target.name}"
                }
            }.start()
        }
        // Folded by default, with the choice in the header: eight versions plus their GKI
        // lines were pushing the actual import controls off the first screen.
        var gsiOpen by rememberSaveable { mutableStateOf(false) }
        CollapsibleLabel(
            text = "GSI 版本",
            count = null,
            trailing = "Android $gsiApi",
            expanded = gsiOpen,
            onToggle = { gsiOpen = !gsiOpen }
        )
        if (gsiOpen) GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                GsiCatalog.versions.forEach { version ->
                    val active = version.api == gsiApi
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (active) Jade.copy(alpha = 0.12f) else androidx.compose.ui.graphics.Color.Transparent)
                            .clickable { gsiApi = version.api }
                            .padding(horizontal = 8.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicText(
                            version.name,
                            style = TextStyle(color = if (active) Jade else TextMain, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                            modifier = Modifier.weight(1f)
                        )
                        BasicText(
                            GsiCatalog.gki(version.api)?.let { "GKI ${it.kernel}" }
                                ?: if (version.gsi) version.codename else "无镜像",
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        BasicText(
            "AOSP / LineageOS / PixelOS 这类通用 Android 语义的 ROM 都能直接导入；GSI 只给 system，boot 用你机型的官方包。",
            style = TextStyle(color = TextMuted.copy(alpha = 0.76f), fontSize = 9.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace)
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(
                text = "GSI 下载页",
                modifier = Modifier.weight(1f),
                primary = false,
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(GsiCatalog.RELEASES)))
                    }
                }
            )
            ActionButton(
                text = "GKI boot",
                modifier = Modifier.weight(1f),
                primary = false,
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(GsiCatalog.GKI)))
                    }
                }
            )
        }
        Spacer(Modifier.height(12.dp))
        SectionLabel("boot.img 与 system.img 配对", "boot 用你机型的官方包，GSI 只给 system")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                MetaRow("boot.img", bootUri?.substringAfterLast('/') ?: "未选择")
                MetaRow("system.img", systemUri?.substringAfterLast('/') ?: "未选择")
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = "选 boot",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        onClick = { picking = "boot"; gsiPick.launch(arrayOf("*/*")) }
                    )
                    ActionButton(
                        text = "选 system",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        onClick = { picking = "system"; gsiPick.launch(arrayOf("*/*")) }
                    )
                }
                Spacer(Modifier.height(8.dp))
                ActionButton(
                    text = "配对",
                    modifier = Modifier.fillMaxWidth(),
                    enabled = bootUri?.startsWith("/") == true && systemUri?.startsWith("/") == true,
                    onClick = {
                        val boot = File(bootUri!!)
                        val system = File(systemUri!!)
                        val dir = File(context.filesDir, "gsi-pair/${GsiCatalog.find(gsiApi)?.codename ?: "gsi"}-api$gsiApi")
                        val result = GsiCatalog.pair(boot, system, dir)
                        pairLine = result.note
                    }
                )
                if (pairLine.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    BasicText(pairLine, style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.sp))
                }
            }
        }

        if (running) {
            Spacer(Modifier.height(10.dp))
            GlassPanel(Modifier.fillMaxWidth()) {
                Column {
                    Row {
                        BasicText(
                            "$progress%",
                            style = TextStyle(color = Jade, fontSize = 16.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                        )
                        Spacer(Modifier.weight(1f))
                        BasicText(
                            progressText,
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    ProgressBar(progress)
                    Spacer(Modifier.height(10.dp))
                    ActionButton(
                        text = "取消",
                        modifier = Modifier.fillMaxWidth(),
                        primary = false,
                        onClick = { job?.cancel() }
                    )
                }
            }
        }

        pkg?.let { inspected ->
            SectionLabel("包", inspected.type.label)
            GlassPanel(Modifier.fillMaxWidth()) {
                Column {
                    MetaRow("来源", inspected.vendorGuess.ifBlank { "未知" })
                    MetaRow("解包后", human(inspected.estimatedUnpacked))
                    MetaRow("镜像", "${inspected.images.size} 个")
                    if (inspected.images.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        BasicText(
                            inspected.images.take(4).joinToString("  ·  ") { "${it.name} ${human(it.size)}" },
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
                        )
                    }
                }
            }
        }

        match?.let { matched ->
            Spacer(Modifier.height(10.dp))
            GlassPanel(Modifier.fillMaxWidth(), accent = if (matched.matched) Jade else Color.Transparent) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        BasicText(
                            if (matched.matched) matched.profile.title else "未匹配机型",
                            style = TextStyle(color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        )
                        BasicText(
                            matched.summary,
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
                        )
                    }
                    StatusChip(if (matched.matched) "MATCH" else "UNKNOWN", active = matched.matched, warn = !matched.matched)
                }
            }
        }

        if (report.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            GlassPanel(Modifier.fillMaxWidth()) {
                Column {
                    BasicText(
                        report,
                        style = TextStyle(color = TextMain, fontSize = 12.sp, lineHeight = 18.sp)
                    )
                    lastImage?.let { image ->
                        Spacer(Modifier.height(10.dp))
                        ActionButton(
                            text = "启动并打开控制台",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (QemuLocator.hasAny(context)) {
                                    QemuVncActivity.open(context, image.id)
                                } else {
                                    app.console.start(image, match?.profile)
                                    onOpenConsole()
                                }
                            }
                        )
                    }
                }
            }
        }

        SectionLabel("机型配置", "${config.profiles.size} 条")
        GlassPanel(Modifier.fillMaxWidth()) {
            Column {
                MetaRow("来源", config.source.label)
                MetaRow("更新", config.updatedLabel)
                MetaRow("条目", "${config.profiles.size} 条")
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        "覆盖用户配置",
                        style = TextStyle(color = TextMain, fontSize = 12.sp)
                    )
                    Spacer(Modifier.weight(1f))
                    Switch(checked = overwriteConfig, onCheckedChange = { overwriteConfig = it })
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        text = if (config.refreshing) "刷新中" else "刷新",
                        modifier = Modifier.weight(1f),
                        enabled = !config.refreshing,
                        onClick = { app.config.refresh(true) }
                    )
                    ActionButton(
                        text = "导入 TXT",
                        modifier = Modifier.weight(1f),
                        primary = false,
                        onClick = { pickConfig.launch(arrayOf("*/*")) }
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth().clickable { advanced = !advanced },
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(
                "手动验证",
                style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
            )
            Spacer(Modifier.weight(1f))
            BasicText(
                if (advanced) "−" else "+",
                style = TextStyle(color = Jade, fontSize = 16.sp, fontFamily = FontFamily.Monospace)
            )
        }
        AnimatedVisibility(advanced) {
            GlassPanel(Modifier.fillMaxWidth()) {
                Column {
                    ManualField("vendor", mVendor) { mVendor = it }
                    ManualField("model", mModel) { mModel = it }
                    ManualField("codename", mCodename) { mCodename = it }
                    ManualField("os_version", mOsVersion) { mOsVersion = it }
                    ManualField("fingerprint", mFingerprint) { mFingerprint = it }
                    Spacer(Modifier.height(8.dp))
                    ActionButton(
                        text = "验证",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val facts = mapOf(
                                "vendor" to mVendor,
                                "model" to mModel,
                                "codename" to mCodename,
                                "os_version" to mOsVersion,
                                "fingerprint" to mFingerprint
                            ).filterValues { it.isNotBlank() }
                            manualResult = ProfileMatcher.match(config.profiles, facts)
                        }
                    )
                    manualResult?.let {
                        Spacer(Modifier.height(8.dp))
                        BasicText(
                            it.summary,
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace, lineHeight = 15.sp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProgressBar(value: Int) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(5.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(Color.White.copy(alpha = 0.07f))
    ) {
        Box(
            Modifier
                .fillMaxWidth(value.coerceIn(0, 100) / 100f)
                .height(5.dp)
                .background(Brush.horizontalGradient(listOf(Jade, Color(0xFF25B993))))
        )
    }
}

@Composable
private fun ManualField(label: String, value: String, onChange: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        BasicText(
            label,
            style = TextStyle(color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        )
        TextField(value = value, onValueChange = onChange, maxLines = 1)
    }
}
