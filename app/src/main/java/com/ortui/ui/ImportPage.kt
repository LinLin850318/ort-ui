package com.ortui.ui

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.itos.coui.button.Button
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Group
import com.itos.coui.layout.Item
import com.itos.coui.switch.Switch
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.textfield.TextField
import com.itos.coui.theme.CouiTheme
import com.ortui.OrtApp
import com.ortui.qemu.QemuLocator
import com.ortui.qemu.QemuVncActivity
import com.ortui.data.PackageInspector
import com.ortui.data.ProfileMatch
import com.ortui.data.ProfileMatcher
import com.ortui.data.RomImporter
import com.ortui.model.SystemImage
import com.ortui.model.human
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun ImportPage(app: OrtApp, onOpenConsole: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val main = remember { Handler(Looper.getMainLooper()) }
    val config by app.config.state.collectAsState()
    val colors = CouiTheme.colorScheme

    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var progressText by remember { mutableStateOf("") }
    var report by remember { mutableStateOf("") }
    var pkg by remember { mutableStateOf<PackageInspector.InspectedPackage?>(null) }
    var match by remember { mutableStateOf<ProfileMatch?>(null) }
    var lastImage by remember { mutableStateOf<SystemImage?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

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
                report = buildString {
                    appendLine("── 导入成功 ──")
                    appendLine("名称: ${image.name}")
                    appendLine("包类型: ${image.packageType}")
                    appendLine("可启动镜像: ${image.bootDisk}")
                    appendLine("大小: ${human(image.sizeBytes)}")
                    appendLine("SHA-256: ${image.sha256.take(32)}…")
                    appendLine("机型验证: ${image.verifySummary}")
                    appendLine("说明: ${image.note}")
                }
            } catch (e: CancellationException) {
                report = "已取消导入，临时文件已清理。"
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
            .padding(bottom = 24.dp)
    ) {
        Group(
            title = "导入系统镜像",
            footer = "支持卡刷 zip（payload.bin / system.new.dat / system.img）、线刷 .tgz/.tar/.tar.md5、.img/.bin、.iso/.qcow2/.vhd/.vhdx、.ipsw 识别。Windows ISO 会自动识别并标注实验性；加密 .ozip 只识别不解密。"
        ) {
            Item(summary = {
                Text(text = "选择文件后自动体检、解包并转成可启动镜像", kind = CouiTextKind.ItemSummary)
            }) {
                Text(text = "选择安装包", kind = CouiTextKind.ItemTitle)
            }
            Button(
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp).fillMaxWidth(),
                text = if (running) "导入中…" else "选择文件",
                enabled = !running,
                onClick = { pickRom.launch(arrayOf("*/*")) },
                style = CouiButtonStyle.Primary
            )
            if (running) {
                Text(
                    text = "$progress%  $progressText",
                    kind = CouiTextKind.ItemSummary,
                    modifier = Modifier.padding(horizontal = 32.dp)
                )
                ThinProgress(progress)
                Button(
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp).fillMaxWidth(),
                    text = "取消导入",
                    onClick = { job?.cancel() },
                    style = CouiButtonStyle.Secondary
                )
            }
        }

        pkg?.let { inspected ->
            Group(title = "包信息", footer = inspected.notes.joinToString("\n").ifBlank { null }) {
                Item(trailing = { Text(text = inspected.type.label, kind = CouiTextKind.ItemValue) }) {
                    Text(text = "包类型", kind = CouiTextKind.ItemTitle)
                }
                Divider()
                Item(trailing = {
                    Text(text = inspected.vendorGuess.ifBlank { "未知" }, kind = CouiTextKind.ItemValue)
                }) {
                    Text(text = "来源厂商", kind = CouiTextKind.ItemTitle)
                }
                Divider()
                Item(trailing = { Text(text = human(inspected.estimatedUnpacked), kind = CouiTextKind.ItemValue) }) {
                    Text(text = "预计解包大小", kind = CouiTextKind.ItemTitle)
                }
                Divider()
                Item(summary = {
                    Text(
                        text = inspected.images.take(10).joinToString("\n") { "${it.name}  ${human(it.size)}" }
                            .ifBlank { "未发现镜像条目" },
                        kind = CouiTextKind.ItemSummary
                    )
                }) {
                    Text(text = "内含镜像（${inspected.images.size}）", kind = CouiTextKind.ItemTitle)
                }
                if (inspected.fingerprints.isNotEmpty() || inspected.asserts.isNotEmpty()) {
                    Divider()
                    Item(summary = {
                        Text(
                            text = (inspected.fingerprints.take(2) + inspected.asserts.take(4)).joinToString("\n"),
                            kind = CouiTextKind.ItemSummary
                        )
                    }) {
                        Text(text = "包内指纹 / 断言", kind = CouiTextKind.ItemTitle)
                    }
                }
            }
        }

        match?.let { matched ->
            Group(title = "机型验证（配置驱动）") {
                Item(summary = {
                    Text(text = matched.summary, kind = CouiTextKind.ItemSummary)
                }) {
                    Text(
                        text = if (matched.matched) matched.profile.title else "未匹配",
                        kind = CouiTextKind.ItemTitle,
                        color = if (matched.matched) colors.accent else colors.onSurfaceVariant
                    )
                }
            }
        }

        if (report.isNotBlank()) {
            Group(title = "导入报告") {
                Item(summary = { Text(text = report, kind = CouiTextKind.ItemSummary) }) {
                    Text(text = running.let { if (it) "进行中" else "结果" }, kind = CouiTextKind.ItemTitle)
                }
                lastImage?.let { image ->
                    Button(
                        modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp).fillMaxWidth(),
                        text = "启动并查看控制台",
                        onClick = {
                            if (QemuLocator.hasAny(context)) {
                                QemuVncActivity.open(context, image.id)
                            } else {
                                app.console.start(image, match?.profile)
                                onOpenConsole()
                            }
                        },
                        style = CouiButtonStyle.Primary
                    )
                }
            }
        }

        Group(title = "iOS 镜像指引（爱思助手 i4Tools）") {
            Item(summary = {
                Text(
                    text = "本应用不做 iOS 虚拟化：.ipsw 可被识别出版本，但不能启动。\n" +
                        "1. 电脑安装爱思助手（i4Tools）；\n" +
                        "2. 连接 iPhone →「刷机越狱」查看可下载固件；\n" +
                        "3. 用「下载」或 iTunes/Finder 固件缓存导出 .ipsw；\n" +
                        "4. 传到手机后可在本页选择，识别版本与步骤提示。",
                    kind = CouiTextKind.ItemSummary
                )
            }) {
                Text(text = "获取 / 导出 iOS 固件", kind = CouiTextKind.ItemTitle)
            }
        }

        Group(
            title = "机型配置",
            footer = "权威配置在公开仓库 ort-ui-config；应用启动时实时拉取，失败时回退缓存，再回退内置快照。"
        ) {
            Item(trailing = {
                Text(
                    text = config.source.label,
                    kind = CouiTextKind.ItemValue,
                    color = if (config.source == com.ortui.data.ConfigRepository.Source.REMOTE) colors.accent else colors.onSurfaceVariant
                )
            }) {
                Text(text = "当前来源", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = { Text(text = config.updatedLabel, kind = CouiTextKind.ItemValue) }) {
                Text(text = "更新时间", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = {
                Text(
                    text = "${config.profiles.size} 条（用户 ${config.userEntries}）",
                    kind = CouiTextKind.ItemValue
                )
            }) {
                Text(text = "生效条目", kind = CouiTextKind.ItemTitle)
            }
            if (config.warnings.isNotEmpty()) {
                Divider()
                Item(summary = {
                    Text(text = config.warnings.take(5).joinToString("\n"), kind = CouiTextKind.ItemSummary)
                }) {
                    Text(text = "拉取提示", kind = CouiTextKind.ItemTitle)
                }
            }
            if (config.notice.isNotBlank()) {
                Divider()
                Item(summary = { Text(text = config.notice, kind = CouiTextKind.ItemSummary) }) {
                    Text(text = "操作结果", kind = CouiTextKind.ItemTitle)
                }
            }
            Item(trailing = {
                Switch(checked = overwriteConfig, onCheckedChange = { overwriteConfig = it })
            }) {
                Text(text = "覆盖已有用户配置", kind = CouiTextKind.ItemTitle)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp)) {
                Button(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    text = if (config.refreshing) "刷新中…" else "立即刷新",
                    enabled = !config.refreshing,
                    onClick = { app.config.refresh(true) },
                    style = CouiButtonStyle.Primary
                )
                Button(
                    modifier = Modifier.weight(1f),
                    text = "导入配置 txt",
                    onClick = { pickConfig.launch(arrayOf("*/*")) },
                    style = CouiButtonStyle.Secondary
                )
            }
        }

        Group(title = "手动验证", footer = "同一套匹配规则：大小写不敏感、支持 * 通配符、缺失字段不影响其它字段。") {
            ManualField("厂商 vendor", mVendor) { mVendor = it }
            Divider()
            ManualField("型号 model", mModel) { mModel = it }
            Divider()
            ManualField("代号 codename", mCodename) { mCodename = it }
            Divider()
            ManualField("系统版本 os_version", mOsVersion) { mOsVersion = it }
            Divider()
            ManualField("指纹 fingerprint", mFingerprint) { mFingerprint = it }
            Row(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp)) {
                Button(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    text = "验证",
                    onClick = {
                        val facts = mapOf(
                            "vendor" to mVendor,
                            "model" to mModel,
                            "codename" to mCodename,
                            "os_version" to mOsVersion,
                            "fingerprint" to mFingerprint
                        ).filterValues { it.isNotBlank() }
                        manualResult = ProfileMatcher.match(config.profiles, facts)
                    },
                    style = CouiButtonStyle.Primary
                )
                Button(
                    modifier = Modifier.weight(1f),
                    text = "写入控制台",
                    onClick = {
                        app.console.showManualResult(manualResult?.summary ?: "未匹配到机型")
                    },
                    style = CouiButtonStyle.Secondary
                )
            }
        }
        manualResult?.let { result ->
            Group(title = "手动验证结果") {
                Item(summary = { Text(text = result.summary, kind = CouiTextKind.ItemSummary) }) {
                    Text(
                        text = if (result.matched) result.profile.title else "未匹配",
                        kind = CouiTextKind.ItemTitle,
                        color = if (result.matched) colors.accent else colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualField(label: String, value: String, onChange: (String) -> Unit) {
    Item {
        Column {
            Text(text = label, kind = CouiTextKind.ItemSummary)
            TextField(value = value, onValueChange = onChange, maxLines = 1)
        }
    }
}
