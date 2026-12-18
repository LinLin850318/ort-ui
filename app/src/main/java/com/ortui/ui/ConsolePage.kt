// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import com.ortui.OrtApp

@Composable
fun ConsolePage(app: OrtApp, onClose: () -> Unit = {}) {
    val context = LocalContext.current
    val state by app.console.state.collectAsState()
    val listState = rememberLazyListState()

    LaunchedEffect(state.lines.size) {
        if (state.lines.isNotEmpty()) listState.scrollToItem(state.lines.lastIndex)
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BasicText(
                    state.title,
                    style = TextStyle(color = TextMain, fontSize = 16.sp, lineHeight = 22.1.sp, fontWeight = FontWeight.SemiBold)
                )
                BasicText(
                    state.subtitle,
                    style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
                )
            }
            StatusChip(
                if (state.running) "RUN" else "IDLE",
                active = state.running,
                warn = false
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusChip(if (state.simulated) "SIM" else "QEMU", active = !state.simulated, warn = state.simulated)
            StatusChip("${state.lines.size} LINES", active = true)
        }
        Spacer(Modifier.height(10.dp))

        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(22.dp))
                .background(Brush.verticalGradient(listOf(Color(0xFF0B0F12), Color(0xFF060809))))
                .border(1.dp, Jade.copy(alpha = 0.12f), RoundedCornerShape(22.dp))
        ) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        "TTY0 / ORT",
                        style = TextStyle(color = Jade.copy(alpha = 0.8f), fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                    )
                    Spacer(Modifier.weight(1f))
                    BasicText(
                        if (state.running) "● REC" else "○ PAUSED",
                        style = TextStyle(color = if (state.running) Color(0xFFFF8A65) else TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace)
                    )
                }
                Spacer(Modifier.height(8.dp))
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(state.lines) { line ->
                        TerminalLine(
                            line,
                            when {
                                line.contains("失败", true) || line.contains("ERROR", true) -> Color(0xFFFFB86B)
                                line.startsWith("[ort]") -> Jade.copy(alpha = 0.9f)
                                else -> TextMuted
                            }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(
                text = if (state.running) "停止" else "重启",
                modifier = Modifier.weight(1f),
                primary = !state.running,
                enabled = state.running || state.canRestart,
                onClick = { if (state.running) app.console.stop() else app.console.restart() }
            )
            ActionButton(
                text = "复制命令",
                modifier = Modifier.weight(1f),
                primary = false,
                enabled = state.command.isNotBlank(),
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("qemu", state.command))
                }
            )
        }
    }
}
