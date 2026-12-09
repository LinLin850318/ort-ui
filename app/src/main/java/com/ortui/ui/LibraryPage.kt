package com.ortui.ui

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.itos.coui.button.Button
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.dialog.CouiDialogAction
import com.itos.coui.dialog.Dialog
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Group
import com.itos.coui.layout.Item
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.ortui.OrtApp
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage
import com.ortui.model.human

@Composable
fun LibraryPage(app: OrtApp, onStart: (SystemImage) -> Unit) {
    val images by app.repo.images.collectAsState()
    var pendingDelete by remember { mutableStateOf<SystemImage?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        if (images.isEmpty()) {
            Group(title = "系统库") {
                Item(summary = { Text(text = "导入系统镜像后会出现在这里", kind = CouiTextKind.ItemSummary) }) {
                    Text(text = "暂无镜像", kind = CouiTextKind.ItemTitle)
                }
            }
        }
        images.forEach { image ->
            Group(
                title = image.name,
                footer = image.verifySummary.ifBlank { image.note }
            ) {
                Item(trailing = { Text(text = image.kind.label, kind = CouiTextKind.ItemValue) }) {
                    Text(text = "类型", kind = CouiTextKind.ItemTitle)
                }
                Divider()
                Item(trailing = { Text(text = human(image.sizeBytes), kind = CouiTextKind.ItemValue) }) {
                    Text(text = "大小", kind = CouiTextKind.ItemTitle)
                }
                Divider()
                Item(trailing = { Text(text = image.arch, kind = CouiTextKind.ItemValue) }) {
                    Text(text = "架构", kind = CouiTextKind.ItemTitle)
                }
                Divider()
                Item(
                    summary = {
                        Text(
                            text = image.sha256.take(24) + if (image.sha256.length > 24) "…" else "",
                            kind = CouiTextKind.ItemSummary
                        )
                    }
                ) {
                    Text(text = "SHA-256", kind = CouiTextKind.ItemTitle)
                }
                Divider()
                Item(summary = { Text(text = image.bootDisk.ifBlank { "无" }, kind = CouiTextKind.ItemSummary) }) {
                    Text(text = "可启动镜像", kind = CouiTextKind.ItemTitle)
                }
                if (image.kind == ImageKind.WINDOWS) {
                    Divider()
                    Item(trailing = { Text(text = "实验性", kind = CouiTextKind.ItemValue) }) {
                        Text(text = "纯 TCG 软件模拟，较慢", kind = CouiTextKind.ItemTitle)
                    }
                }
                if (image.matchedDevice.isNotBlank()) {
                    Divider()
                    Item(trailing = { Text(text = "匹配", kind = CouiTextKind.ItemValue) }) {
                        Text(text = image.matchedDevice, kind = CouiTextKind.ItemTitle)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp)) {
                    Button(
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                        text = "启动",
                        onClick = { onStart(image) },
                        style = CouiButtonStyle.Primary
                    )
                    Button(
                        modifier = Modifier.weight(1f),
                        text = "删除",
                        onClick = { pendingDelete = image },
                        style = CouiButtonStyle.Secondary
                    )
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
