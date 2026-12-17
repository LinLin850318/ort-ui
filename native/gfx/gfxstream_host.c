/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * gfxstream_host —— 容器路线的 gfxstream host 端（本进程内重放）
 *
 * guest 侧（容器里的 libEGL/libGLESv2 壳）把调用录成 ASG 命令流，这里解码后
 * 直接打到自研软件 GL 上，最后 eglSwapBuffers 把 RGB565 帧推进 ORTUI_FB。
 *
 * 能跑通的就是「命令流 → 光栅化 → 帧」整条路：纹理上传、自定义 GLSL（含分支/循环，
 * 走 glsl_vm 解释器）、多 attachment 都由软 GL 负责，这里只做协议与状态机。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#include "gfxstream_proto.h"
#include "softgl.h"
#include "andgfx.h"

/* 软 GL 的入口（从 libGLESv2 链接进来）；类型统一来自 softgl.h */

extern void  glViewport(GLint, GLint, GLsizei, GLsizei);
extern GLuint glCreateShader(GLenum);
extern void  glShaderSource(GLuint, GLsizei, const GLchar *const *, const GLint *);
extern void  glCompileShader(GLuint);
extern GLuint glCreateProgram(void);
extern void  glAttachShader(GLuint, GLuint);
extern void  glLinkProgram(GLuint);
extern void  glUseProgram(GLuint);
extern GLint glGetUniformLocation(GLuint, const GLchar *);
extern void  glUniform4f(GLint, GLfloat, GLfloat, GLfloat, GLfloat);
extern void  glUniform1i(GLint, GLint);
extern void  glGenTextures(GLsizei, GLuint *);
extern void  glBindTexture(GLenum, GLuint);
extern void  glTexImage2D(GLenum, GLint, GLint, GLsizei, GLsizei, GLint, GLenum, GLenum, const void *);
extern void  glTexParameteri(GLenum, GLenum, GLint);
extern void  glActiveTexture(GLenum);
extern void  glClearColor(GLfloat, GLfloat, GLfloat, GLfloat);
extern void  glClear(unsigned int);
extern void  glEnable(GLenum);
extern void  glDisable(GLenum);
extern void  glDrawArrays(GLenum, GLint, GLsizei);
extern void  glEnableVertexAttribArray(GLuint);
extern void  glVertexAttribPointer(GLuint, GLint, GLenum, GLboolean, GLsizei, const void *);
extern void  glFinish(void);
extern void glReadPixels(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *);


#define GL_VERTEX_SHADER   0x8B31
#define GL_FRAGMENT_SHADER 0x8B30
#define GL_TEXTURE_2D      0x0DE1
#define GL_RGBA            0x1908
#define GL_UNSIGNED_BYTE   0x1401
#define GL_TRIANGLE_STRIP  0x0005
#define GL_COLOR_BUFFER_BIT 0x00004000
#define GL_DEPTH_BUFFER_BIT 0x00000100
#define GL_TEXTURE0        0x84C0
#define GL_DEPTH_TEST      0x0B71
#define GL_BLEND           0x0BE2
#define GL_SRC_ALPHA       0x0302
#define GL_ONE_MINUS_SRC_ALPHA 0x0303

typedef struct {
    int width, height;
    int have_surface;
    GLuint prog;
    int tex_ids[16];
    GLuint texs[16];
    int tex_count;
} asg_state_t;

static asg_state_t g;
static int gfxstream_getenv_fb(void) { return getenv("ORTUI_FB") != NULL; }

size_t asg_begin(uint8_t *buf, size_t cap)
{
    if (cap < 4) return 0;
    uint32_t m = ASG_MAGIC;
    memcpy(buf, &m, 4);
    return 4;
}

size_t asg_put(uint8_t *buf, size_t cap, size_t off, uint32_t op, const void *payload, uint32_t len)
{
    if (off + 8 + len > cap) return off;
    memcpy(buf + off, &op, 4);
    memcpy(buf + off + 4, &len, 4);
    if (len) memcpy(buf + off + 8, payload, len);
    return off + 8 + len;
}

/* ---- 内部 ---- */
/* 容器里没有 PNG 编码器，导 PPM（P6）足够验证像素 */
static void dump_png(const char *path, int w, int h)
{
    unsigned char *px = (unsigned char *)malloc((size_t)w * h * 4);
    if (!px) return;
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, px);
    FILE *f = fopen(path, "wb");
    if (!f) return;
    /* 写 PPM，省掉 zlib 依赖；需要 PNG 时外部转 */
    fprintf(f, "P6\n%d %d\n255\n", w, h);
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            unsigned char *q = px + ((size_t)y * w + x) * 4;
            fwrite(q, 1, 3, f);
        }
    fclose(f);
    free(px);
}

static int build_program(const char *vs, const char *fs)
{
    GLuint v = glCreateShader(GL_VERTEX_SHADER);
    glShaderSource(v, 1, &vs, NULL);
    glCompileShader(v);
    GLuint f = glCreateShader(GL_FRAGMENT_SHADER);
    glShaderSource(f, 1, &fs, NULL);
    glCompileShader(f);
    GLuint p = glCreateProgram();
    glAttachShader(p, v);
    glAttachShader(p, f);
    glLinkProgram(p);
    glUseProgram(p);
    return (int)p;
}

static AgSurface *g_surf = NULL;

/* 在容器/宿主里跑之前先把「窗口」建起来：一张软表面 + 绑定成当前绘制目标 */
static int g_surf_w = 0, g_surf_h = 0;

int gfxstream_init(int w, int h)
{
    /* 常驻 daemon 可能被不同尺寸的 guest 连接复用：尺寸变了就换表面 */
    if (!g_surf || g_surf_w != w || g_surf_h != h) {
        if (g_surf) ag_surface_free(g_surf);
        g_surf = ag_surface_new(w, h);
        g_surf_w = w; g_surf_h = h;
    }
    if (!g_surf) return -1;
    sg_bind_surface(g_surf);
    glViewport(0, 0, w, h);
    return 0;
}

const void *gfxstream_surface(void) { return g_surf; }

int gfxstream_replay(const uint8_t *stream, size_t len, const char *dump_path);
int gfxstream_last_frames = 0, gfxstream_last_draws = 0;

int gfxstream_replay(const uint8_t *stream, size_t len, const char *dump_path)
{
    if (!stream || len < 4) return -1;
    uint32_t magic;
    memcpy(&magic, stream, 4);
    if (magic != ASG_MAGIC) return -2;

    memset(&g, 0, sizeof g);
    g.width = 320; g.height = 240;
    size_t off = 4;
    int frames = 0, draws = 0;

    while (off + 8 <= len) {
        uint32_t op, plen;
        memcpy(&op, stream + off, 4);
        memcpy(&plen, stream + off + 4, 4);
        const uint8_t *p = stream + off + 8;
        if (off + 8 + plen > len) break;
        off += 8 + plen;

        switch (op) {
        case OP_SET_WINDOW_SIZE: {
            int32_t w, h;
            memcpy(&w, p, 4); memcpy(&h, p + 4, 4);
            g.width = w; g.height = h;
            gfxstream_init(w, h);
            printf("[asg] window %dx%d\n", w, h);
            break;
        }
        case OP_CREATE_CONTEXT:
            printf("[asg] create context gles%d\n", plen >= 4 ? *(const int32_t *)p : 2);
            break;
        case OP_CREATE_SURFACE: {
            int32_t w, h;
            memcpy(&w, p, 4); memcpy(&h, p + 4, 4);
            g.width = w; g.height = h; g.have_surface = 1;
            gfxstream_init(w, h);
            glViewport(0, 0, w, h);
            printf("[asg] create surface %dx%d\n", w, h);
            break;
        }
        case OP_MAKE_CURRENT:
            printf("[asg] make current\n");
            break;
        case OP_UPLOAD_TEXTURE: {
            int32_t id, w, h;
            memcpy(&id, p, 4); memcpy(&w, p + 4, 4); memcpy(&h, p + 8, 4);
            const void *px = p + 12;
            GLuint t;
            glGenTextures(1, &t);
            glBindTexture(GL_TEXTURE_2D, t);
            glTexImage2D(GL_TEXTURE_2D, 0, 4, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, px);
            glTexParameteri(GL_TEXTURE_2D, 0x2801 /* MIN_FILTER */, 0x2601 /* LINEAR */);
            glTexParameteri(GL_TEXTURE_2D, 0x2800 /* MAG_FILTER */, 0x2601);
            glTexParameteri(GL_TEXTURE_2D, 0x2802 /* WRAP_S */, 0x812F /* CLAMP_TO_EDGE */);
            glTexParameteri(GL_TEXTURE_2D, 0x2803 /* WRAP_T */, 0x812F);
            if (g.tex_count < 16) { g.tex_ids[g.tex_count] = id; g.texs[g.tex_count] = t; g.tex_count++; }
            printf("[asg] upload texture id=%d %dx%d (%u)\n", id, w, h, t);
            break;
        }
        case OP_SET_SHADERS: {
            if (plen < 8) break;
            int32_t vl, fl;
            memcpy(&vl, p, 4);
            const char *vs = (const char *)p + 4;
            memcpy(&fl, p + 4 + vl, 4);
            const char *fs = (const char *)p + 4 + vl + 4;
            g.prog = (GLuint)build_program(vs, fs);
            printf("[asg] set shaders vs=%d fs=%d prog=%u\n", vl, fl, g.prog);
            break;
        }
        case OP_DRAW_QUAD: {
            float x0, y0, x1, y1;
            uint32_t color, texid;
            memcpy(&x0, p, 4); memcpy(&y0, p + 4, 4);
            memcpy(&x1, p + 8, 4); memcpy(&y1, p + 12, 4);
            memcpy(&color, p + 16, 4); memcpy(&texid, p + 20, 4);
            glViewport((GLint)x0, (GLint)y0, (GLsizei)(x1 - x0), (GLsizei)(y1 - y0));
            GLint loc = glGetUniformLocation(g.prog, "uColor");
            if (loc >= 0)
                glUniform4f(loc, ((color >> 16) & 0xFF) / 255.0f, ((color >> 8) & 0xFF) / 255.0f,
                            (color & 0xFF) / 255.0f, ((color >> 24) & 0xFF) / 255.0f);
            if (texid) {
                for (int i = 0; i < g.tex_count; i++)
                    if ((uint32_t)g.tex_ids[i] == texid) {
                        glActiveTexture(GL_TEXTURE0);
                        glBindTexture(GL_TEXTURE_2D, g.texs[i]);
                        GLint tl = glGetUniformLocation(g.prog, "uTex");
                        if (tl >= 0) glUniform1i(tl, 0);
                        break;
                    }
            }
            /* 软 GL 没有固定管线：自己喂两组属性（位置 xyzw、纹理坐标 uv） */
            static const float vier[6 * 4] = {
                -1, -1, 0, 1,  1, -1, 0, 1,  1, 1, 0, 1,
                -1, -1, 0, 1,  1,  1, 0, 1, -1, 1, 0, 1,
            };
            static const float vu[6 * 2] = {
                0, 0,  1, 0,  1, 1,
                0, 0,  1, 1,  0, 1,
            };
            glEnableVertexAttribArray(0);
            glVertexAttribPointer(0, 4, 0x1406 /* GL_FLOAT */, 0, 0, vier);
            glEnableVertexAttribArray(1);
            glVertexAttribPointer(1, 2, 0x1406, 0, 0, vu);
            glDrawArrays(0x0004 /* TRIANGLES */, 0, 6);
            draws++;
            printf("[asg] draw quad (%d,%d)-(%d,%d) color=%08x tex=%u\n",
                   (int)x0, (int)y0, (int)x1, (int)y1, color, texid);
            break;
        }
        case OP_SWAP:
            glFinish();
            frames++;
            printf("[asg] swap frame=%d\n", frames);
            break;
        case OP_SIMPLE_STRING:
            printf("[asg] simple-string (ignored, %u bytes)\n", plen);
            break;
        case OP_FINISH:
            goto done;
        case OP_CLEAR: {
            uint32_t c = plen >= 4 ? *(const uint32_t *)p : 0;
            float r = ((c >> 16) & 0xFF) / 255.0f, gg = ((c >> 8) & 0xFF) / 255.0f;
            float b = (c & 0xFF) / 255.0f, a = ((c >> 24) & 0xFF) / 255.0f;
            glClearColor(r, gg, b, a);
            glClear(0x4000 /* GL_COLOR_BUFFER_BIT */);
            printf("[asg] clear color=%08x\n", c);
            break;
        }
        default:
            printf("[asg] unknown op %u (%u bytes), skipped\n", op, plen);
            break;
        }
    }
done:
    glFinish();
    if (dump_path) dump_png(dump_path, g.width, g.height);
    if (gfxstream_getenv_fb()) ag_present(g_surf);
    gfxstream_last_frames = frames;
    gfxstream_last_draws = draws;
    printf("[asg] replayed: frames=%d draws=%d\n", frames, draws);
    return frames > 0 ? 0 : -3;
}