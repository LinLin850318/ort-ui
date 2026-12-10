package com.ortui.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.layout.Scaffold
import com.itos.coui.topappbar.TopAppBar
import com.ortui.OrtApp
import com.ortui.data.DemoFactory
import com.ortui.model.ImageKind
import com.ortui.qemu.QemuLocator
import com.ortui.qemu.QemuVncActivity

/** 0 follows the system, 1 forces light, 2 forces dark. */
fun themeOf(mode: Int): Boolean? = when (mode) {
    1 -> false
    2 -> true
    else -> null
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("ort-ui", MODE_PRIVATE)
        setContent {
            var themeMode by rememberSaveable { mutableIntStateOf(prefs.getInt("theme-mode", 0)) }
            OrtTheme(darkTheme = themeOf(themeMode)) {
                val app = application as OrtApp
                var tabIndex by rememberSaveable { mutableIntStateOf(0) }
                var selectedProfileId by rememberSaveable { mutableStateOf<String?>(null) }
                val config by app.config.state.collectAsState()
                val tab = AppTab.entries[tabIndex.coerceIn(0, AppTab.entries.lastIndex)]
                val selectedProfile = config.profiles.firstOrNull { it.id == selectedProfileId }

                Box(Modifier.fillMaxSize().background(Ink)) {
                    OrtBackdrop()
                    Scaffold(
                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                        topBar = {
                            TopAppBar(
                                title = {
                                    Column {
                                        BasicText(
                                            text = tab.label,
                                            style = TextStyle(
                                                color = TextMain,
                                                fontSize = 24.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                letterSpacing = (-0.4).sp
                                            )
                                        )
                                        BasicText(
                                            text = tab.subtitle,
                                            style = TextStyle(
                                                color = TextMuted,
                                                fontSize = 10.sp,
                                                fontFamily = FontFamily.Monospace,
                                                letterSpacing = 0.8.sp
                                            )
                                        )
                                    }
                                },
                                actions = {
                                    StatusChip(
                                        text = "ONLINE",
                                        active = true
                                    )
                                }
                            )
                        },
                        bottomBar = {
                            LiquidDock(tab) { chosen -> tabIndex = chosen.ordinal }
                        }
                    ) { padding ->
                        AnimatedContent(
                            targetState = tab,
                            transitionSpec = {
                                (fadeIn(tween(260)) + slideInHorizontally(
                                    animationSpec = tween(320),
                                    initialOffsetX = { it / 10 }
                                )).togetherWith(fadeOut(tween(160)))
                            },
                            label = "page"
                        ) { current ->
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .padding(padding)
                            ) {
                                when (current) {
                                    AppTab.DEVICE -> DevicePage(
                                        caps = app.caps,
                                        config = config,
                                        themeMode = themeMode,
                                        onThemeMode = { mode ->
                                            themeMode = mode
                                            prefs.edit().putInt("theme-mode", mode).apply()
                                        },
                                        selected = selectedProfile,
                                        onSelect = { selectedProfileId = it.id },
                                        onStart = { profile ->
                                            app.console.start(
                                                DemoFactory.ensureDemo(app.repo, app.caps.primaryAbi),
                                                profile
                                            )
                                            tabIndex = AppTab.CONSOLE.ordinal
                                        }
                                    )
                                    AppTab.IOS -> IosPage()
                                    AppTab.LIBRARY -> LibraryPage(
                                        app,
                                        onStart = { image ->
                                            if (image.kind != ImageKind.DEMO && QemuLocator.hasAny(this@MainActivity)) {
                                                QemuVncActivity.open(this@MainActivity, image.id)
                                            } else {
                                                app.console.start(image, selectedProfile)
                                                tabIndex = AppTab.CONSOLE.ordinal
                                            }
                                        },
                                        onDetails = { image -> BootActivity.open(this@MainActivity, image.id) }
                                    )
                                    AppTab.IMPORT -> ImportPage(app) {
                                        tabIndex = AppTab.CONSOLE.ordinal
                                    }
                                    AppTab.SUPPORT -> SupportPage(config)
                                    AppTab.CONSOLE -> ConsolePage(app)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
