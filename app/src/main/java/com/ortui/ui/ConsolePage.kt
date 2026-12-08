package com.ortui.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.itos.coui.button.Button
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Group
import com.itos.coui.layout.Item
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme
import com.ortui.OrtApp

@Composable
fun ConsolePage(app: OrtApp) {
    val context = LocalContext.current
    val state by app.console.state.collectAsState()
    val listState = rememberLazyListState()
    val colors = CouiTheme.colorScheme

    LaunchedEffect(state.lines.size) {
        if (state.lines.isNotEmpty()) listState.scrollToItem(state.lines.lastIndex)
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(bottom = 24.dp)
    ) {
        Group(title = "控制台", footer = "QEMU 不可用时自动使用演示引擎，日志会明确标注模拟输出。") {
            Item(summary = { Text(text = state.subtitle, kind = CouiTextKind.ItemSummary) }) {
                Text(text = state.title, kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = {
                StatusDot(ok = !state.running, label = if (state.running) "运行中" else "空闲")
            }) {
                Text(text = "状态", kind = CouiTextKind.ItemTitle)
            }
            Divider()
            Item(trailing = {
                Text(
                    text = if (state.simulated) "模拟输出" else "QEMU",
                    kind = CouiTextKind.ItemValue,
                    color = if (state.simulated) colors.onSurfaceVariant else colors.accent
                )
            }) {
                Text(text = "输出类型", kind = CouiTextKind.ItemTitle)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp)) {
                Button(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    text = if (state.running) "停止" else "重新启动",
                    enabled = if (state.running) true else state.canRestart,
                    onClick = { if (state.running) app.console.stop() else app.console.restart() },
                    style = if (state.running) CouiButtonStyle.Secondary else CouiButtonStyle.Primary
                )
                Button(
                    modifier = Modifier.weight(1f),
                    text = "复制命令",
                    enabled = state.command.isNotBlank(),
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("qemu", state.command))
                    },
                    style = CouiButtonStyle.Secondary
                )
            }
        }

        Group(title = "输出（${state.lines.size} 行）") {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                items(state.lines) { line ->
                    LogLine(line)
                }
            }
        }
    }
}
