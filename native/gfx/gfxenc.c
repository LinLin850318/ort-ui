/* SPDX-License-Identifier: LGPL-3.0-or-later */
#define _GNU_SOURCE
#include "gfxenc.h"
#include "gfxstream_proto.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <sys/socket.h>
#include <sys/un.h>

#define GFE_BUF_CAP (4u << 20)
#define GFE_MAX_SHADER 16
#define GFE_SRC_MAX 8192

static size_t asg_begin_dummy(uint8_t *buf, size_t cap);
static size_t asg_put_dummy(uint8_t *buf, size_t cap, size_t off, uint32_t op, const void *payload, uint32_t len);

static uint8_t g_buf[GFE_BUF_CAP];
static size_t g_off;
static int g_need_prologue = 1;
static struct gfe_window *g_win;
static int g_has_ctx;
static GLuint g_bound_tex;
static uint32_t g_color = 0xFFFFFFFFu; /* 0xAARRGGBB */
static int g_err;

struct gfe_shader { GLuint id; GLenum type; int has_src; char src[GFE_SRC_MAX]; };
static struct gfe_shader g_shaders[GFE_MAX_SHADER];
static int g_nshader;

struct gfe_prog { GLuint id; GLuint vs, fs; };
static struct gfe_prog g_progs[8];
static int g_nprog;

static void ensure_stream(void)
{
    if (g_off == 0) g_off = asg_begin_dummy(g_buf, GFE_BUF_CAP);
    if (!g_need_prologue || !g_win) return;
    g_need_prologue = 0;
    int32_t wh[2] = { g_win->width, g_win->height };
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_SET_WINDOW_SIZE, wh, sizeof wh);
    int32_t ver = 2;
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_CREATE_CONTEXT, &ver, 4);
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_CREATE_SURFACE, wh, sizeof wh);
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_MAKE_CURRENT, NULL, 0);
}

/* 与 gfxstream_host.c 的 asg_begin/asg_put 同格式；guest 侧不链接软 GL，所以本地实现一份 */
static size_t asg_begin_dummy(uint8_t *buf, size_t cap)
{
    if (cap < 4) return 0;
    uint32_t m = ASG_MAGIC;
    memcpy(buf, &m, 4);
    return 4;
}

static size_t asg_put_dummy(uint8_t *buf, size_t cap, size_t off, uint32_t op,
                            const void *payload, uint32_t len)
{
    if (off + 8 + len > cap) return off;
    memcpy(buf + off, &op, 4);
    memcpy(buf + off + 4, &len, 4);
    if (len) memcpy(buf + off + 8, payload, len);
    return off + 8 + len;
}

static void flush_stream(void)
{
    const char *sock = getenv("GFXSTREAM_SOCK");
    const char *dump = getenv("GFXSTREAM_DUMP");
    if (dump && *dump) {
        FILE *f = fopen(dump, "wb");
        if (f) { fwrite(g_buf, 1, g_off, f); fclose(f); }
    }
    if (sock && *sock) {
        int fd = socket(AF_UNIX, SOCK_STREAM, 0);
        if (fd < 0) { g_err = EGL_FALSE; return; }
        struct sockaddr_un a;
        memset(&a, 0, sizeof a);
        a.sun_family = AF_UNIX;
        snprintf(a.sun_path, sizeof a.sun_path, "%s", sock);
        if (connect(fd, (struct sockaddr *)&a, sizeof a) != 0) {
            fprintf(stderr, "[gfe] 连不上宿主 %s: %s\n", sock, strerror(errno));
            close(fd);
            g_err = EGL_FALSE;
            return;
        }
        uint32_t len = (uint32_t)g_off;
        if (write(fd, &len, 4) != 4 || write(fd, g_buf, g_off) != (ssize_t)g_off) {
            fprintf(stderr, "[gfe] 发送命令流失败\n");
            close(fd);
            g_err = EGL_FALSE;
            return;
        }
        int32_t rep[3] = { -99, 0, 0 };
        if (read(fd, rep, sizeof rep) == (ssize_t)sizeof rep) {
            fprintf(stderr, "[gfe] swap %zu 字节 -> 宿主 rc=%d frames=%d draws=%d\n",
                    g_off, rep[0], rep[1], rep[2]);
            if (rep[0] != 0) g_err = EGL_FALSE;
        } else {
            fprintf(stderr, "[gfe] 没收到宿主应答\n");
            g_err = EGL_FALSE;
        }
        close(fd);
    }
    /* 下一帧重新开始（重新发 prologue） */
    g_off = 0;
    g_need_prologue = 1;
}

/* ---------------- EGL ---------------- */

EGLDisplay eglGetDisplay(void *display_id) { (void)display_id; return (EGLDisplay)(void *)1; }
EGLBoolean eglInitialize(EGLDisplay dpy, EGLint *major, EGLint *minor)
{
    (void)dpy;
    if (major) *major = 1;
    if (minor) *minor = 4;
    return EGL_TRUE;
}
EGLBoolean eglTerminate(EGLDisplay dpy) { (void)dpy; g_win = NULL; g_has_ctx = 0; return EGL_TRUE; }
EGLBoolean eglChooseConfig(EGLDisplay dpy, const EGLint *attrib_list, EGLConfig *configs,
                           EGLint config_size, EGLint *num_config)
{
    (void)dpy; (void)attrib_list;
    if (configs && config_size > 0) configs[0] = (EGLConfig)(void *)1;
    if (num_config) *num_config = 1;
    return EGL_TRUE;
}
EGLBoolean eglGetConfigAttrib(EGLDisplay dpy, EGLConfig cfg, EGLint attr, EGLint *value)
{
    (void)dpy; (void)cfg;
    if (!value) return EGL_FALSE;
    *value = (attr == EGL_NATIVE_VISUAL_ID) ? 1 : 8;
    return EGL_TRUE;
}
EGLint eglGetConfigs(EGLDisplay dpy, EGLConfig *configs, EGLint config_size, EGLint *num_config)
{
    (void)dpy;
    if (configs && config_size > 0) configs[0] = (EGLConfig)(void *)1;
    if (num_config) *num_config = 1;
    return EGL_TRUE;
}
EGLSurface eglCreateWindowSurface(EGLDisplay dpy, EGLConfig cfg, EGLNativeWindowType win,
                                  const EGLint *attrib_list)
{
    (void)dpy; (void)cfg; (void)attrib_list;
    if (!win) { g_err = EGL_FALSE; return NULL; }
    g_win = (struct gfe_window *)(void *)win;
    g_need_prologue = 1;
    return (EGLSurface)win;
}
EGLContext eglCreateContext(EGLDisplay dpy, EGLConfig cfg, EGLContext share,
                            const EGLint *attrib_list)
{
    (void)dpy; (void)cfg; (void)share;
    int ver = 2;
    if (attrib_list) {
        for (int i = 0; attrib_list[i] != EGL_NONE && attrib_list[i + 1] != EGL_NONE; i += 2)
            if (attrib_list[i] == EGL_CONTEXT_CLIENT_VERSION) ver = attrib_list[i + 1];
    }
    (void)ver;
    return (EGLContext)(void *)2;
}
EGLBoolean eglMakeCurrent(EGLDisplay dpy, EGLSurface draw, EGLSurface read, EGLContext ctx)
{
    (void)dpy; (void)draw; (void)read;
    g_has_ctx = ctx != NULL;
    if (g_has_ctx) ensure_stream();
    return EGL_TRUE;
}
EGLBoolean eglSwapBuffers(EGLDisplay dpy, EGLSurface surf)
{
    (void)dpy; (void)surf;
    if (!g_has_ctx || !g_win) { g_err = EGL_FALSE; return EGL_FALSE; }
    ensure_stream();
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_SWAP, NULL, 0);
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_FINISH, NULL, 0);
    int ok = g_err == EGL_TRUE || g_err == 0;
    (void)ok;
    flush_stream();
    return g_err == 0 ? EGL_TRUE : EGL_FALSE;
}
EGLBoolean eglDestroySurface(EGLDisplay dpy, EGLSurface surf) { (void)dpy; (void)surf; return EGL_TRUE; }
EGLBoolean eglDestroyContext(EGLDisplay dpy, EGLContext ctx) { (void)dpy; (void)ctx; return EGL_TRUE; }
EGLBoolean eglBindAPI(EGLenum api) { (void)api; return EGL_TRUE; }
EGLint eglGetError(void) { int e = g_err; g_err = 0; return EGL_SUCCESS; }
const char *eglQueryString(EGLDisplay dpy, EGLint name)
{
    (void)dpy; (void)name;
    return "gfxenc (ORT-UI ASG recorder)";
}

/* ---------------- GLES2 ---------------- */

GLuint glCreateShader(GLenum type)
{
    GLuint id = (GLuint)(++g_nshader);
    if (g_nshader >= GFE_MAX_SHADER) { g_err = 1; return 0; }
    g_shaders[id - 1].id = id;
    g_shaders[id - 1].type = type;
    g_shaders[id - 1].has_src = 0;
    g_shaders[id - 1].src[0] = 0;
    return id;
}

void glShaderSource(GLuint shader, GLsizei count, const GLchar *const *string, const GLint *length)
{
    if (shader == 0 || shader > (GLuint)g_nshader) return;
    struct gfe_shader *s = &g_shaders[shader - 1];
    size_t used = 0;
    s->src[0] = 0;
    for (GLsizei i = 0; i < count; i++) {
        if (!string || !string[i]) continue;
        size_t n = length && length[i] >= 0 ? (size_t)length[i] : strlen(string[i]);
        if (used + n + 1 >= sizeof s->src) n = sizeof s->src - used - 1;
        memcpy(s->src + used, string[i], n);
        used += n;
    }
    s->src[used] = 0;
    s->has_src = 1;
}

void glCompileShader(GLuint shader) { (void)shader; }

GLuint glCreateProgram(void)
{
    if (g_nprog >= 8) { g_err = 1; return 0; }
    struct gfe_prog *p = &g_progs[g_nprog];
    memset(p, 0, sizeof *p);
    p->id = (GLuint)(100 + g_nprog);
    g_nprog++;
    return p->id;
}

void glAttachShader(GLuint program, GLuint shader)
{
    for (int i = 0; i < g_nprog; i++) {
        if (g_progs[i].id != program) continue;
        if (shader >= 1 && shader <= (GLuint)g_nshader) {
            if (g_shaders[shader - 1].type == 0x8B31 /* VERTEX_SHADER */)
                g_progs[i].vs = shader;
            else
                g_progs[i].fs = shader;
        }
    }
}

/* 把当前 program 的两段源码录成 OP_SET_SHADERS */
void glLinkProgram(GLuint program)
{
    struct gfe_prog *p = NULL;
    for (int i = 0; i < g_nprog; i++) if (g_progs[i].id == program) p = &g_progs[i];
    if (!p || !p->vs || !p->fs) { g_err = 1; return; }
    ensure_stream();
    const char *vs = g_shaders[p->vs - 1].src;
    const char *fs = g_shaders[p->fs - 1].src;
    int32_t vl = (int32_t)strlen(vs), fl = (int32_t)strlen(fs);
    size_t plen = 4 + (size_t)vl + 4 + (size_t)fl;
    uint8_t *pay = malloc(plen);
    if (!pay) return;
    memcpy(pay, &vl, 4);
    memcpy(pay + 4, vs, vl);
    memcpy(pay + 4 + vl, &fl, 4);
    memcpy(pay + 8 + vl, fs, fl);
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_SET_SHADERS, pay, (uint32_t)plen);
    free(pay);
}

void glUseProgram(GLuint program) { (void)program; }

void glGenTextures(GLsizei n, GLuint *textures)
{
    for (GLsizei i = 0; i < n; i++) {
        static GLuint seq = 0;
        textures[i] = ++seq;
    }
}

void glBindTexture(GLenum target, GLuint texture)
{
    (void)target;
    g_bound_tex = texture;
}

void glTexImage2D(GLenum target, GLint level, GLint internalformat, GLsizei width,
                  GLsizei height, GLint border, GLenum format, GLenum type, const void *pixels)
{
    (void)target; (void)level; (void)internalformat; (void)border; (void)type;
    if (!pixels || width <= 0 || height <= 0) return;
    ensure_stream();
    int comps = (format == 0x1907 /* GL_RGB */) ? 3 : 4;
    size_t px = (size_t)width * height * 4;
    uint8_t *pay = malloc(12 + px);
    if (!pay) return;
    int32_t id = (int32_t)g_bound_tex, w = width, h = height;
    memcpy(pay, &id, 4);
    memcpy(pay + 4, &w, 4);
    memcpy(pay + 8, &h, 4);
    const uint8_t *sp = (const uint8_t *)pixels;
    for (size_t i = 0; i < (size_t)width * height; i++) {
        if (comps == 4) {
            memcpy(pay + 12 + i * 4, sp + i * 4, 4);
        } else {
            pay[12 + i * 4 + 0] = sp[i * 3 + 0];
            pay[12 + i * 4 + 1] = sp[i * 3 + 1];
            pay[12 + i * 4 + 2] = sp[i * 3 + 2];
            pay[12 + i * 4 + 3] = 255;
        }
    }
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_UPLOAD_TEXTURE, pay, (uint32_t)(12 + px));
    free(pay);
}

static uint32_t color_from_floats(GLfloat r, GLfloat g, GLfloat b, GLfloat a)
{
    uint32_t R = (uint32_t)(r * 255.0f + 0.5f) & 0xFF;
    uint32_t G = (uint32_t)(g * 255.0f + 0.5f) & 0xFF;
    uint32_t B = (uint32_t)(b * 255.0f + 0.5f) & 0xFF;
    uint32_t A = (uint32_t)(a * 255.0f + 0.5f) & 0xFF;
    return (A << 24) | (R << 16) | (G << 8) | B;
}

void glClearColor(GLfloat r, GLfloat g, GLfloat b, GLfloat a)
{
    if (!g_has_ctx) return;
    ensure_stream();
    uint32_t c = color_from_floats(r, g, b, a);
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_CLEAR, &c, 4);
}

void glClear(GLbitfield mask) { (void)mask; /* 颜色已由 glClearColor 录成 OP_CLEAR */ }

void glColor4f(GLfloat r, GLfloat g, GLfloat b, GLfloat a)
{
    g_color = color_from_floats(r, g, b, a);
}

void glViewport(GLint x, GLint y, GLsizei w, GLsizei h) { (void)x; (void)y; (void)w; (void)h; }

void glDrawArrays(GLenum mode, GLint first, GLsizei count)
{
    (void)mode; (void)first;
    if (!g_has_ctx || !g_win || count < 3) return;
    ensure_stream();
    struct { float x0, y0, x1, y1; uint32_t color, tex; } dq;
    dq.x0 = 0; dq.y0 = 0;
    dq.x1 = (float)g_win->width; dq.y1 = (float)g_win->height;
    dq.color = g_color;
    dq.tex = g_bound_tex;
    g_off = asg_put_dummy(g_buf, GFE_BUF_CAP, g_off, OP_DRAW_QUAD, &dq, sizeof dq);
}

void glFinish(void) {}
GLenum glGetError(void) { return 0; }