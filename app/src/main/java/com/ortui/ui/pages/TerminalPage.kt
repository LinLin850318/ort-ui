// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui.pages

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.native.ShellSession
import com.ortui.ui.LocalSnack
import com.ortui.ui.kit.GhostButton
import com.ortui.ui.kit.Panel
import com.ortui.ui.kit.PrimaryButton
import com.ortui.ui.kit.SectionTitle

/**
 * 终端页：客机就是一条 shell。
 *
 * 输出用 LazyColumn 而不是一次性 Column——编内核那种刷屏，用 Column 会一路把
 * 组合树撑爆，这也是上一版"越用越卡、点不动"的一个原因。
 */
@Composable
fun TerminalPage(app: OrtApp) {
    val snack = LocalSnack.current
    val scope = rememberCoroutineScope()
    val entries by app.rootfs.entries.collectAsState()
    val session by app.session.collectAsState()
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }

    val lines = session?.lines?.collectAsState()?.value.orEmpty()
    val running = session?.running?.collectAsState()?.value == true
    val ready = session?.ready?.collectAsState()?.value == true
    val cwd = session?.cwd?.collectAsState()?.value ?: "/root"

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.animateScrollToItem((lines.size - 1).coerceAtLeast(0))
    }

    fun send() {
        val text = input.trim()
        if (text.isEmpty()) return
        val s = session ?: run {
            snack("先启动一条会话")
            return
        }
        s.send(text)
        input = ""
    }

    // 底部 88dp 给浮起的胶囊底栏让位：底栏是 overlay，不占布局，输入行会被它压住。
    Column(Modifier.fillMaxSize().imePadding().padding(bottom = 88.dp)) {
        // 顶部状态条
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        !running -> "未启动"
                        !ready -> "正在起来…"
                        else -> "已连接"
                    },
                    style = TextStyle(
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                )
                Text(
                    cwd,
                    style = TextStyle(
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            }
            if (!running) {
                PrimaryButton("启动", enabled = entries.isNotEmpty()) {
                    entries.firstOrNull()?.let { app.startGuest(java.io.File(it.dir)) }
                    snack(if (entries.isEmpty()) "先到「系统」页装一套系统" else "会话启动中")
                }
            } else {
                GhostButton("重启") {
                    entries.firstOrNull()?.let { app.startGuest(java.io.File(it.dir)) }
                }
                Spacer(Modifier.width(8.dp))
                GhostButton("停") {
                    app.stopGuest()
                    snack("会话已停止")
                }
            }
        }

        // 输出区
        Surface(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                if (lines.isEmpty()) {
                    item {
                        Text(
                            "点「启动」开一条会话；这里敲的东西在客机里原生跑，没有虚拟机、没有开机等待。",
                            style = TextStyle(
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                    }
                }
                items(lines.size) { index ->
                    val line = lines[index]
                    Text(
                        when (line.kind) {
                            ShellSession.Kind.CMD -> "❯ ${line.text}"
                            ShellSession.Kind.NOTE -> "· ${line.text}"
                            else -> line.text
                        },
                        style = TextStyle(
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            fontFamily = FontFamily.Monospace,
                            color = when (line.kind) {
                                ShellSession.Kind.CMD -> MaterialTheme.colorScheme.primary
                                ShellSession.Kind.NOTE -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.onSurface
                            }
                        )
                    )
                }
            }
        }

        // 快捷命令
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                "yg-desktop status",
                "yg-desktop install",
                "yg-wine status",
                "df -h /",
                "free -m",
                "uname -a"
            ).forEach { cmd ->
                Surface(
                    onClick = { session?.send(cmd) ?: snack("先启动会话") },
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        cmd,
                        Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        style = TextStyle(
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                }
            }
        }

        // 输入行
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("输入命令", fontSize = 13.sp) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                textStyle = TextStyle(fontSize = 13.sp, fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() })
            )
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = { send() }) {
                Icon(
                    Icons.Rounded.Send,
                    contentDescription = "发送",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
