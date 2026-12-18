// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * VNC 帧直接上纹理。
 *
 * 和 [VncScreen] 里那条 drawImage 的区别：那条是每帧把 Bitmap 交给 Compose 的
 * Canvas（CPU 合成，再让 RenderThread 整张上传），这条自己持有一块 GL 纹理，
 * RFB 线程写进 [FrameBuffer.rawPixels] 之后，只把脏矩形 `glTexSubImage2D` 进纹理。
 *
 * 两条上传实现，按设备能力自动选：
 *  - GLES3：直接把整帧 IntArray 包一层 IntBuffer（不拷贝），用 `GL_UNPACK_ROW_LENGTH`
 *    让 GL 按整帧行宽往下走，只读脏的那几行。RGBA/UNSIGNED_BYTE 在小端机器上按
 *    B,G,R,A 读入，片元着色器里再换回来。
 *  - GLES2：退回 Bitmap + GLUtils 整帧上传，保证老 GPU 也有画面。
 *
 * 缩放与留黑边都在顶点里算，Compose 只负责手势、光标和工具栏。
 */
@Composable
fun VncGlView(frame: FrameBuffer, modifier: Modifier = Modifier) {
    // 读一次版本号，让 RFB 更新能触发重组 -> update -> requestRender。
    @Suppress("UNUSED_VARIABLE")
    val version = frame.version
    AndroidView(
        modifier = modifier,
        factory = { context ->
            GLSurfaceView(context).apply {
                setEGLContextClientVersion(3)
                preserveEGLContextOnPause = true
                setRenderer(VncGlRenderer(frame))
                renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
            }
        },
        update = { view -> view.requestRender() }
    )
}

private class VncGlRenderer(private val frame: FrameBuffer) : GLSurfaceView.Renderer {

    private var program = 0
    private var texture = 0
    private var aPosition = -1
    private var aTexCoord = -1
    private var uTexture = -1
    private var uSwap = -1
    private var textureWidth = 0
    private var textureHeight = 0
    private var uploadedVersion = -1
    private var viewWidth = 1
    private var viewHeight = 1

    /** 当前 EGL 上下文是不是 3.0；决定走哪条上传路。 */
    private var gles3 = false

    /** GLES3 的 B,G,R,A 读入需要着色器换回来；GLUtils 那条已经是正确顺序。 */
    private var swapChannels = false

    /** 换了纹理尺寸之后必须整帧重传一次。 */
    private var dirtyAll = true

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        gles3 = runCatching {
            val major = IntArray(1)
            GLES20.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0)
            major[0] >= 3
        }.getOrDefault(false)
        program = buildProgram()
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexture = GLES20.glGetUniformLocation(program, "uTexture")
        uSwap = GLES20.glGetUniformLocation(program, "uSwap")
        texture = createTexture()
        textureWidth = 0
        textureHeight = 0
        uploadedVersion = -1
        dirtyAll = true
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (program == 0 || texture == 0) return

        val width = frame.rawWidth
        val height = frame.rawHeight
        if (width <= 0 || height <= 0) return

        if (width != textureWidth || height != textureHeight) {
            allocate(width, height)
        }
        upload()
        draw()
    }

    private fun allocate(width: Int, height: Int) {
        textureWidth = width
        textureHeight = height
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        uploadedVersion = -1
        dirtyAll = true
        frame.takeDirty()
    }

    private fun upload() {
        val pixels = frame.rawPixels
        if (pixels.size < textureWidth * textureHeight) return
        val version = frame.version
        val region = frame.takeDirty()
        if (region == null && version == uploadedVersion && !dirtyAll) return

        val left = region?.left ?: 0
        val top = region?.top ?: 0
        val right = region?.right ?: textureWidth
        val bottom = region?.bottom ?: textureHeight
        val regionWidth = right - left
        val regionHeight = bottom - top
        if (regionWidth <= 0 || regionHeight <= 0) {
            uploadedVersion = version
            dirtyAll = false
            return
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        if (gles3) {
            // 整帧 IntArray 不拷贝，靠 UNPACK_ROW_LENGTH 跳过脏矩形两侧。
            val buffer: IntBuffer = IntBuffer.wrap(pixels)
            buffer.position(top * textureWidth + left)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, textureWidth)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, left, top, regionWidth, regionHeight,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer
            )
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
            swapChannels = true
        } else {
            val bitmap = frame.bitmap ?: return
            if (bitmap.width != textureWidth || bitmap.height != textureHeight) return
            android.opengl.GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            swapChannels = false
        }
        uploadedVersion = version
        dirtyAll = false
    }

    private fun draw() {
        if (textureWidth <= 0 || textureHeight <= 0) return
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val frameAspect = textureWidth.toFloat() / textureHeight.toFloat()
        val halfW: Float
        val halfH: Float
        if (frameAspect > viewAspect) {
            halfW = 1f
            halfH = viewAspect / frameAspect
        } else {
            halfH = 1f
            halfW = frameAspect / viewAspect
        }
        // 纹理 v=0 是 Bitmap 第一行，也就是画面顶部，所以上面的顶点给 v=0。
        val quad = floatArrayOf(
            -halfW, -halfH, 0f, 1f,
            halfW, -halfH, 1f, 1f,
            -halfW, halfH, 0f, 0f,
            halfW, halfH, 1f, 0f
        )
        val buffer: FloatBuffer = ByteBuffer
            .allocateDirect(quad.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quad)
                position(0)
            }

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glUniform1i(uSwap, if (swapChannels) 1 else 0)

        buffer.position(0)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, buffer)
        buffer.position(2)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, buffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
    }

    private fun createTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun buildProgram(): Int {
        val vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vertex == 0 || fragment == 0) return 0
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, vertex)
        GLES20.glAttachShader(id, fragment)
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.w("VncGlView", "link failed: " + GLES20.glGetProgramInfoLog(id))
            GLES20.glDeleteProgram(id)
            return 0
        }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        return id
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.w("VncGlView", "compile failed: " + GLES20.glGetShaderInfoLog(shader))
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private companion object {
        const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        // 小端机器上 RGBA/UNSIGNED_BYTE 从 Int 数组读出来是 B,G,R,A，uSwap=1 时换回来。
        const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexture;
            uniform int uSwap;
            varying vec2 vTexCoord;
            void main() {
                vec4 c = texture2D(uTexture, vTexCoord);
                gl_FragColor = uSwap == 1 ? vec4(c.b, c.g, c.r, c.a) : c;
            }
        """
    }
}