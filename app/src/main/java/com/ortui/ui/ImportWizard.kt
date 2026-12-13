package com.ortui.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.data.ImportCenter
import com.ortui.data.ImportPartitions
import com.ortui.model.human

/**
 * 导入向导：选包 → 选分区 → 解包 → 完成。
 * 所有状态来自 [ImportCenter]，所以切页面、回桌面都不会打断解包。
 */
@Composable
fun ImportWizard(app: OrtApp, onOpenLibrary: () -> Unit) {
    val context = LocalContext.current
    val st by ImportCenter.state.collectAsState()
    val config by app.config.state.collectAsState()

    val pickRom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ImportCenter.prepare(context, app.repo, uri, config.profiles)
    }

    val step = when (st.stage) {
        ImportCenter.Stage.IDLE -> 0
        ImportCenter.Stage.PREPARING -> 0
        ImportCenter.Stage.READY -> 1
        ImportCenter.Stage.RUNNING -> 2
        ImportCenter.Stage.DONE, ImportCenter.Stage.FAILED -> 3
    }

    GlassPanel(Modifier.fillMaxWidth(), accent = Jade) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    "导入系统",
                    style = TextStyle(color = TextMain, fontSize = 17.sp, lineHeight = 23.4.sp, fontWeight = FontWeight.SemiBold)
                )
                Spacer(Modifier.weight(1f))
                BasicText(
                    st.prepared?.pkg?.type?.label ?: "ZIP · IMG · TAR · ISO",
                    style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("选包", "分区", "解包", "完成").forEachIndexed { index, label ->
                    val active = index <= step
                    Box(
                        Modifier
                            .weight(1f)
                            .height(26.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (active) Jade.copy(alpha = 0.16f) else InkCard.copy(alpha = 0.5f))
                            .border(
                                1.dp,
                                if (active) Jade.copy(alpha = 0.34f) else InkLine,
                                RoundedCornerShape(9.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        BasicText(
                            "${index + 1} $label",
                            style = TextStyle(
                                color = if (active) Jade else TextMuted,
                                fontSize = 9.sp,
                                lineHeight = 12.4.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))

            when (st.stage) {
                ImportCenter.Stage.IDLE -> {
                    BasicText(
                        "选一个系统包，先只做体检，不解一个字节；体检完你自己决定解哪些分区。",
                        style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.6.sp)
                    )
                    Spacer(Modifier.height(12.dp))
                    ActionButton("选择文件", Modifier.fillMaxWidth()) { pickRom.launch(arrayOf("*/*")) }
                    if (st.message.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        BasicText(
                            st.message,
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 13.4.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                }

                ImportCenter.Stage.PREPARING -> {
                    Row {
                        BasicText(
                            "${st.pct}%",
                            style = TextStyle(color = Jade, fontSize = 16.sp, lineHeight = 22.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                        )
                        Spacer(Modifier.weight(1f))
                        BasicText(
                            st.message,
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace),
                            modifier = Modifier.weight(2f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OrtProgressBar(st.pct)
                    Spacer(Modifier.height(10.dp))
                    ActionButton("取消", Modifier.fillMaxWidth(), primary = false) { ImportCenter.cancel() }
                }

                ImportCenter.Stage.READY -> {
                    val prepared = st.prepared
                    if (prepared != null) {
                        val need = prepared.pkg.estimatedUnpacked
                        BasicText(
                            "${prepared.display} · " + (if (need > 0) "预计解出 ${human(need)}" else "体积未知") +
                                " · " + (prepared.match?.summary ?: "未匹配机型"),
                            style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 13.4.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    if (st.choices.isEmpty()) {
                        BasicText(
                            "这个包没有可勾选的分区清单（多半是 payload / 整盘镜像），按包内默认集解包。",
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 15.6.sp)
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BasicText(
                                "分区 · ${st.choices.count { it.selected }}/${st.choices.size}",
                                style = TextStyle(color = TextMain, fontSize = 12.sp, lineHeight = 16.6.sp, fontWeight = FontWeight.Medium)
                            )
                            Spacer(Modifier.weight(1f))
                            BasicText(
                                "全选",
                                style = TextStyle(color = Jade, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .clickable { ImportCenter.selectAll(true) }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                            BasicText(
                                "全不选",
                                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .clickable { ImportCenter.selectAll(false) }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Column(Modifier.heightIn(max = 232.dp).verticalScroll(rememberScrollState())) {
                            st.choices.forEach { choice ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { ImportCenter.toggle(choice.key) }
                                        .padding(horizontal = 6.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        Modifier
                                            .size(16.dp)
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(if (choice.selected) Jade.copy(alpha = 0.22f) else Color.Transparent)
                                            .border(
                                                1.dp,
                                                if (choice.selected) Jade.copy(alpha = 0.6f) else InkLine,
                                                RoundedCornerShape(5.dp)
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (choice.selected) BasicText(
                                            "✓",
                                            style = TextStyle(color = Jade, fontSize = 9.sp, lineHeight = 10.sp)
                                        )
                                    }
                                    Spacer(Modifier.size(9.dp))
                                    BasicText(
                                        choice.label,
                                        style = TextStyle(
                                            color = if (choice.selected) TextMain else TextMuted,
                                            fontSize = 11.sp,
                                            lineHeight = 15.2.sp,
                                            fontFamily = FontFamily.Monospace
                                        ),
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (choice.critical) TagLine("启动必需", Jade)
                                    if (choice.optional) TagLine("可跳过", TextMuted)
                                    Spacer(Modifier.size(6.dp))
                                    BasicText(
                                        choice.sizeLabel,
                                        style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                                    )
                                }
                            }
                        }
                        ImportPartitions.guard(st.choices)?.let { warning ->
                            Spacer(Modifier.height(6.dp))
                            BasicText(
                                warning,
                                style = TextStyle(color = Color(0xFFD98324), fontSize = 9.sp, lineHeight = 13.4.sp, fontFamily = FontFamily.Monospace)
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    ActionButton("开始导入", Modifier.fillMaxWidth()) {
                        ImportCenter.start(context, app.repo)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionButton("换一个包", Modifier.weight(1f), primary = false) {
                            ImportCenter.reset()
                            pickRom.launch(arrayOf("*/*"))
                        }
                        ActionButton("放弃", Modifier.weight(1f), primary = false) { ImportCenter.reset() }
                    }
                }

                ImportCenter.Stage.RUNNING -> {
                    Row {
                        BasicText(
                            "${st.pct}%",
                            style = TextStyle(color = Jade, fontSize = 18.sp, lineHeight = 24.8.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                        )
                        Spacer(Modifier.weight(1f))
                        BasicText(
                            "${(System.currentTimeMillis() - st.startedAt) / 1000}s",
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OrtProgressBar(st.pct)
                    Spacer(Modifier.height(8.dp))
                    BasicText(
                        st.message,
                        style = TextStyle(color = TextMain, fontSize = 11.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace)
                    )
                    Spacer(Modifier.height(6.dp))
                    BasicText(
                        "解包在后台继续：切到设备、系统、系统库都不影响，回来还是这个进度。",
                        style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 13.4.sp)
                    )
                    Spacer(Modifier.height(10.dp))
                    ActionButton("取消导入", Modifier.fillMaxWidth(), primary = false) { ImportCenter.cancel() }
                }

                ImportCenter.Stage.DONE -> {
                    val image = st.image
                    BasicText(
                        image?.let { "已登记 ${it.name} · ${it.kind.label}" } ?: "导入完成",
                        style = TextStyle(color = Jade, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
                    )
                    Spacer(Modifier.height(6.dp))
                    BasicText(
                        image?.let {
                            "${human(it.sizeBytes)} · 启动镜像 ${it.bootDisk.ifBlank { "无" }} · ${it.matchedDevice.ifBlank { "未匹配机型" }}"
                        } ?: st.message,
                        style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 13.4.sp, fontFamily = FontFamily.Monospace)
                    )
                    Spacer(Modifier.height(12.dp))
                    ActionButton("去系统库启动", Modifier.fillMaxWidth()) {
                        onOpenLibrary()
                        ImportCenter.reset()
                    }
                    Spacer(Modifier.height(8.dp))
                    ActionButton("再导一个", Modifier.fillMaxWidth(), primary = false) {
                        ImportCenter.reset()
                        pickRom.launch(arrayOf("*/*"))
                    }
                }

                ImportCenter.Stage.FAILED -> {
                    BasicText(
                        st.message,
                        style = TextStyle(color = Color(0xFFD9534F), fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
                    )
                    Spacer(Modifier.height(6.dp))
                    BasicText(
                        st.error.orEmpty().ifBlank { "未知原因" },
                        style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 14.8.sp, fontFamily = FontFamily.Monospace)
                    )
                    Spacer(Modifier.height(12.dp))
                    ActionButton("重选文件", Modifier.fillMaxWidth()) {
                        ImportCenter.reset()
                        pickRom.launch(arrayOf("*/*"))
                    }
                }
            }
        }
    }
}

@Composable
private fun TagLine(text: String, color: Color) {
    Box(
        Modifier
            .padding(end = 4.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 5.dp, vertical = 2.dp)
    ) {
        BasicText(text, style = TextStyle(color = color, fontSize = 8.sp, lineHeight = 10.sp, fontFamily = FontFamily.Monospace))
    }
}
/**
 * 全局导入胶囊：解包在后台跑的时候，任何页面底部都能看到进度，
 * 点一下回到导入页。没有任务时不占位。
 */
@Composable
fun ImportBanner(onOpenImport: () -> Unit) {
    val st by ImportCenter.state.collectAsState()
    if (!st.busy) return
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        Row(
            Modifier
                .padding(bottom = 10.dp)
                .fillMaxWidth(0.92f)
                .clip(RoundedCornerShape(16.dp))
                .background(InkRaised.copy(alpha = 0.96f))
                .border(1.dp, Jade.copy(alpha = 0.28f), RoundedCornerShape(16.dp))
                .clickable { onOpenImport() }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(
                if (st.running) "${st.pct}%" else "…",
                style = TextStyle(color = Jade, fontSize = 13.sp, lineHeight = 18.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
            )
            Spacer(Modifier.size(10.dp))
            Column(Modifier.weight(1f)) {
                BasicText(
                    if (st.running) "后台解包中" else "体检安装包",
                    style = TextStyle(color = TextMain, fontSize = 11.sp, lineHeight = 15.2.sp, fontWeight = FontWeight.Medium)
                )
                BasicText(
                    st.message.ifBlank { "切页面不中断" },
                    style = TextStyle(color = TextMuted, fontSize = 8.sp, lineHeight = 11.sp, fontFamily = FontFamily.Monospace),
                    maxLines = 1
                )
            }
            BasicText(
                "查看",
                style = TextStyle(color = Jade, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
            )
        }
    }
}
