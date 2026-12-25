// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.itos.coui.layout.Scaffold
import com.ortui.OrtApp
import com.ortui.ui.liquid.backdrop.backdrops.layerBackdrop
import com.ortui.ui.liquid.backdrop.backdrops.rememberLayerBackdrop

/** 0 跟随系统，1 强制浅色，2 强制深色。 */
fun themeOf(mode: Int): Boolean? = when (mode) {
    1 -> false
    2 -> true
    else -> null
}

/**
 * 四个页签，一屏一件事：
 * 终端（客机 shell）、系统（rootfs 管理）、宿主（设备直通）、兼容（自检与许可）。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("ort-ui", MODE_PRIVATE)
        setContent {
            var themeMode by rememberSaveable { mutableIntStateOf(prefs.getInt("theme-mode", 0)) }
            OrtTheme(darkTheme = themeOf(themeMode)) {
                val app = application as OrtApp
                var tabIndex by rememberSaveable { mutableIntStateOf(0) }
                val tab = AppTab.entries[tabIndex.coerceIn(0, AppTab.entries.lastIndex)]

                BackHandler(enabled = tabIndex != 0) { tabIndex = 0 }

                val backdrop = rememberLayerBackdrop()
                Box(Modifier.fillMaxSize().background(Ink)) {
                    OrtBackdrop()
                    Scaffold(
                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                        topBar = {
                            OrtTopBar(
                                title = "YouGuest",
                                subtitle = tab.subtitle.uppercase(),
                                tag = tab.code,
                                action = {
                                    ActionButton(
                                        text = if (themeMode == 2) "深色" else "浅色",
                                        primary = false,
                                        modifier = androidx.compose.ui.Modifier.height(34.dp)
                                    ) {
                                        themeMode = if (themeMode == 2) 1 else 2
                                        prefs.edit().putInt("theme-mode", themeMode).apply()
                                    }
                                }
                            )
                        },
                        bottomBar = {
                            OrtBottomBar(
                                selected = tab,
                                onSelect = { tabIndex = it.ordinal },
                                backdrop = backdrop,
                                modifier = Modifier
                            )
                        }
                    ) {
                        Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
                            AnimatedContent(
                                targetState = tab,
                                transitionSpec = { fadeIn() togetherWith fadeOut() },
                                label = "tab"
                            ) { current ->
                                Column(Modifier.fillMaxSize()) {
                                    when (current) {
                                        AppTab.DESKTOP -> DesktopPage(app)
                                        AppTab.APPS -> BoxPage(app) { _ ->
                                            // 打开哪个容器的画面：DesktopRuntime 记端口，桌面页照它连。
                                            tabIndex = AppTab.DESKTOP.ordinal
                                        }
                                        AppTab.TERMINAL -> TerminalPage(app)
                                        AppTab.SYSTEMS -> RootfsPage(app)
                                        AppTab.HOST -> HostPage(app)
                                        AppTab.SUPPORT -> SupportPage(app)
                                    }
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从别处回来，rootfs 可能多了一套，重新读一次索引（很便宜）。
        (application as OrtApp).rootfs.reload()
    }
}
