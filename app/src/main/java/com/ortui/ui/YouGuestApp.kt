// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
import com.ortui.ui.moyun.FluidBarItem
import com.ortui.ui.moyun.FluidCapsuleBar
import com.ortui.ui.moyun.PageHeader
import com.ortui.ui.moyun.liquid.backdrop.backdrops.layerBackdrop
import com.ortui.ui.moyun.liquid.backdrop.backdrops.rememberLayerBackdrop
import com.ortui.ui.moyun.liquid.backdrop.isRenderEffectSupported
import com.ortui.ui.moyun.liquid.tabs.LiquidBottomTab
import com.ortui.ui.moyun.liquid.tabs.LiquidBottomTabs
import com.ortui.ui.pages.AppsPage
import com.ortui.ui.pages.DesktopPage
import com.ortui.ui.pages.DevicePage
import com.ortui.ui.pages.SettingsPage
import com.ortui.ui.pages.SystemsPage
import com.ortui.ui.pages.TerminalPage
import com.ortui.ui.theme.Palette
import com.ortui.ui.theme.YouGuestTheme
import kotlinx.coroutines.launch

/**
 * 跨页跳转：系统页点「打开桌面」要切到桌面页签，但页面之间不该互相持有状态，
 * 所以放一个最小的信箱在这里，外壳消费一次就清掉。
 */
object UiNav {
    val pending = androidx.compose.runtime.mutableIntStateOf(-1)
    fun go(tab: Tab) { pending.intValue = tab.ordinal }
}

/** 全局提示：任何页面都能 `snack("...")` 往底部弹一句。 */
val LocalSnack = staticCompositionLocalOf<(String) -> Unit> { {} }

/** 画布的五个页签。设备与宿主桥从「设置」里进，避免底栏挤到六个。 */
enum class Tab(
    val label: String,
    val icon: ImageVector,
    val caption: String,
    val code: String,
) {
    SYSTEMS("系统", Icons.Outlined.Storage, "装系统和发行版", "01 / SYSTEM"),
    APPS("应用", Icons.Outlined.Apps, "一应用一容器", "02 / APPS"),
    DESKTOP("桌面", Icons.Outlined.DesktopWindows, "客机画面", "03 / DESKTOP"),
    TERMINAL("终端", Icons.Outlined.Terminal, "客机 shell", "04 / SHELL"),
    SETTINGS("设置", Icons.Outlined.Settings, "外观与设备", "05 / SETTINGS")
}

/** UI 偏好：主题模式、配色、自定义种子色。存在自己的 prefs 里，不跟业务数据混。 */
class UiPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("youguest-ui", Context.MODE_PRIVATE)
    var mode: Int
        get() = prefs.getInt("mode", 0)
        set(v) = prefs.edit().putInt("mode", v).apply()
    var palette: Palette
        get() = Palette.of(prefs.getString("palette", Palette.JADE.name))
        set(v) = prefs.edit().putString("palette", v.name).apply()
    var seed: Long
        get() = prefs.getLong("seed", 0xFF3FA98E)
        set(v) = prefs.edit().putLong("seed", v).apply()
}

/**
 * 应用外壳：整屏渐变底 + 顶部大标题 + 浮起胶囊底栏，页面之间淡入横移切换。
 *
 * 这一版的界面语言整体换成 MoYun-Toolbox 那套方案：浅灰底、白色圆角卡、1dp 轻描边、
 * 松石青主色、统一字阶与圆角阶梯。底栏是胶囊形状的浮条，但每个格子仍然是可点的
 * Box + clickable（无障碍标签在 Icon 的 contentDescription 上），不是自绘的死图。
 *
 * 之前踩过的两个坑，这里都避开了：
 * 1. 第三方 UI 外壳接管整屏布局 → 按钮点不动。所以布局只用 M3 Scaffold + 原生布局容器。
 * 2. 每个页面自己顶着一条 TopAppBar → 大标题在小屏上占掉两行。标题收到外壳里，页面只管内容。
 */
@Composable
fun YouGuestApp(app: OrtApp) {
    val context = LocalContext.current
    val prefs = remember(context) { UiPrefs(context) }
    var mode by remember { mutableIntStateOf(prefs.mode) }
    var palette by remember { mutableStateOf(prefs.palette) }
    var seed by remember { mutableLongStateOf(prefs.seed) }

    YouGuestTheme(mode = mode, palette = palette, custom = Color(seed)) {
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        val snack: (String) -> Unit = remember(snackbar) {
            { message ->
                scope.launch {
                    snackbar.currentSnackbarData?.dismiss()
                    snackbar.showSnackbar(message)
                }
            }
        }

        // 启动时查一次更新：有新版本就提示一句，具体下载入口在「系统」页首与「设置 → 更新」。
        androidx.compose.runtime.LaunchedEffect(Unit) {
            com.ortui.data.UpdateStore.checkIfStale(com.ortui.BuildConfig.VERSION_CODE)
            val st = com.ortui.data.UpdateStore.state.value
            val rel = st.release
            if (rel != null && rel.newerThan(com.ortui.BuildConfig.VERSION_CODE)) {
                snack("有新版本 ${rel.versionName}：到「系统」页首或「设置 → 更新」下载")
            }
        }

        var tabIndex by rememberSaveable { mutableIntStateOf(0) }
        var showDevice by rememberSaveable { mutableStateOf(false) }
        // 页面里点了「打开桌面 / 终端」：这里接住并切页签。
        androidx.compose.runtime.LaunchedEffect(UiNav.pending.intValue) {
            val want = UiNav.pending.intValue
            if (want in Tab.entries.indices) {
                showDevice = false
                tabIndex = want
                UiNav.pending.intValue = -1
            }
        }
        val tab = Tab.entries[tabIndex.coerceIn(0, Tab.entries.lastIndex)]
        val dark = isSystemInDarkTheme()

        BackHandler(enabled = showDevice || tabIndex != 0) {
            if (showDevice) showDevice = false else tabIndex = 0
        }

        CompositionLocalProvider(LocalSnack provides snack) {
            // 顶部那一道必须是**不透明**的混色：半透明色会叠到 windowBackground 上，
            // 而窗口底是深蓝黑（Theme.OrtUI），浅色模式下就变成"头上一块黑"。
            val top = androidx.compose.ui.graphics.lerp(
                MaterialTheme.colorScheme.background,
                MaterialTheme.colorScheme.primary,
                if (dark) 0.10f else 0.06f,
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to top,
                            0.28f to MaterialTheme.colorScheme.background,
                            1f to MaterialTheme.colorScheme.background,
                        )
                    )
            ) {
                val backdrop = rememberLayerBackdrop()
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = Color.Transparent,
                    snackbarHost = { SnackbarHost(snackbar) },
                ) { inner ->
                    // layerBackdrop 把这一层的内容录进 layer，底栏再去采样它做折射/模糊。
                    // 底栏必须在这层之外，否则会采样到自己。
                    Column(Modifier.fillMaxSize().padding(inner).layerBackdrop(backdrop)) {
                        // 首页第一条事实：客机到底能不能启动。
                        // 这一行来自真正的 exec 自测（不是权限位判断），红条一出现就说明
                        // 这台手机的内核/SEAndroid 不允许应用执行私有目录里的文件，客机必死。
                        val verdict = com.ortui.native.ProotRuntime.shellProbe
                        // arm64 原生客机起不来（seccomp 打掉 execve 私有目录）时，只要 APK 里带着
                        // Box64，x86_64 客机这条路仍然成立 —— 这时不该再报红，红条只在"两条路都没了"时出现。
                        val box64Ready = java.io.File(context.applicationInfo.nativeLibraryDir, "libbox64.so").isFile
                        if (!verdict.startsWith("宿主 exec 成功") && !box64Ready) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 6.dp)
                                    .background(
                                        MaterialTheme.colorScheme.errorContainer,
                                        androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                                    )
                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                            ) {
                                Column {
                                    Text(
                                        "系统拦截了客机启动",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    Text(
                                        verdict.take(160),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                            }
                        }
                        if (showDevice) {
                            DeviceHeader(onBack = { showDevice = false })
                        } else {
                            PageHeader(
                                title = tab.label,
                                subtitle = tab.caption,
                                code = tab.code,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                        AnimatedContent(
                            targetState = if (showDevice) "device" else tab.name,
                            transitionSpec = {
                                (fadeIn(tween(230)) + slideInHorizontally(tween(260)) { it / 14 }) togetherWith
                                    (fadeOut(tween(150)) + slideOutHorizontally(tween(200)) { -it / 18 })
                            },
                            label = "page",
                            // 关键：在 Column 里必须用 weight，fillMaxSize 会按整列高度测量，
                            // 结果把上面的标题挤出屏幕（内容反而从顶开始）。
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        ) { target ->
                            if (target == "device") {
                                DevicePage(onBack = { showDevice = false })
                            } else when (Tab.valueOf(target)) {
                                Tab.SYSTEMS -> SystemsPage(app)
                                Tab.APPS -> AppsPage(app)
                                Tab.DESKTOP -> DesktopPage(app)
                                Tab.TERMINAL -> TerminalPage(app)
                                Tab.SETTINGS -> SettingsPage(
                                    app = app,
                                    mode = mode,
                                    palette = palette,
                                    seed = Color(seed),
                                    onMode = { mode = it; prefs.mode = it },
                                    onPalette = { palette = it; prefs.palette = it },
                                    onSeed = { seed = it.toArgbLong(); prefs.seed = seed },
                                    onOpenDevice = { showDevice = true }
                                )
                            }
                        }
                    }
                }

                // 底栏用工具箱那套真正的液态玻璃胶囊（blur + vibrancy + API36 的 lens 折射），
                // 不是自绘的实色圆角条。内容要让位：见 Kit.Screen 的 100dp 与终端/桌面页的 88dp。
                if (isRenderEffectSupported()) {
                    LiquidBottomTabs(
                        selectedTabIndex = { if (showDevice) 0 else tabIndex },
                        onTabSelected = { index ->
                            showDevice = false
                            tabIndex = index
                        },
                        backdrop = backdrop,
                        tabsCount = Tab.entries.size,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.62f),
                        accentColor = MaterialTheme.colorScheme.primary,
                        isLightTheme = !dark,
                    ) {
                        Tab.entries.forEachIndexed { index, item ->
                            LiquidBottomTab(
                                onClick = {
                                    showDevice = false
                                    tabIndex = index
                                },
                                selected = !showDevice && index == tabIndex,
                            ) {
                                Icon(
                                    item.icon,
                                    contentDescription = item.label,
                                    modifier = Modifier.size(21.dp),
                                )
                                Text(item.label, fontSize = 10.5.sp)
                            }
                        }
                    }
                } else {
                    FluidCapsuleBar(
                        items = Tab.entries.map { FluidBarItem(it.label, it.icon) },
                        selectedIndex = if (showDevice) -1 else tabIndex,
                        onSelect = { index ->
                            showDevice = false
                            tabIndex = index
                        },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding(),
                    )
                }
            }
        }
    }
}

/** 二级页（设备与宿主桥）：一个圆形返回键 + 大标题，和主页面同一套字阶。 */
@Composable
private fun DeviceHeader(onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onBack,
            modifier = Modifier
                .size(40.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
        ) {
            Icon(
                Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "返回",
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(21.dp),
            )
        }
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(
                "设备与宿主桥",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                "把手机的能力开给客机",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun Color.toArgbLong(): Long = android.graphics.Color.argb(
    (alpha * 255).toInt(),
    (red * 255).toInt(),
    (green * 255).toInt(),
    (blue * 255).toInt()
).toLong() and 0xFFFFFFFFL
