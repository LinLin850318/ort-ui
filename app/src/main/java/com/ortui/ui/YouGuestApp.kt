// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.OrtApp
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
enum class Tab(val label: String, val icon: ImageVector, val caption: String) {
    SYSTEMS("系统", Icons.Rounded.Storage, "装系统和发行版"),
    APPS("应用", Icons.Rounded.Apps, "一应用一容器"),
    DESKTOP("桌面", Icons.Rounded.DesktopWindows, "客机画面"),
    TERMINAL("终端", Icons.Rounded.Terminal, "客机 shell"),
    SETTINGS("设置", Icons.Rounded.Settings, "外观与设备")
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
 * 应用外壳：TopAppBar + 底部导航 + 一个 Snackbar。
 *
 * 上一版把界面交给第三方 COUI 和液态玻璃背景，结果整屏错位、按钮点不动。
 * 这一版回到最稳的那条路：Material 3 的 Scaffold / NavigationBar / Card / Button，
 * 所有可点的东西都是真按钮，不留"看着像能点"的自绘控件。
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

        BackHandler(enabled = showDevice || tabIndex != 0) {
            if (showDevice) showDevice = false else tabIndex = 0
        }

        CompositionLocalProvider(LocalSnack provides snack) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background,
                            titleContentColor = MaterialTheme.colorScheme.onBackground
                        ),
                        title = {
                            Column {
                                Text(
                                    when {
                                        showDevice -> "设备与宿主桥"
                                        else -> tab.label
                                    },
                                    style = TextStyle(
                                        fontSize = 26.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = (-0.6).sp
                                    )
                                )
                                Text(
                                    if (showDevice) "把手机的能力开给客机" else tab.caption,
                                    style = TextStyle(
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                )
                            }
                        }
                    )
                },
                bottomBar = {
                    // 胶囊式悬浮底栏：照 COUI 那个观感（大圆角 + 浮起 + 选中色胶囊），
                    // 但每一项仍然是 M3 的 NavigationBarItem，点得到、无障碍也在。
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        shape = RoundedCornerShape(30.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shadowElevation = 6.dp
                    ) {
                    NavigationBar(
                        containerColor = Color.Transparent,
                        tonalElevation = 0.dp
                    ) {
                        Tab.entries.forEachIndexed { index, item ->
                            val selected = !showDevice && index == tabIndex
                            NavigationBarItem(
                                selected = selected,
                                onClick = {
                                    showDevice = false
                                    tabIndex = index
                                },
                                icon = {
                                    Icon(
                                        item.icon,
                                        contentDescription = item.label,
                                        modifier = Modifier.padding(1.dp)
                                    )
                                },
                                label = { Text(item.label, fontSize = 11.sp) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                    indicatorColor = MaterialTheme.colorScheme.secondaryContainer
                                )
                            )
                        }
                    }
                    }
                },
                snackbarHost = { SnackbarHost(snackbar) }
            ) { inner ->
                Box(Modifier.fillMaxSize().padding(inner)) {
                    if (showDevice) {
                        DevicePage(onBack = { showDevice = false })
                    } else when (tab) {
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
    }
}

private fun Color.toArgbLong(): Long = android.graphics.Color.argb(
    (alpha * 255).toInt(),
    (red * 255).toInt(),
    (green * 255).toInt(),
    (blue * 255).toInt()
).toLong() and 0xFFFFFFFFL
