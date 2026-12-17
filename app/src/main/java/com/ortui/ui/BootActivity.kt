// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.data.AndroidBootPlanner
import com.ortui.data.BootImageException
import com.ortui.data.GsiRepair
import com.ortui.data.SuperImage
import com.ortui.data.RootBootExtractor
import com.ortui.model.PackageType
import com.ortui.model.SystemImage
import com.ortui.model.human
import java.io.File

/**
 * The launch-condition page for every image, including a pure GSI that has no boot.img.
 * It never pretends an unbootable image is bootable: it shows the missing piece, can
 * re-scan the unpacked files, and can read the host's boot partition through Root.
 */
class BootActivity : ComponentActivity() {
    companion object {
        const val EXTRA_ID = "image_id"
        fun open(ctx: android.content.Context, id: String) {
            ctx.startActivity(android.content.Intent(ctx, BootActivity::class.java).putExtra(EXTRA_ID, id))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        setContent {
            OrtTheme {
                val app = application as OrtApp
                val images by app.repo.images.collectAsState()
                val image = images.firstOrNull { it.id == id }
                if (image == null) {
                    Box(Modifier.fillMaxSize().background(Ink), contentAlignment = androidx.compose.ui.Alignment.Center) {
                        BasicText("镜像已删除", style = TextStyle(color = TextMuted, fontSize = 14.sp, lineHeight = 19.3.sp))
                    }
                } else {
                    Launcher(app, image, onBack = { finish() })
                }
            }
        }
    }

    @Composable
    private fun Launcher(app: OrtApp, image: SystemImage, onBack: () -> Unit) {
        var notice by remember { mutableStateOf(image.note.ifBlank { "尚未检查" }) }
        var checked by remember { mutableStateOf(image.bootable) }
        var scanKey by remember { mutableIntStateOf(0) }
        val files = remember(image.id, scanKey) {
            File(image.dir).walkTopDown().filter { it.isFile && it.length() > 0 }.toList()
        }
        val hasBoot = remember(image.id, scanKey) { files.any { com.ortui.data.BootImage.isBootImage(it) } }
        val hasSystem = remember(image.id, scanKey) {
            files.any { it.name.substringBeforeLast('.').removeSuffix("_a").removeSuffix("_b").equals("system", true) }
        }

        Box(Modifier.fillMaxSize().background(Ink)) {
            OrtBackdrop()
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 14.dp)
                    .padding(bottom = 24.dp)
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    BasicText("启动条件", style = TextStyle(color = TextMain, fontSize = 24.sp, lineHeight = 33.1.sp, fontWeight = FontWeight.SemiBold))
                    ActionButton("返回", Modifier, primary = false, onClick = onBack)
                }
                Spacer(Modifier.height(12.dp))
                BasicText(image.name, style = TextStyle(color = TextMain, fontSize = 16.sp, lineHeight = 22.1.sp, fontWeight = FontWeight.SemiBold))
                BasicText(
                    "${image.kind.label} · ${human(image.sizeBytes)} · ${image.arch.ifBlank { "*" }}",
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                )
                Spacer(Modifier.height(14.dp))
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        MetaRow("BOOT", if (hasBoot) image.bootDisk.ifBlank { "已找到" } else "缺失 boot.img", if (hasBoot) Jade else Color(0xFFFFB86B))
                        Spacer(Modifier.height(8.dp))
                        MetaRow("SYSTEM", if (hasSystem) "已找到 system 分区" else "缺失 system.img", if (hasSystem) Jade else Color(0xFFFFB86B))
                        Spacer(Modifier.height(8.dp))
                        MetaRow("状态", if (checked) "可规划启动（实验性）" else "需要补条件", if (checked) Jade else TextMuted)
                        Spacer(Modifier.height(10.dp))
                        BasicText(notice, style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 17.sp))
                    }
                }
                var porting by remember { mutableStateOf<com.ortui.data.PortedRomAdvisor.Report?>(null) }
                androidx.compose.runtime.LaunchedEffect(image.id, scanKey) {
                    porting = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { com.ortui.data.PortedRomAdvisor.scan(files) }.getOrNull()
                    }
                }
                porting?.let { report ->
                    Spacer(Modifier.height(12.dp))
                    GlassPanel(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp)) {
                            BasicText(
                                "移植体检 · ${report.verdict()}",
                                style = TextStyle(color = TextMain, fontSize = 13.sp, lineHeight = 17.9.sp, fontWeight = FontWeight.SemiBold)
                            )
                            if (report.romDevice.isNotBlank() || report.romSdk > 0) {
                                Spacer(Modifier.height(4.dp))
                                BasicText(
                                    listOf(report.romBrand, report.romDevice)
                                        .filter { it.isNotBlank() }
                                        .joinToString(" ")
                                        .ifBlank { "来源机型未知" } +
                                        " · SDK ${report.romSdk} · ${report.romPlatform.ifBlank { "平台未知" }}",
                                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                                )
                            }
                            report.findings.forEach { finding ->
                                val color = when (finding.level) {
                                    com.ortui.data.PortedRomAdvisor.Level.BLOCKER -> Color(0xFFFF8A80)
                                    com.ortui.data.PortedRomAdvisor.Level.WARN -> Color(0xFFFFB86B)
                                    com.ortui.data.PortedRomAdvisor.Level.OK -> Jade
                                }
                                Spacer(Modifier.height(8.dp))
                                BasicText("● ${finding.title}", style = TextStyle(color = color, fontSize = 11.sp, lineHeight = 15.2.sp))
                                BasicText(
                                    finding.detail,
                                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.sp)
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                BasicText("图形路线", style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp))
                Spacer(Modifier.height(6.dp))
                var gpuRoute by remember { mutableStateOf(com.ortui.qemu.GpuRoutePref.current) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.ortui.qemu.GpuRoute.entries.forEach { route ->
                        ActionButton(
                            route.label,
                            Modifier.weight(1f),
                            primary = gpuRoute == route,
                            onClick = {
                                com.ortui.qemu.GpuRoutePref.save(app, route)
                                gpuRoute = route
                            }
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                BasicText(
                    if (gpuRoute == com.ortui.qemu.GpuRoute.AUTO) {
                        "自动：${com.ortui.qemu.GpuRoute.AUTO.note}"
                    } else {
                        "${gpuRoute.note}；x86 客机仍用 VGA"
                    },
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp)
                )
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        "重新检查",
                        Modifier.weight(1f),
                        false,
                        onClick = {
                            val result = inspect(app, image)
                            scanKey++
                            checked = app.repo.byId(image.id)?.bootable == true
                            notice = result ?: missingReason(image, hasBoot, hasSystem)
                        }
                    )
                    ActionButton(
                        "从本机提取 boot",
                        Modifier.weight(1f),
                        false,
                        onClick = {
                            notice = "正在通过 Root 读取本机 boot 分区…"
                            Thread {
                                val r = RootBootExtractor.extract(app, File(image.dir))
                                runOnUiThread {
                                    Toast.makeText(app, r.message, Toast.LENGTH_LONG).show()
                                    notice = r.message
                                    if (r.file != null) {
                                        val result = inspect(app, image)
                                        scanKey++
                                        checked = app.repo.byId(image.id)?.bootable == true
                                        if (result != null) notice = "$result\n${r.message}"
                                    }
                                }
                            }.start()
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(
                        "自动补文件",
                        Modifier.weight(1f),
                        false,
                        onClick = {
                            notice = "正在补通用描述文件并查找可用 boot…"
                            Thread {
                                val latest = app.repo.byId(image.id) ?: image
                                val result = GsiRepair.autoFill(app, latest, app.repo.images.value)
                                runOnUiThread {
                                    app.repo.upsert(result.image)
                                    scanKey++
                                    checked = result.image.bootable
                                    notice = result.summary().ifBlank { "没有可补的内容" }
                                    Toast.makeText(app, if (result.ok) "已补齐启动条件" else "仍有缺件，见页面说明", Toast.LENGTH_LONG).show()
                                }
                            }.start()
                        }
                    )
                    val picker = rememberLauncherForActivityResult(
                        ActivityResultContracts.OpenMultipleDocuments()
                    ) { uris ->
                        if (uris.isEmpty()) return@rememberLauncherForActivityResult
                        notice = "正在导入所选文件…"
                        Thread {
                            val latest = app.repo.byId(image.id) ?: image
                            val result = GsiRepair.manual(app, latest, uris)
                            runOnUiThread {
                                app.repo.upsert(result.image)
                                scanKey++
                                checked = result.image.bootable
                                notice = result.summary()
                            }
                        }.start()
                    }
                    ActionButton(
                        "手动补文件",
                        Modifier.weight(1f),
                        false,
                        onClick = { picker.launch(arrayOf("*/*")) }
                    )
                }
                Spacer(Modifier.height(8.dp))
                ActionButton(
                    if (checked) "尝试启动（实验性）" else "检查并尝试修复",
                    Modifier.fillMaxWidth(),
                    primary = checked,
                    onClick = {
                        if (!checked) {
                            val result = inspect(app, image)
                            scanKey++
                            checked = app.repo.byId(image.id)?.bootable == true
                            notice = result ?: missingReason(image, hasBoot, hasSystem)
                            if (result == null) return@ActionButton
                        }
                        app.console.start(app.repo.byId(image.id) ?: image, null)
                        Toast.makeText(app, "已进入启动；失败原因会显示在控制台", Toast.LENGTH_SHORT).show()
                        onBack()
                    }
                )
                val superFile = files.firstOrNull { SuperImage.isSuper(it) }
                if (superFile != null) {
                    Spacer(Modifier.height(16.dp))
                    SectionLabel("分区写回", "SUPER")
                    val partitions = remember(image.id, scanKey) {
                        runCatching {
                            SuperImage.open(superFile).use { sup ->
                                sup.metadata.partitions.map { it.name to it.sizeBytes }
                            }
                        }.getOrDefault(emptyList())
                    }
                    GlassPanel(Modifier.fillMaxWidth()) {
                        Column {
                            BasicText(
                                superFile.name,
                                style = TextStyle(color = TextMain, fontSize = 13.sp, lineHeight = 17.9.sp, fontWeight = FontWeight.Medium)
                            )
                            BasicText(
                                if (partitions.isEmpty()) "metadata 读不出来" else "${partitions.size} 个分区 · 改动只写进这张 super",
                                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                            )
                            if (partitions.isEmpty()) return@GlassPanel
                            Spacer(Modifier.height(8.dp))
                            var pending by remember { mutableStateOf<String?>(null) }
                            val writer = rememberLauncherForActivityResult(
                                ActivityResultContracts.OpenDocument()
                            ) { uri ->
                                val name = pending ?: return@rememberLauncherForActivityResult
                                if (uri == null) return@rememberLauncherForActivityResult
                                pending = null
                                notice = "正在把新镜像写回 $name…"
                                Thread {
                                    val temp = File(cacheDir, "writeback-${System.currentTimeMillis()}.img")
                                    val message = try {
                                        contentResolver.openInputStream(uri)?.use { input ->
                                            temp.outputStream().use { input.copyTo(it) }
                                        } ?: error("读不到所选文件")
                                        SuperImage.open(superFile, writable = true).use { sup ->
                                            val partition = sup.metadata.partitions.firstOrNull { it.name == name }
                                                ?: error("super 里没有分区 $name")
                                            val written = sup.writeBack(partition, temp)
                                            "已写回 $name：${human(written)}，剩余空间已清零"
                                        }
                                    } catch (e: Exception) {
                                        "写回失败：${e.message ?: e.javaClass.simpleName}"
                                    } finally {
                                        temp.delete()
                                    }
                                    runOnUiThread {
                                        Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                                        notice = message
                                        scanKey++
                                    }
                                }.start()
                            }
                            partitions.forEachIndexed { index, (name, size) ->
                                if (index > 0) Spacer(Modifier.height(6.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        BasicText(
                                            name,
                                            style = TextStyle(color = TextMain, fontSize = 12.sp, lineHeight = 16.6.sp)
                                        )
                                        BasicText(
                                            human(size),
                                            style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                                        )
                                    }
                                    ActionButton(
                                        "写回",
                                        Modifier,
                                        false,
                                        onClick = {
                                            pending = name
                                            writer.launch(arrayOf("*/*"))
                                        }
                                    )
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            BasicText(
                                "写回只覆盖文件数据，不动 super 的 metadata：新镜像必须不大于分区已分配空间，剩下部分写零。",
                                style = TextStyle(color = TextMuted.copy(alpha = 0.72f), fontSize = 9.sp, lineHeight = 14.sp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                BasicText(
                    "纯 Google GSI 只有 system.img：自动补文件会写入 fstab / 分区表 / cmdline / 最小 ramdisk，并从库内或 Root 提取可用的 boot.img；手动补文件可选你自己的 boot、vendor。缺少内核时启动会直接报错，不会黑屏。",
                    style = TextStyle(color = TextMuted.copy(alpha = 0.7f), fontSize = 10.sp, lineHeight = 16.sp)
                )
            }
        }
    }

    private fun inspect(app: OrtApp, image: SystemImage): String? {
        val dir = File(image.dir)
        val files = dir.walkTopDown().filter { it.isFile && it.length() > 0 }.toList()
        val plan = try {
            AndroidBootPlanner.plan(
                files, File(dir, "boot-check"),
                image.arch.contains("arm64") || image.arch.contains("aarch64"),
                PackageType.of(image.packageType)
            )
        } catch (e: BootImageException) {
            return e.message ?: "boot 头无法解析"
        } catch (e: Exception) {
            return "检查失败：${e.message ?: e.javaClass.simpleName}"
        } ?: return null
        val bootRel = plan.bootImage.relativeTo(dir).path
        val ok = plan.partitions.any { it.mountPoint == "/system" || it.mountPoint == "/vendor" }
        app.repo.upsert(image.copy(
            bootable = ok,
            bootDisk = bootRel,
            note = AndroidBootPlanner.summary(plan)
        ))
        return if (ok) "已规划：${AndroidBootPlanner.summary(plan)}\n${plan.notes.joinToString("\n")}" else "有 boot 但没有可挂载的 system/vendor"
    }

    private fun missingReason(image: SystemImage, hasBoot: Boolean, hasSystem: Boolean): String = when {
        !hasBoot && !hasSystem -> "缺少 boot.img 和 system.img：这不是可启动的系统包。"
        !hasBoot -> "缺少 boot.img：纯 GSI 需要宿主内核/ramdisk；可用 Root 从本机提取 boot 分区，或导入带 boot.img 的完整包。"
        !hasSystem -> "缺少 system.img：只有 boot 无法进入系统；请导入 system/vendor 分区。"
        else -> "条件已具备但仍未规划：boot 头或分区格式不受支持，见上方检查结果。"
    }
}
