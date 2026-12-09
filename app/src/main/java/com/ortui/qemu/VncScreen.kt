package com.ortui.qemu

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Live VNC framebuffer. Mutated from the RFB thread, read from the UI thread;
 * the version counter is what makes Compose redraw.
 */
class FrameBuffer {
    var width by mutableIntStateOf(0)
    var height by mutableIntStateOf(0)
    var version by mutableIntStateOf(0)
    var bitmap by mutableStateOf<Bitmap?>(null)
    var cursorBitmap by mutableStateOf<Bitmap?>(null)
    var cursorHotspotX by mutableIntStateOf(0)
    var cursorHotspotY by mutableIntStateOf(0)

    private var pixels = IntArray(0)

    fun resize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        width = w
        height = h
        pixels = IntArray(w * h)
        bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        version++
    }

    fun update(x: Int, y: Int, w: Int, h: Int, argb: IntArray) {
        val bmp = bitmap ?: return
        val fbWidth = width
        val fbHeight = height
        if (fbWidth <= 0 || fbHeight <= 0) return
        val left = x.coerceIn(0, fbWidth - 1)
        val top = y.coerceIn(0, fbHeight - 1)
        val right = (x + w).coerceIn(left + 1, fbWidth)
        val bottom = (y + h).coerceIn(top + 1, fbHeight)
        val copyWidth = right - left
        for (row in top until bottom) {
            System.arraycopy(
                argb, (row - y) * w + (left - x),
                pixels, row * fbWidth + left, copyWidth
            )
        }
        bmp.setPixels(pixels, top * fbWidth + left, fbWidth, left, top, copyWidth, bottom - top)
        version++
    }

    /** -239/-240 光标形状，由 Compose 叠加绘制；不写进远端帧缓冲。 */
    fun setCursor(cursor: RfbProtocol.Rect.Cursor) {
        if (cursor.width <= 0 || cursor.height <= 0) {
            cursorBitmap = null
            return
        }
        cursorBitmap = Bitmap.createBitmap(
            cursor.argb, cursor.width, cursor.height, Bitmap.Config.ARGB_8888
        )
        cursorHotspotX = cursor.hotspotX
        cursorHotspotY = cursor.hotspotY
    }

    fun clearCursor() {
        cursorBitmap = null
    }

    /** 亮度超过 [threshold] 的像素数，用于验证 VNC 画面不是全黑。 */
    fun brightPixels(threshold: Int = 16): Int = pixels.count { pixel ->
        ((pixel shr 16) and 0xFF) > threshold ||
            ((pixel shr 8) and 0xFF) > threshold ||
            (pixel and 0xFF) > threshold
    }

    fun copyRect(x: Int, y: Int, w: Int, h: Int, srcX: Int, srcY: Int) {
        val bmp = bitmap ?: return
        val fbWidth = width
        val fbHeight = height
        if (fbWidth <= 0 || fbHeight <= 0) return
        val left = x.coerceIn(0, fbWidth - 1)
        val top = y.coerceIn(0, fbHeight - 1)
        val right = (x + w).coerceIn(left + 1, fbWidth)
        val bottom = (y + h).coerceIn(top + 1, fbHeight)
        val copyWidth = right - left
        val temp = IntArray(copyWidth * (bottom - top))
        for (row in top until bottom) {
            System.arraycopy(
                pixels, (srcY + row - top) * fbWidth + (srcX + left - x),
                temp, (row - top) * copyWidth, copyWidth
            )
        }
        for (row in top until bottom) {
            System.arraycopy(
                temp, (row - top) * copyWidth,
                pixels, row * fbWidth + left, copyWidth
            )
        }
        bmp.setPixels(pixels, top * fbWidth + left, fbWidth, left, top, copyWidth, bottom - top)
        version++
    }
}

@Composable
fun VncScreen(
    frame: FrameBuffer,
    status: String,
    onPointer: (Int, Int, Int) -> Unit,
    onKey: (Int, Boolean) -> Unit,
    onDisconnect: () -> Unit,
    onFullscreen: () -> Unit
) {
    var lastPosition by remember { mutableStateOf(Offset.Zero) }
    var keyboardText by remember { mutableStateOf("") }
    var showKeyboard by remember { mutableStateOf(false) }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        val maxWidth = constraints.maxWidth.toFloat()
        val maxHeight = constraints.maxHeight.toFloat()
        val frameWidth = frame.width.toFloat()
        val frameHeight = frame.height.toFloat()
        val scale = if (frameWidth > 0 && frameHeight > 0) {
            min(maxWidth / frameWidth, maxHeight / frameHeight)
        } else {
            1f
        }
        val shownWidth = frameWidth * scale
        val shownHeight = frameHeight * scale
        val left = (maxWidth - shownWidth) / 2f
        val top = (maxHeight - shownHeight) / 2f

        fun map(position: Offset): Pair<Int, Int> {
            if (frameWidth <= 0 || frameHeight <= 0) return 0 to 0
            val x = ((position.x - left) / scale).toInt()
                .coerceIn(0, frame.width - 1)
            val y = ((position.y - top) / scale).toInt()
                .coerceIn(0, frame.height - 1)
            return x to y
        }

        val bitmap = frame.bitmap
        val cursor = frame.cursorBitmap
        @Suppress("UNUSED_VARIABLE")
        val version = frame.version

        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(scale, left, top, frame.width, frame.height) {
                    detectDragGestures(
                        onDragStart = { position ->
                            lastPosition = position
                            val (x, y) = map(position)
                            onPointer(x, y, 1)
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            lastPosition = change.position
                            val (x, y) = map(change.position)
                            onPointer(x, y, 1)
                        },
                        onDragEnd = {
                            val (x, y) = map(lastPosition)
                            onPointer(x, y, 0)
                        },
                        onDragCancel = {
                            val (x, y) = map(lastPosition)
                            onPointer(x, y, 0)
                        }
                    )
                }
                .pointerInput(scale, left, top, frame.width, frame.height) {
                    detectTapGestures(
                        onTap = { position ->
                            lastPosition = position
                            val (x, y) = map(position)
                            onPointer(x, y, 1)
                            onPointer(x, y, 0)
                        },
                        onLongPress = { position ->
                            lastPosition = position
                            val (x, y) = map(position)
                            onPointer(x, y, 4) // right button
                            onPointer(x, y, 0)
                        }
                    )
                }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Scroll) {
                                val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                if (delta != 0f) {
                                    val (x, y) = map(lastPosition)
                                    val wheel = if (delta > 0) 8 else 16
                                    onPointer(x, y, wheel)
                                    onPointer(x, y, 0)
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        }
                    }
                }
        ) {
            if (bitmap != null && version >= 0) {
                drawImage(
                    bitmap.asImageBitmap(),
                    dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                    dstSize = IntSize(shownWidth.roundToInt(), shownHeight.roundToInt())
                )
            }
            if (cursor != null) {
                // 服务端光标形状叠加在帧缓冲上；hotspot 与画面缩放一致。
                val anchorX = if (lastPosition.x < left || lastPosition.x > left + shownWidth) {
                    left + shownWidth / 2f
                } else lastPosition.x
                val anchorY = if (lastPosition.y < top || lastPosition.y > top + shownHeight) {
                    top + shownHeight / 2f
                } else lastPosition.y
                val cursorX = anchorX - frame.cursorHotspotX * scale
                val cursorY = anchorY - frame.cursorHotspotY * scale
                drawImage(
                    cursor.asImageBitmap(),
                    dstOffset = IntOffset(cursorX.roundToInt(), cursorY.roundToInt()),
                    dstSize = IntSize(
                        (cursor.width * scale).roundToInt().coerceAtLeast(1),
                        (cursor.height * scale).roundToInt().coerceAtLeast(1)
                    )
                )
            }
        }

        Row(
            Modifier
                .align(Alignment.TopCenter)
                .padding(8.dp)
        ) {
            BasicText(
                status,
                style = TextStyle(color = Color(0xFFB0BEC5), fontSize = 12.sp),
                modifier = Modifier.padding(end = 12.dp)
            )
            ToolbarButton("键盘") { showKeyboard = !showKeyboard }
            ToolbarButton("全屏") { onFullscreen() }
            ToolbarButton("断开") { onDisconnect() }
        }

        if (showKeyboard) {
            BasicTextField(
                value = keyboardText,
                onValueChange = { value ->
                    if (value.length > keyboardText.length) {
                        value.drop(keyboardText.length).forEach { c ->
                            val key = if (c == '\n') 0xff0d else c.code
                            onKey(key, true)
                            onKey(key, false)
                        }
                    } else if (value.length < keyboardText.length) {
                        repeat(keyboardText.length - value.length) {
                            onKey(0xff08, true)
                            onKey(0xff08, false)
                        }
                    }
                    keyboardText = ""
                },
                textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0xCC263238))
                    .padding(12.dp)
            )
        }
    }
}

@Composable
private fun ToolbarButton(label: String, onClick: () -> Unit) {
    BasicText(
        label,
        style = TextStyle(color = Color.White, fontSize = 13.sp),
        modifier = Modifier
            .clickable(onClick = onClick)
            .background(Color(0x66000000))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    )
}
