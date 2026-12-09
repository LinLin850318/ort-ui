package com.ortui.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.itos.coui.layout.Scaffold
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.topappbar.TopAppBar
import com.ortui.OrtApp
import com.ortui.data.DemoFactory
import com.ortui.model.ImageKind
import com.ortui.qemu.QemuLocator
import com.ortui.qemu.QemuVncActivity

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OrtTheme {
                val app = application as OrtApp
                var tabIndex by rememberSaveable { mutableIntStateOf(0) }
                var selectedProfileId by rememberSaveable { mutableStateOf<String?>(null) }
                val config by app.config.state.collectAsState()
                val tab = AppTab.entries[tabIndex.coerceIn(0, AppTab.entries.lastIndex)]
                val selectedProfile = config.profiles.firstOrNull { it.id == selectedProfileId }

                Scaffold(
                    topBar = {
                        TopAppBar(title = {
                            Text(text = tab.label, kind = CouiTextKind.TopBar)
                        })
                    },
                    bottomBar = {
                        TabBar(tab) { chosen -> tabIndex = chosen.ordinal }
                    }
                ) { padding ->
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(padding)
                    ) {
                        when (tab) {
                            AppTab.DEVICE -> DevicePage(
                                caps = app.caps,
                                config = config,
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
                            AppTab.LIBRARY -> LibraryPage(app) { image ->
                                if (image.kind != ImageKind.DEMO && QemuLocator.hasAny(this@MainActivity)) {
                                    QemuVncActivity.open(this@MainActivity, image.id)
                                } else {
                                    app.console.start(image, selectedProfile)
                                    tabIndex = AppTab.CONSOLE.ordinal
                                }
                            }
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
