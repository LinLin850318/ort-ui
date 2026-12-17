/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * test_gfxenc —— 以客机 app 的方式链接 libgfxenc.so，走 EGL/GLES2 标准调用录一帧：
 * 清屏 → 上传 64x64 棋盘纹理 → 写着色器 → 画全屏四边形 → eglSwapBuffers。
 * 设 GFXSTREAM_SOCK 时由宿主 gfxstreamd 重放并出 PPM。
 */
#include "gfxenc.h"
#include <stdio.h>
#include <string.h>
#include <stdlib.h>

static const char *VS =
"attribute vec2 aPos;\nvarying vec2 v_uv;\n"
"void main(){ v_uv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }\n";
static const char *FS =
"precision mediump float;\nvarying vec2 v_uv;\nuniform sampler2D uTex;\n"
"void main(){ gl_FragColor = texture2D(uTex, v_uv); }\n";

int main(void)
{
    EGLDisplay d = eglGetDisplay(0);
    EGLint maj, min;
    if (!eglInitialize(d, &maj, &min)) { printf("[gfxenc] eglInitialize 失败\n"); return 1; }
    EGLConfig cfg;
    EGLint n = 0;
    eglChooseConfig(d, NULL, &cfg, 1, &n);
    struct gfe_window win = { 320, 200 };
    EGLSurface s = eglCreateWindowSurface(d, cfg, &win, NULL);
    EGLContext c = eglCreateContext(d, cfg, NULL, NULL);
    if (!s || !c || !eglMakeCurrent(d, s, s, c)) { printf("[gfxenc] 建表面/上下文失败\n"); return 1; }

    glClearColor(0.1f, 0.2f, 0.3f, 1.0f);
    glClear(0x4000);

    GLuint tex = 0;
    glGenTextures(1, &tex);
    glBindTexture(0x0DE1, tex);
    static unsigned char img[64 * 64 * 4];
    for (int y = 0; y < 64; y++)
        for (int x = 0; x < 64; x++) {
            unsigned char *q = img + (y * 64 + x) * 4;
            int k = ((x / 8) + (y / 8)) & 1;
            q[0] = k ? 230 : 40; q[1] = k ? 90 : 180; q[2] = k ? 40 : 210; q[3] = 255;
        }
    glTexImage2D(0x0DE1, 0, 4, 64, 64, 0, 0x1908 /* GL_RGBA */, 0x1401, img);

    GLuint vs = glCreateShader(0x8B31 /* VERTEX_SHADER */);
    glShaderSource(vs, 1, &VS, NULL);
    glCompileShader(vs);
    GLuint fs = glCreateShader(0x8B30 /* FRAGMENT_SHADER */);
    glShaderSource(fs, 1, &FS, NULL);
    glCompileShader(fs);
    GLuint p = glCreateProgram();
    glAttachShader(p, vs);
    glAttachShader(p, fs);
    glLinkProgram(p);
    glUseProgram(p);

    glViewport(0, 0, 320, 200);
    glColor4f(1.0f, 1.0f, 1.0f, 1.0f);
    glDrawArrays(0x0004 /* GL_TRIANGLES */, 0, 6);
    glFinish();

    int ok = eglSwapBuffers(d, s);
    printf("[gfxenc] swap %s\n", ok ? "OK" : "失败");
    return ok ? 0 : 1;
}
