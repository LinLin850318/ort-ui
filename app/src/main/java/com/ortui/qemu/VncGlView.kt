package com.ortui.qemu

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * VNC 帧直接上纹理。
 *
 * 和 [VncScreen] 里那条 drawImage 的区别：那条是每帧把 Bitmap 交给 Compose 的
 * Canvas（CPU 合成，再让 RenderThread 上传），这条是自己持有一块 GL 纹理，
 * RFB 线程改了帧缓冲之后只把整帧 texSubImage2D 进纹理，再用一个全屏四边形画出来。
 * 缩放、留黑边都在顶点里算，Compose 只负责手势和叠加的工具栏。
 *
 * 纹理上传用 [GLUtils.texSubImage2D]，因为它按 Bitmap 的真实通道顺序搬字节，
 * 省掉一次 IntArray → RGBA ByteBuffer 的 CPU 转换。
 */
@Composable
fun VncGlView(frame: FrameBuffer, modifier: Modifier = Modifier) {
    val version = frame.version
    AndroidView(
        modifier = modifier,
        factory = { context ->
            GLSurfaceView(context).apply {
                setEGLContextClientVersion(2)
                preserveEGLContextOnPause = true
                setRenderer(VncGlRenderer(frame))
                renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
            }
        },
        update = { view ->
            // 帧缓冲的新版本号一到就只画一帧，避免空转耗电。
            view.requestRender()
        }
    )
}

private class VncGlRenderer(private val frame: FrameBuffer) : GLSurfaceView.Renderer {

    private var program = 0
    private var texture = 0
    private var aPosition = -1
    private var aTexCoord = -1
    private var uTexture = -1
    private var textureWidth = 0
    private var textureHeight = 0
    private var uploadedVersion = -1
    private var viewWidth = 1
    private var viewHeight = 1

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = buildProgram()
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexture = GLES20.glGetUniformLocation(program, "uTexture")
        texture = createTexture()
        textureWidth = 0
        textureHeight = 0
        uploadedVersion = -1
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
        val bitmap = frame.bitmap ?: return
        if (bitmap.width != textureWidth || bitmap.height != textureHeight) {
            allocate(bitmap)
        }
        if (uploadedVersion != frame.version) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            uploadedVersion = frame.version
        }
        draw()
    }

    private fun allocate(bitmap: Bitmap) {
        textureWidth = bitmap.width
        textureHeight = bitmap.height
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        uploadedVersion = -1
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
        // 纹理 v=0 是 Bitmap 的第一行，也就是画面顶部，所以上面的顶点给 v=0。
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

        const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}