package com.ortui.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.itos.coui.button.Button
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.layout.Group
import com.itos.coui.layout.Item
import com.itos.coui.layout.Scaffold
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiColorScheme
import com.itos.coui.theme.CouiTheme
import com.itos.coui.topappbar.TopAppBar
import com.ortui.OrtApp

/**
 * 阶段 A 的最小 Compose 页面：验证 AGP 9 + 内置 Kotlin + COUI 工具链。
 * 后续阶段会把设备、系统库、导入、兼容性、控制台全部迁移到 Compose。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as OrtApp
        setContent {
            CouiTheme(darkTheme = true, colorScheme = OrtDarkScheme) {
                Scaffold(
                    topBar = {
                        TopAppBar(title = {
                            Text("OR-T UI", kind = CouiTextKind.TopBar)
                        })
                    },
                ) { padding ->
                    Column(
                        Modifier
                            .fillMaxSize()
                            .padding(padding)
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 24.dp)
                    ) {
                        Group(title = "设备") {
                            Item(summary = {
                                Text(
                                    "API ${app.caps.sdkInt} · ${app.caps.primaryAbi}",
                                    kind = CouiTextKind.ItemSummary
                                )
                            }) {
                                Text("当前设备", kind = CouiTextKind.ItemTitle)
                            }
                        }
                        Group(
                            title = "引擎",
                            footer = "阶段 A：工具链已升级到 AGP 9.1 / compileSdk 37.1 / targetSdk 37，界面迁移正在进行。"
                        ) {
                            Item(trailing = {
                                Text(
                                    if (app.caps.engineReady) "就绪" else "未安装",
                                    kind = CouiTextKind.ItemValue
                                )
                            }) {
                                Text("QEMU 引擎", kind = CouiTextKind.ItemTitle)
                            }
                        }
                        Button(
                            modifier = Modifier
                                .padding(horizontal = 32.dp, vertical = 16.dp)
                                .fillMaxWidth(),
                            onClick = {},
                            style = CouiButtonStyle.Primary,
                        ) {
                            Text("开始演示", kind = CouiTextKind.Button)
                        }
                    }
                }
            }
        }
    }

    /** 迁移期间保留给旧 XML 页面的入口，阶段 B 会随页面一起重写。 */
    fun openImport(pick: Boolean) = Unit

    fun openLibrary() = Unit
}

private val OrtDarkScheme = CouiColorScheme(
    accent = Color(0xFF3DE8B0),
    onAccent = Color(0xFF04140E),
    surface = Color(0xFF0E1721),
    container = Color(0xFF16232F),
    onSurface = Color(0xFFEAF2F8),
    onSurfaceVariant = Color(0xFF8A9AAB),
    outlineVariant = Color(0xFF1E2E3C),
    accentOnSurface = Color(0xFF3DE8B0),
    background = Color(0xFF060A0F),
    card = Color(0xFF0E1721),
)
