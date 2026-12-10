package com.ortui.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.navigationBarsPadding
import com.ortui.ui.liquid.backdrop.backdrops.layerBackdrop
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
                // The console is the page a launch opens, not a tab: back returns to the tab.
                var consoleOpen by rememberSaveable { mutableStateOf(false) }
                val config by app.config.state.collectAsState()
                val console by app.console.state.collectAsState()
                val tab = AppTab.entries[tabIndex.coerceIn(0, AppTab.entries.lastIndex)]
                val selectedProfile = config.profiles.firstOrNull { it.id == selectedProfileId }

                BackHandler(enabled = consoleOpen) { consoleOpen = false }

                val dockBackdrop = com.ortui.ui.liquid.backdrop.backdrops.rememberLayerBackdrop()
                Box(Modifier.fillMaxSize().background(Ink)) {
                    OrtBackdrop()
                    Scaffold(
                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                        topBar = {
                            val back: @androidx.compose.runtime.Composable () -> Unit = { if (consoleOpen) {
                                            Box(
                                                Modifier
                                                    .padding(start = 8.dp)
                                                    .size(34.dp)
                                                    .clip(RoundedCornerShape(17.dp))
                                                    .background(InkRaised)
                                                    .clickable { consoleOpen = false },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                BasicText(
                                                    "‹",
                                                    style = TextStyle(
                                                        color = TextMain,
                                                        fontSize = 20.sp,
                                                        fontWeight = FontWeight.Medium
                                                    )
                                                )
                                            }
                                }
                            }
                            Box(Modifier.statusBarsPadding()) {
                                TopAppBar(
                                    navigationIcon = back,
                                    title = {
                                        Column {
                                            BasicText(
                                                text = if (consoleOpen) "控制台" else tab.label,
                                                style = TextStyle(
                                                    color = TextMain,
                                                    fontSize = 24.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    letterSpacing = (-0.4).sp
                                                )
                                            )
                                            BasicText(
                                                text = if (consoleOpen) console.title else tab.subtitle,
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
                                        StatusChip(text = if (consoleOpen) "LIVE" else "COUI", active = true)
                                        Spacer(Modifier.width(6.dp))
                                    }
                                )
                            }
                        },
                        bottomBar = {
                            if (!consoleOpen) {
                                FluidBottomBar(
                                    backdrop = dockBackdrop,
                                    selected = tab,
                                    onSelect = { chosen -> tabIndex = chosen.ordinal },
                                    modifier = Modifier.navigationBarsPadding(),
                                )
                            }
                        }
                    ) { padding ->
                        AnimatedContent(
                            targetState = consoleOpen to tab,
                            transitionSpec = {
                                if (targetState.first) {
                                    (fadeIn(tween(220)) + slideInHorizontally(tween(300)) { it / 8 })
                                        .togetherWith(fadeOut(tween(160)))
                                } else {
                                    (fadeIn(tween(240)) + slideInHorizontally(tween(300)) { -it / 10 })
                                        .togetherWith(
                                            fadeOut(tween(140)) + slideOutHorizontally(tween(240)) { it / 10 }
                                        )
                                }
                            },
                            label = "page",
                            modifier = Modifier.fillMaxSize().layerBackdrop(dockBackdrop)
                        ) { target ->
                            val inConsole = target.first
                            val current = target.second
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .padding(padding)
                            ) {
                                if (inConsole) {
                                    ConsolePage(app, onClose = { consoleOpen = false })
                                } else {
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
                                                consoleOpen = true
                                            }
                                        )
                                        AppTab.IOS -> IosPage(onOpenConsole = { consoleOpen = true })
                                        AppTab.LIBRARY -> LibraryPage(
                                            app,
                                            onStart = { image ->
                                                if (image.kind != ImageKind.DEMO &&
                                                    QemuLocator.hasAny(this@MainActivity)
                                                ) {
                                                    QemuVncActivity.open(this@MainActivity, image.id)
                                                } else {
                                                    app.console.start(image, selectedProfile)
                                                    consoleOpen = true
                                                }
                                            },
                                            onDetails = { image -> BootActivity.open(this@MainActivity, image.id) }
                                        )
                                        AppTab.IMPORT -> ImportPage(app) { consoleOpen = true }
                                        AppTab.SUPPORT -> SupportPage(config)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
