/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 复杂片元着色器 + 深度 + mipmap 自检：把结果读回来打印，肉眼和数值都能验 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef void *EGD;
extern EGD eglGetDisplay(void *);
extern int eglInitialize(EGD, int *, int *);
extern int eglChooseConfig(EGD, const int *, void **, int, int *);
extern void *eglCreateWindowSurface(EGD, void *, void *, const int *);
extern void *eglCreateContext(EGD, void *, void *, const int *);
extern int eglMakeCurrent(EGD, void *, void *, void *);
extern int eglSwapBuffers(EGD, void *);

extern void glGenTextures(int, unsigned *);
extern void glBindTexture(unsigned, unsigned);
extern void glTexImage2D(unsigned, int, int, int, int, int, unsigned, unsigned, const void *);
extern void glTexParameteri(unsigned, unsigned, int);
extern void glGenerateMipmap(unsigned);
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
extern void glDepthFunc(unsigned);
extern void glViewport(int, int, int, int);
extern void glDrawArrays(unsigned, int, int);
extern void glReadPixels(int, int, int, int, unsigned, unsigned, void *);

static unsigned prog_with(const char *fs)
{
    const char *vs =
        "uniform mat4 u_mvp;\n"
        "attribute vec4 a_position;\n"
        "attribute vec2 a_texcoord;\n"
        "varying vec2 v_texcoord;\n"
        "void main(){ gl_Position = u_mvp * a_position; v_texcoord = a_texcoord; }\n";
    unsigned v = glCreateShader(0x8B31);
    glShaderSource(v, 1, &vs, NULL);
    glCompileShader(v);
    unsigned f = glCreateShader(0x8B30);
    glShaderSource(f, 1, &fs, NULL);
    glCompileShader(f);
    unsigned p = glCreateProgram();
    glAttachShader(p, v);
    glAttachShader(p, f);
    glLinkProgram(p);
    return p;
}

int main(void)
{
    EGD dpy = eglGetDisplay(0);
    eglInitialize(dpy, NULL, NULL);
    void *cfg = NULL;
    int n = 0;
    eglChooseConfig(dpy, NULL, &cfg, 1, &n);
    void *surf = eglCreateWindowSurface(dpy, cfg, 0, NULL);
    void *ctx = eglCreateContext(dpy, cfg, 0, NULL);
    eglMakeCurrent(dpy, surf, surf, ctx);

    /* 8x8 纹理，用来同时验证 mipmap 链 */
    unsigned char tex[8 * 8 * 4];
    for (int y = 0; y < 8; y++)
        for (int x = 0; x < 8; x++) {
            unsigned char *p = &tex[(y * 8 + x) * 4];
            p[0] = (unsigned char)(x * 32);
            p[1] = (unsigned char)(y * 32);
            p[2] = 128;
            p[3] = 255;
        }
    unsigned t = 0;
    glGenTextures(1, &t);
    glBindTexture(0x0DE1, t);
    glTexImage2D(0x0DE1, 0, 0x1908, 8, 8, 0, 0x1908, 0x1401, tex);
    glTexParameteri(0x0DE1, 0x2801, 0x2703);   /* GL_LINEAR_MIPMAP_LINEAR */
    glGenerateMipmap(0x0DE1);

    const char *fs_complex =
        "precision mediump float;\n"
        "uniform sampler2D s_tex;\n"
        "uniform lowp vec4 u_color;\n"
        "varying vec2 v_texcoord;\n"
        "void main() {\n"
        "  vec4 acc = vec4(0.0);\n"
        "  for (int i = 0; i < 8; i++) {\n"
        "    float k = float(i) / 8.0;\n"
        "    acc = acc + vec4(k * 0.12, v_texcoord.y, 1.0 - k, 1.0);\n"
        "  }\n"
        "  acc = acc / 8.0;\n"
        "  if (v_texcoord.x > 0.5) {\n"
        "    acc = mix(acc, texture2D(s_tex, v_texcoord), 0.5);\n"
        "  }\n"
        "  gl_FragColor = acc;\n"
        "}\n";

    unsigned prog = prog_with(fs_complex);
    glUseProgram(prog);
    float mvp[16] = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    glUniformMatrix4fv(glGetUniformLocation(prog, "u_mvp"), 1, 0, mvp);
    glUniform1i(glGetUniformLocation(prog, "s_tex"), 0);
    glUniform4f(glGetUniformLocation(prog, "u_color"), 0.1f, 0.45f, 0.95f, 1.0f);

    float pos[] = {-1, -1, 0, 1,  1, -1, 0, 1,  1, 1, 0, 1,
                   -1, -1, 0, 1,  1, 1, 0, 1,  -1, 1, 0, 1};
    float tcs[] = {0, 1,  1, 1,  1, 0,  0, 1,  1, 0,  0, 0};
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 4, 0x1406, 0, 0, pos);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, 0x1406, 0, 0, tcs);

    glViewport(0, 0, 0, 0);
    glClearColor(0, 0, 0, 1);
    glClear(0x4100);          /* color + depth */
    glEnable(0x0B71);          /* DEPTH_TEST */
    glDepthFunc(0x0201);       /* LESS */
    glEnable(0x0BE2);
    glBlendFunc(0x0302, 0x0303);
    glDrawArrays(0x0004, 0, 6);

    unsigned char out[160 * 120 * 4];
    glReadPixels(0, 0, 160, 120, 0x1908, 0x1401, out);
    printf("left  px(20,60)  = %d %d %d %d\n", out[(60 * 160 + 20) * 4], out[(60 * 160 + 20) * 4 + 1],
           out[(60 * 160 + 20) * 4 + 2], out[(60 * 160 + 20) * 4 + 3]);
    printf("right px(140,60) = %d %d %d %d\n", out[(60 * 160 + 140) * 4], out[(60 * 160 + 140) * 4 + 1],
           out[(60 * 160 + 140) * 4 + 2], out[(60 * 160 + 140) * 4 + 3]);
    eglSwapBuffers(dpy, surf);
    return 0;
}