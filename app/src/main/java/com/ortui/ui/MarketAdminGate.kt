// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.itos.coui.textfield.TextField
import com.ortui.data.MarketAdmin

/**
 * The long press on the market's title asks the page to open its password dialog. A tiny
 * holder keeps the top bar (which draws the title) and the page (which owns the form) apart
 * without threading a callback through every screen.
 */
object MarketAdminGate {
    var requested by mutableStateOf(false)
        private set

    fun request() {
        requested = true
    }

    fun consume() {
        requested = false
    }
}

@Composable
fun PasswordDialog(onDismiss: () -> Unit, onOk: (String) -> Unit, error: String = "") {
    var value by remember { mutableStateOf("") }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .clip(RoundedCornerShape(24.dp))
                .background(Color(0xFF101826))
                .padding(22.dp)
        ) {
            BasicText(
                "开发者密码",
                style = TextStyle(color = TextMain, fontSize = 19.sp, lineHeight = 26.2.sp, fontWeight = FontWeight.SemiBold)
            )
            Spacer(Modifier.height(6.dp))
            BasicText(
                "输入后可录入系统条目；密码只在本机比对。",
                style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
            )
            Spacer(Modifier.height(14.dp))
            androidx.compose.foundation.layout.Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF182231))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                TextField(
                    value = value,
                    onValueChange = { value = it },
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (error.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                BasicText(
                    error,
                    style = TextStyle(color = Color(0xFFFF8A80), fontSize = 11.sp, lineHeight = 15.2.sp)
                )
            }
            Spacer(Modifier.height(16.dp))
            ActionButton(
                text = "确认",
                modifier = Modifier.fillMaxWidth(),
                enabled = value.isNotBlank()
            ) { onOk(value) }
            Spacer(Modifier.height(8.dp))
            ActionButton(
                text = "取消",
                modifier = Modifier.fillMaxWidth(),
                primary = false
            ) { onDismiss() }
        }
    }
}