// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.native.ShellSession
import kotlinx.coroutines.launch

/**
 * 终端页：客机就是一条 shell，敲进去的东西在本机 arm64 上原生跑。
 *
 * 没有 VNC、没有帧缓冲、没有开机等待——点一下就是提示符，这是不用 QEMU 换来的最直接好处。
 */
@Composable
fun TerminalPage(app: OrtApp) {
    val context = LocalContext.current
    val entries by app.rootfs.entries.collectAsState()
    val session by app.session.collectAsState()
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }

    val active = session
    val running = active?.running?.collectAsState()?.value == true
    val ready = running && (active?.ready?.collectAsState()?.value == true)
    val lines = active?.lines?.collectAsState()?.value.orEmpty()
    val cwd = active?.cwd?.collectAsState()?.value ?: "/root"
    val scroll = rememberScrollState()

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) scroll.animateScrollTo(scroll.maxValue)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        if (entries.isEmpty()) {
            Column(Modifier.padding(16.dp)) {
                SectionLabel("还没有用户空间", "EMPTY")
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth()) {
                        BasicText(
                            "装一套内置的 Alpine Linux（3.9 MB，解包约 8 MB），就能在这里直接跑 sh、apk、python、gcc、nginx。要 Ubuntu / Deepin / openKylin / Arch 去「系统」页。",
                            style = TextStyle(color = TextMuted, fontSize = 12.sp, lineHeight = 18.sp)
                        )
                        Spacer(Modifier.height(10.dp))
                        ActionButton("安装内置 Alpine", Modifier.fillMaxWidth(), primary = true) {
                            scope.launch {
                                app.rootfs.installBuiltin()
                                entries.firstOrNull()?.let { entry ->
                                    app.startGuest(java.io.File(entry.dir))
                                }
                            }
                        }
                    }
                }
            }
            return@Column
        }

        // 输出区
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(androidx.compose.ui.graphics.Color(0xFF070B10))
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(10.dp)
            ) {
                if (lines.isEmpty()) {
                    BasicText(
                        "点下面的「启动」开一条会话。",
                        style = TextStyle(color = TextMuted, fontSize = 12.sp)
                    )
                }
                lines.forEach { line ->
                    BasicText(
                        when (line.kind) {
                            ShellSession.Kind.CMD -> "❯ ${line.text}"
                            ShellSession.Kind.NOTE -> "· ${line.text}"
                            else -> line.text
                        },
                        style = TextStyle(
                            color = when (line.kind) {
                                ShellSession.Kind.CMD -> Jade
                                ShellSession.Kind.NOTE -> TextMuted
                                else -> androidx.compose.ui.graphics.Color(0xFFD7E2EC)
                            },
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 17.sp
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
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "uname -a" to "系统",
                "df -h /" to "空间",
                "apk update" to "更新源",
                "apk add nano" to "装编辑器",
                "apk add python3" to "装 Python",
                "apk add gcc musl-dev" to "装编译器",
                "free -m" to "内存",
                "ifconfig || ip a" to "网络"
            ).forEach { (cmd, label) ->
                QuickChip(label) { if (ready) active?.send(cmd) }
            }
            QuickChip("中断") { active?.interrupt() }
            QuickChip("清屏") { active?.clear() }
            QuickChip("重启 shell") {
                app.stopGuest()
                entries.firstOrNull()?.let { app.startGuest(java.io.File(it.dir)) }
            }
        }

        // 输入行
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(
                (active?.lastExit?.collectAsState()?.value?.let { if (it == 0) "✓" else "✗$it" } ?: "") +
                    " " + cwd.takeLast(12),
                style = TextStyle(color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
            )
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(InkRaised)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                if (input.isEmpty()) {
                    BasicText(
                        when {
                            ready -> "输入命令，回车执行"
                            running -> "shell 正在起来…"
                            else -> "会话未启动，点右边启动"
                        },
                        style = TextStyle(color = TextMuted, fontSize = 12.sp)
                    )
                }
                BasicTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    cursorBrush = SolidColor(Jade),
                    textStyle = TextStyle(
                        color = TextMain, fontSize = 13.sp, fontFamily = FontFamily.Monospace
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(Modifier.width(8.dp))
            ActionButton(
                text = when {
                    ready -> "执行"
                    running -> "启动中"
                    else -> "启动"
                },
                modifier = Modifier.height(42.dp),
                primary = true
            ) {
                if (!running) {
                    entries.firstOrNull()?.let { entry ->
                        app.startGuest(java.io.File(entry.dir))
                    }
                } else if (ready && input.isNotBlank()) {
                    active?.send(input)
                    input = ""
                }
            }
        }
    }
}

@Composable
private fun QuickChip(label: String, onClick: () -> Unit) {
    BasicText(
        label,
        style = TextStyle(color = TextMain, fontSize = 11.sp),
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(InkRaised)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    )
}
