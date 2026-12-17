// SPDX-License-Identifier: AGPL-3.0-or-later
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.ui.graphics.ImageBitmap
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

    /** Cursor drawn by the client itself; null hides it. */
    var cursor by mutableStateOf<CursorImage?>(null)
        private set

    data class CursorImage(val bitmap: ImageBitmap, val hotX: Int, val hotY: Int)

    private var pixels = IntArray(0)

    /** GL 直通上传用的原始像素与尺寸；RFB 线程写，GL 线程读，所以标 @Volatile。 */
    @Volatile
    var rawPixels: IntArray = IntArray(0)
        private set
    @Volatile
    var rawWidth: Int = 0
        private set
    @Volatile
    var rawHeight: Int = 0
        private set

    private val dirty = FrameDirty()
    private var frameCount = 0
    private var fpsSince = System.nanoTime()

    var framesPerSecond by mutableIntStateOf(0)
        private set

    /** 取走脏矩形；GL 线程每帧调用一次。 */
    fun takeDirty(): FrameDirty.Rect? = dirty.take()

    private fun tick() {
        frameCount++
        val now = System.nanoTime()
        val elapsed = now - fpsSince
        if (elapsed >= 1_000_000_000L) {
            framesPerSecond = (frameCount * 1_000_000_000L / elapsed).toInt()
            frameCount = 0
            fpsSince = now
        }
    }

    fun resize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        width = w
        height = h
        pixels = IntArray(w * h)
        rawPixels = pixels
        rawWidth = w
        rawHeight = h
        dirty.addAll(w, h)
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
        dirty.add(left, top, copyWidth, bottom - top, fbWidth, fbHeight)
        tick()
        version++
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
        dirty.add(left, top, copyWidth, bottom - top, fbWidth, fbHeight)
        tick()
        version++
    }

    /**
     * Replaces the locally drawn cursor. A zero-sized cursor (the RFB way of
     * saying "hide it") clears it.
     */
    fun setCursor(hotX: Int, hotY: Int, w: Int, h: Int, argb: IntArray) {
        cursor = if (w <= 0 || h <= 0 || argb.size < w * h) {
            null
        } else {
            CursorImage(
                Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888).asImageBitmap(),
                hotX,
                hotY
            )
        }
    }
}

@Composable
fun VncScreen(
    frame: FrameBuffer,
    status: String,
    onPointer: (Int, Int, Int) -> Unit,
    onKey: (Int, Boolean) -> Unit,
    onDisconnect: () -> Unit,
    onFullscreen: () -> Unit,
    /** true 时帧只上 GL 纹理（[VncGlView]），Compose 这边只画光标与工具栏。 */
    useGl: Boolean = false,
    onToggleGl: (() -> Unit)? = null
) {
    var lastPosition by remember { mutableStateOf(Offset.Zero) }
    var pointerSeen by remember { mutableStateOf(false) }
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

        if (useGl) {
            VncGlView(frame, Modifier.fillMaxSize())
        }

        val bitmap = frame.bitmap
        val cursorImage = frame.cursor
        @Suppress("UNUSED_VARIABLE")
        val version = frame.version

        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(scale, left, top, frame.width, frame.height) {
                    detectDragGestures(
                        onDragStart = { position ->
                            lastPosition = position
                            pointerSeen = true
                            val (x, y) = map(position)
                            onPointer(x, y, 1)
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            lastPosition = change.position
                            pointerSeen = true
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
                            pointerSeen = true
                            val (x, y) = map(position)
                            onPointer(x, y, 1)
                            onPointer(x, y, 0)
                        },
                        onLongPress = { position ->
                            lastPosition = position
                            pointerSeen = true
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
                                val change = event.changes.firstOrNull()
                                val delta = change?.scrollDelta?.y ?: 0f
                                if (change != null) {
                                    lastPosition = change.position
                                    pointerSeen = true
                                }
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
            if (!useGl && bitmap != null && version >= 0) {
                drawImage(
                    bitmap.asImageBitmap(),
                    dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                    dstSize = IntSize(shownWidth.roundToInt(), shownHeight.roundToInt())
                )
            }
            if (cursorImage != null && pointerSeen) {
                drawImage(
                    cursorImage.bitmap,
                    dstOffset = IntOffset(
                        (lastPosition.x - cursorImage.hotX * scale).roundToInt(),
                        (lastPosition.y - cursorImage.hotY * scale).roundToInt()
                    ),
                    dstSize = IntSize(
                        (cursorImage.bitmap.width * scale).roundToInt().coerceAtLeast(1),
                        (cursorImage.bitmap.height * scale).roundToInt().coerceAtLeast(1)
                    )
                )
            }
        }

        androidx.compose.foundation.layout.Column(
            Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .fillMaxWidth()
        ) {
            BasicText(
                status,
                style = TextStyle(color = Color(0xFFB0BEC5), fontSize = 12.sp),
                maxLines = 2,
                modifier = Modifier.padding(bottom = 6.dp)
            )
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
        ) {
            ToolbarButton("键盘") { showKeyboard = !showKeyboard }
            if (onToggleGl != null) {
                if (useGl) {
                    BasicText(
                        "GLES ${frame.framesPerSecond}fps",
                        style = TextStyle(color = Color(0xFF7FD1B9), fontSize = 12.sp),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
                ToolbarButton(if (useGl) "软绘" else "GLES") { onToggleGl() }
            }
            ToolbarButton("全屏") { onFullscreen() }
            ToolbarButton("断开") { onDisconnect() }
        }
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
