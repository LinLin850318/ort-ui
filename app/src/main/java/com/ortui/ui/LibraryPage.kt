// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.dialog.CouiDialogAction
import com.itos.coui.dialog.Dialog
import com.ortui.OrtApp
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage
import com.ortui.model.human

@Composable
fun LibraryPage(
    app: OrtApp,
    onStart: (SystemImage) -> Unit,
    onDetails: (SystemImage) -> Unit,
    onMarket: () -> Unit = {},
    onManage: () -> Unit = {}
) {
    val images by app.repo.images.collectAsState()
    var pendingDelete by remember { mutableStateOf<SystemImage?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .padding(bottom = 18.dp)
    ) {
        SectionLabel("镜像", "${images.size} ITEMS")
        ActionButton(
            text = "ROM 市场 · 索引与官方来源",
            modifier = Modifier.fillMaxWidth(),
            primary = false,
            onClick = onMarket
        )
        Spacer(Modifier.height(8.dp))
        ActionButton(
            text = "虚拟机管理 · 备份 / 复制 / 重装 / 精简",
            modifier = Modifier.fillMaxWidth(),
            primary = false,
            onClick = onManage
        )
        Spacer(Modifier.height(12.dp))
        if (images.isEmpty()) {
            GlassPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(vertical = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    BasicText(
                        "LIB / 000",
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 15.2.sp, fontFamily = FontFamily.Monospace, letterSpacing = 1.2.sp)
                    )
                    Spacer(Modifier.height(8.dp))
                    BasicText(
                        "还没有系统镜像",
                        style = TextStyle(color = TextMain, fontSize = 16.sp, lineHeight = 22.1.sp, fontWeight = FontWeight.Medium)
                    )
                    Spacer(Modifier.height(4.dp))
                    BasicText(
                        "从「导入」页选择安装包",
                        style = TextStyle(color = TextMuted, fontSize = 11.sp, lineHeight = 15.2.sp)
                    )
                }
            }
        }

        images.forEachIndexed { index, image ->
            if (index > 0) Spacer(Modifier.height(10.dp))
            GlassPanel(
                Modifier.fillMaxWidth(),
                accent = if (image.bootable) Jade else TextMuted
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (image.bootable) Jade.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.05f))
                                .border(1.dp, if (image.bootable) Jade.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            BasicText(
                                image.kind.badge,
                                style = TextStyle(
                                    color = if (image.bootable) Jade else TextMuted,
                                    fontSize = 14.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold
                                )
                            )
                        }
                        Spacer(Modifier.size(10.dp))
                        Column(Modifier.weight(1f)) {
                            BasicText(
                                image.name,
                                style = TextStyle(color = TextMain, fontSize = 15.sp, lineHeight = 20.7.sp, fontWeight = FontWeight.SemiBold),
                                maxLines = 1
                            )
                            BasicText(
                                "${image.kind.label} · ${human(image.sizeBytes)}",
                                style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                            )
                        }
                        StatusChip(
                            if (image.bootable) "BOOT" else "READ",
                            active = image.bootable,
                            warn = false
                        )
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetaPill("ARCH", image.arch.ifBlank { "*" })
                        MetaPill("BOOT", image.bootDisk.ifBlank { "-" }.substringAfterLast('/'))
                        if (image.matchedDevice.isNotBlank()) MetaPill("DEV", image.matchedDevice)
                    }

                    if (image.kind == ImageKind.WINDOWS) {
                        Spacer(Modifier.height(8.dp))
                        BasicText(
                            "Windows：纯 TCG 软件模拟，较慢（实验性）",
                            style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionButton(
                            text = if (image.bootable) "启动" else "检查启动条件",
                            modifier = Modifier.weight(1f),
                            enabled = true,
                            onClick = { if (image.bootable) onStart(image) else onDetails(image) }
                        )
                        ActionButton(
                            text = "删除",
                            modifier = Modifier.weight(0.6f),
                            primary = false,
                            onClick = { pendingDelete = image }
                        )
                    }
                }
            }
        }
    }

    pendingDelete?.let { image ->
        Dialog(
            onDismissRequest = { pendingDelete = null },
            confirmAction = CouiDialogAction(text = "删除", onClick = {
                app.repo.remove(image)
                pendingDelete = null
            }),
            dismissAction = CouiDialogAction(text = "取消", onClick = { pendingDelete = null }),
            title = "删除 ${image.name}？",
            message = "会同时删除已解包的文件，无法恢复。"
        )
    }
}

@Composable
private fun MetaPill(key: String, value: String) {
    Row(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.035f))
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BasicText(
            "$key ",
            style = TextStyle(color = TextMuted.copy(alpha = 0.65f), fontSize = 8.sp, lineHeight = 11.0.sp, fontFamily = FontFamily.Monospace)
        )
        BasicText(
            value,
            style = TextStyle(
                color = TextMain.copy(alpha = 0.84f),
                fontSize = 8.sp,
                fontFamily = FontFamily.Monospace
            )
        )
    }
}
