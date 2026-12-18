/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 宿主自检：用软件 GL 画一张纹理四边形 + 半透明色块，推到 fb 文件，验证光栅是真的在工作 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef void *EGLDisplay_t;
extern EGLDisplay_t eglGetDisplay(void *);
extern int eglInitialize(EGLDisplay_t, int *, int *);
extern int eglChooseConfig(EGLDisplay_t, const int *, void **, int, int *);
extern void *eglCreateWindowSurface(EGLDisplay_t, void *, void *, const int *);
extern void *eglCreateContext(EGLDisplay_t, void *, void *, const int *);
extern int eglMakeCurrent(EGLDisplay_t, void *, void *, void *);
extern int eglSwapBuffers(EGLDisplay_t, void *);
extern const char *eglQueryString(EGLDisplay_t, int);

extern void glGenTextures(int, unsigned *);
extern void glBindTexture(unsigned, unsigned);
extern void glTexImage2D(unsigned, int, int, int, int, int, unsigned, unsigned, const void *);
extern void glTexParameteri(unsigned, unsigned, int);
extern void glEnableVertexAttribArray(unsigned);
extern void glVertexAttribPointer(unsigned, int, unsigned, unsigned char, int, const void *);
extern unsigned glCreateShader(unsigned);
extern void glShaderSource(unsigned, int, const char *const *, const int *);
extern void glCompileShader(unsigned);
extern unsigned glCreateProgram(void);
extern void glAttachShader(unsigned, unsigned);
extern void glLinkProgram(unsigned);
extern void glUseProgram(unsigned);
extern int glGetUniformLocation(unsigned, const char *);
extern void glUniform1i(int, int);
extern void glUniform4f(int, float, float, float, float);
extern void glUniformMatrix4fv(int, int, unsigned char, const float *);
extern void glClearColor(float, float, float, float);
extern void glClear(unsigned);
extern void glEnable(unsigned);
extern void glBlendFunc(unsigned, unsigned);
extern void glViewport(int, int, int, int);
extern void glDrawArrays(unsigned, int, int);

int main(void)
{
    EGLDisplay_t dpy = eglGetDisplay(0);
    eglInitialize(dpy, NULL, NULL);
    void *cfg = NULL;
    int n = 0;
    eglChooseConfig(dpy, NULL, &cfg, 1, &n);
    void *surf = eglCreateWindowSurface(dpy, cfg, 0, NULL);
    void *ctx = eglCreateContext(dpy, cfg, 0, NULL);
    if (!eglMakeCurrent(dpy, surf, surf, ctx)) { printf("makecurrent failed\n"); return 1; }

    /* 4x4 棋盘纹理 */
    unsigned char tex[4 * 4 * 4];
    for (int y = 0; y < 4; y++)
        for (int x = 0; x < 4; x++) {
            int on = (x + y) & 1;
            unsigned char *p = &tex[(y * 4 + x) * 4];
            p[0] = on ? 0x2E : 0xD8;
            p[1] = on ? 0x86 : 0xEC;
            p[2] = on ? 0xDE : 0xFF;
            p[3] = 255;
        }
    unsigned t = 0;
    glGenTextures(1, &t);
    glBindTexture(0x0DE1, t);
    glTexImage2D(0x0DE1, 0, 0x1908, 4, 4, 0, 0x1908, 0x1401, tex);
    glTexParameteri(0x0DE1, 0x2801, 0x2600);

    const char *vs =
        "uniform mat4 u_mvp;\n"
        "attribute vec4 a_position;\n"
        "attribute vec2 a_texcoord;\n"
        "varying vec2 v_texcoord;\n"
        "void main(){ gl_Position = u_mvp * a_position; v_texcoord = a_texcoord; }\n";
    const char *fs =
        "precision mediump float;\n"
        "uniform sampler2D s_tex;\n"
        "uniform lowp vec4 u_color;\n"
        "varying vec2 v_texcoord;\n"
        "void main(){ gl_FragColor = texture2D(s_tex, v_texcoord) * u_color; }\n";

    unsigned v = glCreateShader(0x8B31);
    glShaderSource(v, 1, &vs, NULL);
    glCompileShader(v);
    unsigned f = glCreateShader(0x8B30);
    glShaderSource(f, 1, &fs, NULL);
    glCompileShader(f);
    unsigned prog = glCreateProgram();
    glAttachShader(prog, v);
    glAttachShader(prog, f);
    glLinkProgram(prog);
    glUseProgram(prog);

    float mvp[16] = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    glUniformMatrix4fv(glGetUniformLocation(prog, "u_mvp"), 1, 0, mvp);
    glUniform1i(glGetUniformLocation(prog, "s_tex"), 0);
    glUniform4f(glGetUniformLocation(prog, "u_color"), 1, 1, 1, 1);

    float pos[] = {-1, -1, 0, 1,  1, -1, 0, 1,  1, 1, 0, 1,
                   -1, -1, 0, 1,  1, 1, 0, 1,  -1, 1, 0, 1};
    float tcs[] = {0, 1,  1, 1,  1, 0,  0, 1,  1, 0,  0, 0};
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 4, 0x1406, 0, 0, pos);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, 0x1406, 0, 0, tcs);

    glViewport(0, 0, 0, 0);
    glClearColor(0.05f, 0.06f, 0.08f, 1.0f);
    glClear(0x4000);
    glEnable(0x0BE2);
    glBlendFunc(0x0302, 0x0303);
    glDrawArrays(0x0004, 0, 6);

    /* 盖一层半透明色块（同样走混合路径） */
    glUniform4f(glGetUniformLocation(prog, "u_color"), 0.1f, 0.45f, 0.95f, 0.55f);
    float pos2[] = {-1, -1, 0, 1,  0.2f, -1, 0, 1,  0.2f, 0.6f, 0, 1,
                    -1, -1, 0, 1,  0.2f, 0.6f, 0, 1,  -1, 0.6f, 0, 1};
    float tcs2[] = {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f};
    glVertexAttribPointer(0, 4, 0x1406, 0, 0, pos2);
    glVertexAttribPointer(1, 2, 0x1406, 0, 0, tcs2);
    glDrawArrays(0x0004, 0, 6);

    eglSwapBuffers(dpy, surf);
    printf("render ok, EGL=%s\n", eglQueryString(dpy, 0x3054));
    return 0;
}