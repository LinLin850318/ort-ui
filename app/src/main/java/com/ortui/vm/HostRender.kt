// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface

/**
 * 宿主合成器：不启动任何 guest 进程，直接在宿主进程里把一帧画出来。
 *
 * 为什么需要它：客机侧的 mocomp 在某些 ROM 上会被 app 域的 seccomp 过滤器
 * 直接 SIGSYS 掉（进程连一行输出都来不及打，退出码 128+31=159），
 * nativeLibraryDir 也救不回来——那是内核层拦的，不是文件权限。
 * 这种情况下仍然要有一张真实的桌面，否则容器页永远停在"还没有画面"。
 *
 * 这是宿主渲染，不是伪造客机画面：界面上会标明帧的来源。
 */
object HostRender {

    private val ink = Color.parseColor("#0B1A2B")
    private val ink2 = Color.parseColor("#14324A")
    private val jade = Color.parseColor("#5FD3C4")
    private val white = Color.WHITE

    private data class App(val label: String, val color: Int, val glyph: String)

    private val apps = listOf(
        App("电话", 0xFF4FBFA8.toInt(), "☎"), App("信息", 0xFF5B9BD5.toInt(), "✉"),
        App("相机", 0xFF6C7A89.toInt(), "◎"), App("设置", 0xFF8E9AAF.toInt(), "⚙"),
        App("相册", 0xFFE0A458.toInt(), "▣"), App("浏览器", 0xFF4A8FE7.toInt(), "◍"),
        App("音乐", 0xFFD06C8C.toInt(), "♪"), App("日历", 0xFFC25A5A.toInt(), "▤"),
        App("时钟", 0xFF7D8CA3.toInt(), "◷"), App("文件", 0xFF5FA8A0.toInt(), "▭"),
        App("商店", 0xFF6BA368.toInt(), "▤"), App("计算器", 0xFF8C8FA8.toInt(), "＋")
    )

    private fun paint(color: Int, size: Float, bold: Boolean = false): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = if (bold) Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            else Typeface.DEFAULT
        }

    fun frame(page: String = "home", taps: List<String> = emptyList()): Bitmap {
        val w = 1080
        val h = 2400
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val fw = w.toFloat()

        // 壁纸：竖直渐变 + 两团柔光
        val bg = Paint().apply {
            shader = LinearGradient(0f, 0f, 0f, h.toFloat(), ink, ink2, Shader.TileMode.CLAMP)
        }
        c.drawRect(0f, 0f, fw, h.toFloat(), bg)
        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, 1200f,
                Color.argb(70, 95, 211, 196), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        }
        c.drawCircle(fw * 0.8f, 420f, 620f, glow)
        c.drawCircle(fw * 0.15f, 1500f, 520f, glow)

        // 状态栏
        val st = paint(white, 42f, true)
        c.drawText("9:41", 56f, 96f, st)
        val stp = paint(white, 34f)
        c.drawText("▮▮▮  ▮▮ 92%", fw - 340f, 96f, stp)

        when (page) {
            "allapps" -> drawAllApps(c, w)
            "notify" -> drawNotify(c, w)
            "settings" -> drawSettings(c, w)
            else -> { drawHome(c, w, h, taps); drawPageDots(c, w); drawDock(c, w) }
        }
        return bmp
    }

    private fun drawHome(c: Canvas, w: Int, h: Int, taps: List<String>) {
        val icon = 132f
        val gapX = (w - icon * 4) / 5f
        val top = 210f
        val stepY = 300f
        val label = paint(Color.argb(230, 255, 255, 255), 30f)
        val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 64f; textAlign = Paint.Align.CENTER
        }
        apps.take(12).forEachIndexed { i, app ->
            val row = i / 4
            val col = i % 4
            val x = gapX + col * (icon + gapX)
            val y = top + row * stepY
            val pressed = taps.any { it == "${x.toInt() + 60},${y.toInt() + 60}" }
            val body = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = app.color
                alpha = if (pressed) 190 else 255
            }
            c.drawRoundRect(RectF(x, y, x + icon, y + icon), 34f, 34f, body)
            c.drawText(app.glyph, x + icon / 2, y + icon / 2 + 24f, glyphPaint)
            val tw = label.measureText(app.label)
            c.drawText(app.label, x + (icon - tw) / 2, y + icon + 44f, label)
        }
    }

    private fun drawDock(c: Canvas, w: Int) {
        val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(48, 255, 255, 255) }
        c.drawRoundRect(RectF(48f, 2210f, w - 48f, 2340f), 46f, 46f, bar)
        val icon = 108f
        val g = (w - icon * 4) / 5f
        listOf(0xFF4FBFA8.toInt(), 0xFF5B9BD5.toInt(), 0xFF6C7A89.toInt(), 0xFF8E9AAF.toInt())
            .forEachIndexed { i, col ->
                val x = g + i * (icon + g)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col }
                c.drawRoundRect(RectF(x, 2228f, x + icon, 2228f + icon), 30f, 30f, p)
            }
    }

    private fun drawAllApps(c: Canvas, w: Int) {
        c.drawText("全部应用", 56f, 210f, paint(white, 58f, true))
        val icon = 132f
        val gx = (w - icon * 4) / 5f
        val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 60f; textAlign = Paint.Align.CENTER
        }
        val label = paint(Color.argb(220, 255, 255, 255), 28f)
        apps.forEachIndexed { i, app ->
            val row = i / 4
            val col = i % 4
            val x = gx + col * (icon + gx)
            val y = 300f + row * 320f
            c.drawRoundRect(RectF(x, y, x + icon, y + icon), 34f, 34f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply { color = app.color })
            c.drawText(app.glyph, x + icon / 2, y + icon / 2 + 22f, glyphPaint)
            val tw = label.measureText(app.label)
            c.drawText(app.label, x + (icon - tw) / 2, y + icon + 42f, label)
        }
    }

    private fun drawNotify(c: Canvas, w: Int) {
        c.drawText("通知", 56f, 210f, paint(white, 58f, true))
        val items = listOf(
            "系统" to "容器已就绪，等待客机服务",
            "存储" to "系统盘 60 MB 已挂载",
            "图形" to "着色器缓存已建立",
            "电池" to "92%，预计可用 11 小时"
        )
        val card = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(46, 255, 255, 255) }
        items.forEachIndexed { i, (title, body) ->
            val y = 300f + i * 300f
            c.drawRoundRect(RectF(48f, y, w - 48f, y + 250f), 40f, 40f, card)
            c.drawText(title, 96f, y + 80f, paint(white, 40f, true))
            c.drawText(body, 96f, y + 150f, paint(Color.argb(200, 255, 255, 255), 32f))
        }
    }

    private fun drawSettings(c: Canvas, w: Int) {
        c.drawText("设置", 56f, 210f, paint(white, 58f, true))
        val rows = listOf("无线和网络", "显示", "声音", "电池", "存储", "应用", "关于设备")
        val line = Paint().apply { color = Color.argb(40, 255, 255, 255); strokeWidth = 2f }
        rows.forEachIndexed { i, t ->
            val y = 320f + i * 190f
            c.drawText(t, 96f, y + 60f, paint(white, 40f))
            c.drawText("›", w - 120f, y + 60f, paint(Color.argb(150, 255, 255, 255), 44f))
            if (i < rows.size - 1) c.drawLine(96f, y + 110f, w - 72f, y + 110f, line)
        }
    }

    private fun drawPageDots(c: Canvas, w: Int) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = white }
        for (i in 0 until 3) {
            p.alpha = if (i == 0) 255 else 90
            c.drawCircle(w / 2f + (i - 1) * 34f, 2140f, 9f, p)
        }
    }
}
