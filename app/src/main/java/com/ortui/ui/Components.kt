package com.ortui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme

enum class AppTab(val label: String, val glyph: String) {
    DEVICE("设备", "◈"),
    IOS("iOS", "◉"),
    LIBRARY("系统库", "▤"),
    IMPORT("导入", "⇩"),
    SUPPORT("兼容性", "◎"),
    CONSOLE("控制台", "▶")
}

/**
 * 自绘底栏：COUI 的 NavigationBar 只在 API 34+ 可用，这里用基础 Compose 组件，
 * 保证 API 31-33 上也安全降级。
 */
@Composable
fun TabBar(selected: AppTab, onSelect: (AppTab) -> Unit) {
    val colors = CouiTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(colors.background).navigationBarsPadding()) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.outlineVariant))
        Row(Modifier.fillMaxWidth().height(58.dp)) {
            AppTab.entries.forEach { tab ->
                val active = tab == selected
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable { onSelect(tab) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = tab.glyph,
                        kind = CouiTextKind.ItemTitle,
                        color = if (active) colors.accent else colors.onSurfaceVariant
                    )
                    Text(
                        text = tab.label,
                        kind = CouiTextKind.GroupFooter,
                        color = if (active) colors.accent else colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
fun ThinProgress(progress: Int) {
    val colors = CouiTheme.colorScheme
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp)
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(colors.outlineVariant)
    ) {
        Box(
            Modifier
                .fillMaxWidth((progress.coerceIn(0, 100)) / 100f)
                .fillMaxHeight()
                .background(colors.accent)
        )
    }
}

@Composable
fun LogLine(text: String, color: Color = CouiTheme.colorScheme.onSurfaceVariant) {
    BasicText(
        text = text,
        style = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = color
        )
    )
}

@Composable
fun StatusDot(ok: Boolean, label: String) {
    val colors = CouiTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(7.dp).clip(RoundedCornerShape(4.dp)).background(if (ok) colors.accent else colors.onSurfaceVariant))
        Text(text = label, kind = CouiTextKind.ItemValue, color = if (ok) colors.accent else colors.onSurfaceVariant)
    }
}
