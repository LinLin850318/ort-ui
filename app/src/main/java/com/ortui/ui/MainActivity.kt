package com.ortui.ui

import android.os.Bundle
import com.ortui.hal.DevicePolicy
import com.ortui.vm.RootProbe
import com.ortui.vm.RootState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.ortui.ui.liquid.backdrop.backdrops.layerBackdrop
import com.ortui.ui.liquid.backdrop.backdrops.rememberLayerBackdrop
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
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
                // The market is reached from the library page, same rule as the console.
                var marketOpen by rememberSaveable { mutableStateOf(false) }
                var vmManageOpen by rememberSaveable { mutableStateOf(false) }
                var devicePolicy by remember {
                    mutableStateOf(DevicePolicy.parse(prefs.getString("device-policy", null)))
                }
                // su 探测会 exec 子进程，放主线程会卡首帧，这里异步做，先按未 root 渲染。
                val rootState by produceState(initialValue = RootState(rooted = false)) {
                    value = withContext(Dispatchers.IO) { RootProbe.inspect() }
                }
                val config by app.config.state.collectAsState()
                val console by app.console.state.collectAsState()
                val tab = AppTab.entries[tabIndex.coerceIn(0, AppTab.entries.lastIndex)]
                val selectedProfile = config.profiles.firstOrNull { it.id == selectedProfileId }

                BackHandler(enabled = consoleOpen || marketOpen || vmManageOpen) {
                    consoleOpen = false
                    marketOpen = false
                    vmManageOpen = false
                }

                // 液态玻璃底栏需要采样它背后的页面内容，所以页面区域挂一层 layerBackdrop。
                val liquidBackdrop = rememberLayerBackdrop()
                Box(Modifier.fillMaxSize().background(Ink)) {
                    OrtBackdrop()
                    Scaffold(
                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                        topBar = {
                            val back: @androidx.compose.runtime.Composable () -> Unit = { if (consoleOpen || marketOpen || vmManageOpen) {
                                Box(
                                    Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(InkRaised)
                                        .clickable {
                                            consoleOpen = false
                                            marketOpen = false
                                            vmManageOpen = false
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    BasicText(
                                        "‹",
                                        style = TextStyle(
                                            color = TextMain,
                                            fontSize = 21.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    )
                                }
                            }
                            }
                            Box(Modifier.statusBarsPadding()) {
                                OrtTopBar(
                                    title = when {
                                        consoleOpen -> "控制台"
                                        vmManageOpen -> "虚拟机管理"
                                        marketOpen -> "ROM 市场"
                                        else -> tab.label
                                    },
                                    subtitle = when {
                                        consoleOpen -> console.title
                                        vmManageOpen -> "备份 · 复制 · 重装 · 精简"
                                        marketOpen -> "索引 · 直链 · 官方来源"
                                        else -> tab.subtitle
                                    },
                                    tag = if (consoleOpen) "LIVE" else null,
                                    navigation = if (consoleOpen || marketOpen || vmManageOpen) back else null,
                                    onTitleLongPress = if (marketOpen) ({ MarketAdminGate.request() }) else null,
                                )
                            }
                        },
                        bottomBar = {
                            if (!consoleOpen && !marketOpen && !vmManageOpen) {
                                OrtBottomBar(
                                    selected = tab,
                                    onSelect = { chosen -> tabIndex = chosen.ordinal },
                                    backdrop = liquidBackdrop,
                                )
                            }
                        }
                    ) { padding ->
                        AnimatedContent(
                            targetState = (when {
                                consoleOpen -> "console"
                                marketOpen -> "market"
                                vmManageOpen -> "vms"
                                else -> "tab"
                            }) to tab,
                            transitionSpec = {
                                // 交叉淡入会把两个页面同时画在同一区域，跨页面同位置的
                                // 标签/数值就会叠字（截图里的"系统小版本/qid.17"）。
                                // 直接切换，不做重叠绘制。
                                EnterTransition.None togetherWith ExitTransition.None
                            },
                            label = "page",
                            modifier = Modifier
                                .fillMaxSize()
                                .layerBackdrop(liquidBackdrop)
                        ) { target ->
                            val overlay = target.first
                            val current = target.second
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .padding(padding),
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                // Phones draw edge to edge; a tablet or an unfolded foldable
                                // gets a readable column instead of 900 dp-wide paragraphs.
                                Box(
                                    Modifier
                                        .widthIn(max = 720.dp)
                                        .fillMaxSize()
                                ) {
                                ImportBanner(onOpenImport = { tabIndex = AppTab.IMPORT.ordinal })
                                if (overlay == "console") {
                                    ConsolePage(app, onClose = { consoleOpen = false })
                                } else if (overlay == "market") {
                                    MarketPage(app, onClose = { marketOpen = false })
                                } else if (overlay == "vms") {
                                    VmManagePage(
                                        images = app.repo.images.collectAsState().value,
                                        libraryDir = app.repo.libraryDir(),
                                        onClose = { vmManageOpen = false },
                                        onChanged = { app.repo.reload() }
                                    )
                                } else {
                                    when (current) {
                                        AppTab.DEVICE -> DevicePage(
                                            caps = app.caps,
                                            config = config,
                                            root = rootState,
                                            policy = devicePolicy,
                                            onPolicy = { device, mode ->
                                                devicePolicy = devicePolicy.with(device, mode)
                                                prefs.edit()
                                                    .putString("device-policy", devicePolicy.serialize())
                                                    .apply()
                                            },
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
                                            },
                                            onLaunchVenusDemo = {
                                                // 演示系统走容器路线，不再交给 QEMU 控制台
                                                DemoActivity.open(this@MainActivity)
                                            },
                                            onLaunchContainerDemo = {
                                                DemoActivity.open(this@MainActivity)
                                            }
                                        )
                                        AppTab.IOS -> IosPage(onOpenConsole = { consoleOpen = true })
                                        AppTab.LIBRARY -> LibraryPage(
                                            app,
                                            onStart = { image ->
                                                // 默认一律容器；容器起不来才退 QEMU / 控制台
                                                if (image.kind == ImageKind.DEMO) {
                                                    app.console.start(image, selectedProfile)
                                                    consoleOpen = true
                                                } else {
                                                    DemoActivity.open(
                                                        this@MainActivity,
                                                        imagePath = image.bootDisk,
                                                        imageId = image.id,
                                                        name = image.name
                                                    )
                                                }
                                            },
                                            onDetails = { image -> BootActivity.open(this@MainActivity, image.id) },
                                            onMarket = { marketOpen = true },
                                            onManage = { vmManageOpen = true }
                                        )
                                        AppTab.IMPORT -> ImportPage(
                                            app,
                                            onOpenConsole = { consoleOpen = true },
                                            onOpenLibrary = { tabIndex = AppTab.LIBRARY.ordinal }
                                        )
                                        AppTab.SUPPORT -> SupportPage(config)
                                    }
                                }
                                ImportBanner(onOpenImport = { tabIndex = AppTab.IMPORT.ordinal })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
