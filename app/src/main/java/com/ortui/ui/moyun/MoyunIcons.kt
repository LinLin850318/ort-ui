package com.ortui.ui.moyun

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/**
 * 自绘图标集。
 *
 * 全部按 24×24 网格手工描线，统一 1.7 的线宽与圆角笔帽，不用第三方图标库的现成字形，
 * 因此任何一处图形都能在本文件里找到来源与坐标。图标以单色描边绘制，颜色由 Icon 的 tint 决定。
 */
object ToolboxIcons {

    private fun line(name: String, vararg paths: String, width: Float = 1.7f): ImageVector {
        val builder = ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        )
        paths.forEach { d ->
            builder.addPath(
                pathData = PathParser().parsePathString(d).toNodes(),
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
        return builder.build()
    }

    val Home: ImageVector by lazy {
        line(
            "tb_home",
            "M3.2 11.2 L12 3.6 L20.8 11.2",
            "M5.6 9.6 V19.8 H18.4 V9.6",
            "M10.2 19.8 V14.4 H13.8 V19.8",
        )
    }

    val GridView: ImageVector by lazy {
        line(
            "tb_grid",
            "M4.2 4.2 H10.2 V10.2 H4.2 Z",
            "M13.8 4.2 H19.8 V10.2 H13.8 Z",
            "M4.2 13.8 H10.2 V19.8 H4.2 Z",
            "M13.8 13.8 H19.8 V19.8 H13.8 Z",
        )
    }

    val Tune: ImageVector by lazy {
        line(
            "tb_tune",
            "M3.4 7.2 H20.6",
            "M3.4 12 H20.6",
            "M3.4 16.8 H20.6",
            "M8.2 5.4 V9",
            "M15.4 10.2 V13.8",
            "M10.4 15 V18.6",
        )
    }

    val Update: ImageVector by lazy {
        line(
            "tb_update",
            "M19.8 12 A7.8 7.8 0 1 1 15.4 4.9",
            "M19.9 4.6 V9.6 H15.2",
        )
    }

    val Layers: ImageVector by lazy {
        line(
            "tb_layers",
            "M12 3.4 L20.8 8 L12 12.6 L3.2 8 Z",
            "M4.2 12.4 L12 16.6 L19.8 12.4",
            "M4.2 16.2 L12 20.4 L19.8 16.2",
        )
    }

    val Settings: ImageVector by lazy {
        line(
            "tb_settings",
            "M12 15.1 A3.1 3.1 0 1 1 12 8.9 A3.1 3.1 0 1 1 12 15.1",
            "M12 2.9 V5.2",
            "M12 18.8 V21.1",
            "M2.9 12 H5.2",
            "M18.8 12 H21.1",
            "M5.6 5.6 L7.2 7.2",
            "M16.8 16.8 L18.4 18.4",
            "M18.4 5.6 L16.8 7.2",
            "M7.2 16.8 L5.6 18.4",
        )
    }

    val Refresh: ImageVector by lazy {
        line(
            "tb_refresh",
            "M4.2 12 A7.8 7.8 0 0 1 18.4 6.6",
            "M18.6 3.6 V7.1 H15.1",
            "M19.8 12 A7.8 7.8 0 0 1 5.6 17.4",
            "M5.4 20.4 V16.9 H8.9",
        )
    }

    val Info: ImageVector by lazy {
        line(
            "tb_info",
            "M12 20.4 A8.4 8.4 0 1 1 12 3.6 A8.4 8.4 0 1 1 12 20.4",
            "M12 10.9 V16.4",
            "M12 7.6 V7.9",
        )
    }

    val Link: ImageVector by lazy {
        line(
            "tb_link",
            "M9.4 14.6 L14.6 9.4",
            "M10.4 7.4 L11.9 5.9 A3.6 3.6 0 0 1 18.1 12.1 L16.6 13.6",
            "M13.6 16.6 L12.1 18.1 A3.6 3.6 0 0 1 5.9 11.9 L7.4 10.4",
        )
    }

    val Folder: ImageVector by lazy {
        line(
            "tb_folder",
            "M3.4 7.6 A1.6 1.6 0 0 1 5 6 H9.6 L11.6 8.6 H19 A1.6 1.6 0 0 1 20.6 10.2 V17.4 A1.6 1.6 0 0 1 19 19 H5 A1.6 1.6 0 0 1 3.4 17.4 Z",
        )
    }

    val ListView: ImageVector by lazy {
        line(
            "tb_list",
            "M4 6.4 H20",
            "M4 12 H20",
            "M4 17.6 H20",
            "M7 6.4 H7.1",
            "M7 12 H7.1",
            "M7 17.6 H7.1",
        )
    }

    val Scan: ImageVector by lazy {
        line(
            "tb_scan",
            "M4 8.6 V5.6 A1.6 1.6 0 0 1 5.6 4 H8.6",
            "M15.4 4 H18.4 A1.6 1.6 0 0 1 20 5.6 V8.6",
            "M20 15.4 V18.4 A1.6 1.6 0 0 1 18.4 20 H15.4",
            "M8.6 20 H5.6 A1.6 1.6 0 0 1 4 18.4 V15.4",
            "M4 12 H20",
        )
    }

    val Image: ImageVector by lazy {
        line(
            "tb_image",
            "M4.4 5.6 H19.6 V18.4 H4.4 Z",
            "M6.4 16 L10.4 11.4 L13.4 14.4 L16 11.6 L18.8 15.4",
            "M8.1 8.4 A1.2 1.2 0 1 0 8.2 8.4",
        )
    }

    val Show: ImageVector by lazy {
        line(
            "tb_show",
            "M2.8 12 C6.2 6.9 17.8 6.9 21.2 12 C17.8 17.1 6.2 17.1 2.8 12 Z",
            "M12 9.6 A2.4 2.4 0 1 1 11.9 9.6",
        )
    }

    val Hide: ImageVector by lazy {
        line(
            "tb_hide",
            "M2.8 12 C6.2 6.9 17.8 6.9 21.2 12 C17.8 17.1 6.2 17.1 2.8 12 Z",
            "M12 9.6 A2.4 2.4 0 1 1 11.9 9.6",
            "M4.2 4.2 L19.8 19.8",
        )
    }

    val File: ImageVector by lazy {
        line(
            "tb_file",
            "M7 3.6 H14 L19 8.6 V20.4 H7 Z",
            "M14 3.6 V8.6 H19",
        )
    }

    val ScreenCapture: ImageVector by lazy {
        line(
            "tb_screencap",
            "M7 3.4 H17 A1.6 1.6 0 0 1 18.6 5 V19 A1.6 1.6 0 0 1 17 20.6 H7 A1.6 1.6 0 0 1 5.4 19 V5 A1.6 1.6 0 0 1 7 3.4 Z",
            "M10.4 17.2 H13.6",
        )
    }

    val Share: ImageVector by lazy {
        line(
            "tb_share",
            "M17.2 5.2 A1.8 1.8 0 1 1 17.1 5.2",
            "M6.4 12 A1.8 1.8 0 1 1 6.3 12",
            "M17.2 18.8 A1.8 1.8 0 1 1 17.1 18.8",
            "M7.9 11 L15.6 6.2",
            "M7.9 13 L15.6 17.8",
        )
    }

    val Lock: ImageVector by lazy {
        line(
            "tb_lock",
            "M6.2 10.4 H17.8 V20 H6.2 Z",
            "M8.8 10.4 V8 A3.2 3.2 0 0 1 15.2 8 V10.4",
            "M12 13.8 V16.4",
        )
    }

    val Unlock: ImageVector by lazy {
        line(
            "tb_unlock",
            "M6.2 10.4 H17.8 V20 H6.2 Z",
            "M8.8 10.4 V8 A3.2 3.2 0 0 1 15.2 7.4",
            "M12 13.8 V16.4",
        )
    }

    val Copy: ImageVector by lazy {
        line(
            "tb_copy",
            "M9.2 9.2 H19.4 V19.4 H9.2 Z",
            "M15.2 6.2 H6 A1.4 1.4 0 0 0 4.6 7.6 V16.6",
        )
    }

    val ChevronBackward: ImageVector by lazy { line("tb_back", "M14.8 5.2 L8 12 L14.8 18.8") }

    val ChevronForward: ImageVector by lazy { line("tb_forward", "M9.2 5.2 L16 12 L9.2 18.8") }

    val Plus: ImageVector by lazy { line("tb_plus", "M12 5.2 V18.8", "M5.2 12 H18.8") }

    val Search: ImageVector by lazy {
        line("tb_search", "M10.8 4.6 A6.2 6.2 0 1 1 10.7 4.6", "M15.4 15.4 L20 20")
    }

    val Bolt: ImageVector by lazy { line("tb_bolt", "M13.6 3.4 L6.4 13.2 H11.4 L10.4 20.6 L17.8 10.6 H12.6 Z") }

    val Shield: ImageVector by lazy {
        line("tb_shield", "M12 3.2 L19.2 6.2 V11.6 C19.2 16.6 16 19.9 12 21 C8 19.9 4.8 16.6 4.8 11.6 V6.2 Z")
    }

    val Chip: ImageVector by lazy {
        line(
            "tb_chip",
            "M7 7 H17 V17 H7 Z",
            "M10 3.4 V7",
            "M14 3.4 V7",
            "M10 17 V20.6",
            "M14 17 V20.6",
            "M3.4 10 H7",
            "M3.4 14 H7",
            "M17 10 H20.6",
            "M17 14 H20.6",
        )
    }

    val Battery: ImageVector by lazy {
        line(
            "tb_battery",
            "M3.4 8.2 H17.4 V15.8 H3.4 Z",
            "M19.4 10.4 V13.6",
            "M6 10.6 V13.4",
            "M9 10.6 V13.4",
        )
    }

    val Terminal: ImageVector by lazy {
        line(
            "tb_terminal",
            "M3.6 5.4 H20.4 V18.6 H3.6 Z",
            "M7.2 10 L10.2 12.4 L7.2 14.8",
            "M12.4 15.4 H16",
        )
    }

    val Bell: ImageVector by lazy {
        line(
            "tb_bell",
            "M6.6 16.8 V11.2 A5.4 5.4 0 0 1 17.4 11.2 V16.8 Z",
            "M4.6 17.4 H19.4",
            "M10 19.6 A2 2 0 0 0 14 19.6",
        )
    }

    val Sparkle: ImageVector by lazy {
        line("tb_sparkle", "M12 3.2 L13.9 9.4 L20.2 11.2 L13.9 13 L12 19.2 L10.1 13 L3.8 11.2 L10.1 9.4 Z")
    }

    val Clock: ImageVector by lazy {
        line(
            "tb_clock",
            "M12 20.2 A8.2 8.2 0 1 1 12.1 20.2",
            "M12 7.6 V12.4 L15.2 14.4",
        )
    }

    val Check: ImageVector by lazy { line("tb_check", "M5 12.6 L9.8 17.2 L19 6.8") }

    val User: ImageVector by lazy {
        line(
            "tb_user",
            "M9.2 8.4 A2.8 2.8 0 1 1 14.8 8.4 A2.8 2.8 0 0 1 9.2 8.4 Z",
            "M5.6 19.6 C5.6 16.2 8.4 14.2 12 14.2 C15.6 14.2 18.4 16.2 18.4 19.6",
        )
    }

    val Close: ImageVector by lazy { line("tb_close", "M6 6 L18 18", "M18 6 L6 18") }

    val Wifi: ImageVector by lazy {
        line(
            "tb_wifi",
            "M3.4 8.8 A13 13 0 0 1 20.6 8.8",
            "M6.8 12.4 A8.4 8.4 0 0 1 17.2 12.4",
            "M10 15.9 A4 4 0 0 1 14 15.9",
            "M12 19.2 L12 19.3",
        )
    }

    val Key: ImageVector by lazy {
        line(
            "tb_key",
            "M14.4 9.6 A3.4 3.4 0 1 1 9.6 14.4 A3.4 3.4 0 0 1 14.4 9.6 Z",
            "M11.6 12.4 L4.4 19.6",
            "M4.4 19.6 L4.4 16.6 L7.4 16.6",
        )
    }

    val Bug: ImageVector by lazy {
        line(
            "tb_bug",
            "M8.4 8.2 A3.6 3.6 0 0 1 15.6 8.2 V13.4 A3.6 3.6 0 0 1 8.4 13.4 Z",
            "M8.4 10.6 H4.6",
            "M19.4 10.6 H15.6",
            "M8.4 14 L5.2 16.2",
            "M15.6 14 L18.8 16.2",
            "M12 8.2 V18.2",
        )
    }
}
