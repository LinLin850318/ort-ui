/*
 * 软件 GLES2（子集）——ORT-UI 容器路线自研图形后端
 *
 * 覆盖范围：合成器/简单界面常用的 ES2 路径 ——
 *   着色器（VS 里 mat4 变换 + varying 纹理坐标；FS 里 texture2D 与 uniform 颜色相乘）、
 *   纹理、FBO、viewport/scissor、alpha 混合、三角形/条带/扇形绘制、ReadPixels。
 * 未覆盖：深度、模板、mipmap、MRT、复杂 GLSL（分支/循环/自定义函数）。
 */
#include "softgl.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

SgState sgl;

/* ---------------- 常量 ---------------- */
#define GL_NO_ERROR 0
#define GL_INVALID_ENUM 0x0500
#define GL_INVALID_VALUE 0x0501
#define GL_INVALID_OPERATION 0x0502

#define GL_TRIANGLES 0x0004
#define GL_TRIANGLE_STRIP 0x0005
#define GL_TRIANGLE_FAN 0x0006

#define GL_TEXTURE_2D 0x0DE1
#define GL_TEXTURE0 0x84C0
#define GL_RGBA 0x1908
#define GL_RGB 0x1907
#define GL_ALPHA 0x1906
#define GL_LUMINANCE 0x1909
#define GL_UNSIGNED_BYTE 0x1401
#define GL_UNSIGNED_SHORT 0x1403
#define GL_FLOAT 0x1406
#define GL_SHORT 0x1402

#define GL_FRAGMENT_SHADER 0x8B30
#define GL_VERTEX_SHADER 0x8B31
#define GL_COMPILE_STATUS 0x8B81
#define GL_LINK_STATUS 0x8B82
#define GL_INFO_LOG_LENGTH 0x8B84
#define GL_ARRAY_BUFFER 0x8892

#define GL_TEXTURE_MIN_FILTER 0x2801
#define GL_TEXTURE_MAG_FILTER 0x2800
#define GL_TEXTURE_WRAP_S 0x2802
#define GL_TEXTURE_WRAP_T 0x2803
#define GL_LINEAR 0x2601
#define GL_NEAREST 0x2600
#define GL_CLAMP_TO_EDGE 0x812F

#define GL_BLEND 0x0BE2
#define GL_SCISSOR_TEST 0x0C11
#define GL_DEPTH_TEST 0x0B71
#define GL_SRC_ALPHA 0x0302
#define GL_ONE_MINUS_SRC_ALPHA 0x0303
#define GL_ONE 1
#define GL_ZERO 0

#define GL_FRAMEBUFFER 0x8D40
#define GL_RENDERBUFFER 0x8D41
#define GL_COLOR_ATTACHMENT0 0x8CE0
#define GL_FRAMEBUFFER_COMPLETE 0x8CD5
#define GL_VIEWPORT 0x0BA2
#define GL_MAX_TEXTURE_SIZE 0x0D33
#define GL_VENDOR 0x1F00
#define GL_RENDERER 0x1F01
#define GL_VERSION 0x1F02

/* ---------------- 表面绑定 ---------------- */
void sg_bind_surface(AgSurface *s)
{
    sgl.target = s;
    if (s) {
        sgl.vp_x = 0; sgl.vp_y = 0;
        sgl.vp_w = s->w; sgl.vp_h = s->h;
    }
}

void sg_frame_done(void)
{
    if (sgl.target) ag_present(sgl.target);
}

static uint32_t *cur_pixels(int *w, int *h)
{
    if (sgl.cur_fbo > 0) {
        SgFbo *f = &sgl.fbo[sgl.cur_fbo];
        if (f->used && f->pix) { *w = f->w; *h = f->h; return f->pix; }
    }
    if (!sgl.target) return NULL;
    *w = sgl.target->w; *h = sgl.target->h;
    return sgl.target->px;
}

/* ---------------- 纹理 ---------------- */
static void tex_alloc(SgTex *t, int w, int h)
{
    if (t->pix) free(t->pix);
    t->w = w; t->h = h;
    t->pix = (uint32_t *)calloc((size_t)w * h, 4);
    t->used = 1;
}

void glGenTextures(GLsizei n, GLuint *ids)
{
    for (GLsizei i = 0; i < n; i++) {
        int slot = -1;
        for (int k = 1; k < SG_MAX_TEX; k++) if (!sgl.tex[k].used) { slot = k; break; }
        if (slot < 0) { ids[i] = 0; continue; }
        sgl.tex[slot].used = 1;
        sgl.tex[slot].w = sgl.tex[slot].h = 0;
        sgl.tex[slot].pix = NULL;
        sgl.tex[slot].linear = 0;
        ids[i] = (GLuint)slot;
    }
}

void glBindTexture(GLenum target, GLuint id)
{
    (void)target;
    if (id >= SG_MAX_TEX) { sgl.err = GL_INVALID_VALUE; return; }
    sgl.bound_tex = (int)id;
}

void glActiveTexture(GLenum unit)
{
    sgl.active_unit = (int)(unit - GL_TEXTURE0);
}

void glTexParameteri(GLenum target, GLenum pname, GLint v)
{
    (void)target;
    SgTex *t = &sgl.tex[sgl.bound_tex];
    if (pname == GL_TEXTURE_MIN_FILTER || pname == GL_TEXTURE_MAG_FILTER)
        t->linear = (v == GL_LINEAR);
}

void glTexParameterf(GLenum target, GLenum pname, GLfloat v) { glTexParameteri(target, pname, (GLint)v); }
void glTexParameterfv(GLenum target, GLenum pname, const GLfloat *v) { glTexParameteri(target, pname, (GLint)v[0]); }
void glGenerateMipmap(GLenum t) { (void)t; }

void glTexImage2D(GLenum target, GLint level, GLint internal, GLsizei w, GLsizei h,
                  GLint border, GLenum fmt, GLenum type, const void *data)
{
    (void)target; (void)level; (void)internal; (void)border;
    SgTex *t = &sgl.tex[sgl.bound_tex];
    if (!t->used) { sgl.err = GL_INVALID_OPERATION; return; }
    if (w != t->w || h != t->h || !t->pix) tex_alloc(t, w, h);
    t->fmt = fmt;
    if (!data) return;
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            uint32_t c = 0;
            if (type == GL_UNSIGNED_BYTE) {
                const uint8_t *p = (const uint8_t *)data;
                if (fmt == GL_RGBA) {
                    const uint8_t *q = p + ((size_t)y * w + x) * 4;
                    c = (uint32_t)q[0] | ((uint32_t)q[1] << 8) | ((uint32_t)q[2] << 16) | ((uint32_t)q[3] << 24);
                } else if (fmt == GL_RGB) {
                    const uint8_t *q = p + ((size_t)y * w + x) * 3;
                    c = (uint32_t)q[0] | ((uint32_t)q[1] << 8) | ((uint32_t)q[2] << 16) | 0xFF000000u;
                } else if (fmt == GL_ALPHA) {
                    uint8_t a = p[(size_t)y * w + x];
                    c = 0x00FFFFFFu | ((uint32_t)a << 24);
                } else {
                    uint8_t l = p[(size_t)y * w + x];
                    c = (uint32_t)l | ((uint32_t)l << 8) | ((uint32_t)l << 16) | 0xFF000000u;
                }
            } else if (type == GL_UNSIGNED_SHORT && fmt == GL_RGBA) {
                const uint16_t *q = (const uint16_t *)data + ((size_t)y * w + x) * 4;
                c = (uint32_t)(q[0] >> 8) | ((uint32_t)(q[1] >> 8) << 8) |
                    ((uint32_t)(q[2] >> 8) << 16) | ((uint32_t)(q[3] >> 8) << 24);
            }
            t->pix[(size_t)y * w + x] = c;
        }
    }
}

void glTexSubImage2D(GLenum target, GLint level, GLint xo, GLint yo, GLsizei w, GLsizei h,
                     GLenum fmt, GLenum type, const void *data)
{
    (void)target; (void)level; (void)fmt; (void)type;
    SgTex *t = &sgl.tex[sgl.bound_tex];
    if (!t->pix || !data) return;
    for (int y = 0; y < h; y++) {
        int ty = yo + y;
        if (ty < 0 || ty >= t->h) continue;
        for (int x = 0; x < w; x++) {
            int tx = xo + x;
            if (tx < 0 || tx >= t->w) continue;
            const uint8_t *q = (const uint8_t *)data + ((size_t)y * w + x) * 4;
            t->pix[(size_t)ty * t->w + tx] =
                (uint32_t)q[0] | ((uint32_t)q[1] << 8) | ((uint32_t)q[2] << 16) | ((uint32_t)q[3] << 24);
        }
    }
}

void glDeleteTextures(GLsizei n, const GLuint *ids)
{
    for (GLsizei i = 0; i < n; i++) {
        if (ids[i] < SG_MAX_TEX) {
            free(sgl.tex[ids[i]].pix);
            memset(&sgl.tex[ids[i]], 0, sizeof(SgTex));
        }
    }
}

/* ---------------- FBO / RBO ---------------- */
void glGenFramebuffers(GLsizei n, GLuint *ids)
{
    for (GLsizei i = 0; i < n; i++) {
        int slot = -1;
        for (int k = 1; k < SG_MAX_FBO; k++) if (!sgl.fbo[k].used) { slot = k; break; }
        if (slot < 0) { ids[i] = 0; continue; }
        sgl.fbo[slot].used = 1;
        ids[i] = (GLuint)slot;
    }
}

void glBindFramebuffer(GLenum target, GLuint id)
{
    (void)target;
    sgl.cur_fbo = (id < SG_MAX_FBO) ? (int)id : 0;
}

void glFramebufferTexture2D(GLenum target, GLenum attachment, GLenum textarget, GLuint tex, GLint level)
{
    (void)target; (void)attachment; (void)textarget; (void)level;
    if (sgl.cur_fbo <= 0) return;
    SgFbo *f = &sgl.fbo[sgl.cur_fbo];
    f->attached_tex = (int)tex;
    if (tex < SG_MAX_TEX && sgl.tex[tex].pix) {
        f->w = sgl.tex[tex].w; f->h = sgl.tex[tex].h;
        free(f->pix);
        f->pix = (uint32_t *)calloc((size_t)f->w * f->h, 4);
    }
}

GLenum glCheckFramebufferStatus(GLenum target) { (void)target; return GL_FRAMEBUFFER_COMPLETE; }
void glGenRenderbuffers(GLsizei n, GLuint *ids) { for (GLsizei i = 0; i < n; i++) ids[i] = 0; }
void glBindRenderbuffer(GLenum t, GLuint id) { (void)t; (void)id; }
void glRenderbufferStorage(GLenum t, GLenum f, GLsizei w, GLsizei h) { (void)t; (void)f; (void)w; (void)h; }
void glFramebufferRenderbuffer(GLenum t, GLenum a, GLenum rt, GLuint rb) { (void)t; (void)a; (void)rt; (void)rb; }
void glDeleteFramebuffers(GLsizei n, const GLuint *ids) { for (GLsizei i = 0; i < n; i++) if (ids[i] < SG_MAX_FBO) memset(&sgl.fbo[ids[i]], 0, sizeof(SgFbo)); }
void glDeleteRenderbuffers(GLsizei n, const GLuint *ids) { (void)n; (void)ids; }

/* ---------------- 着色器 / 程序 ---------------- */
typedef struct { int used; int type; char src[4096]; } SgShader;

static SgShader g_shaders[32];

GLuint glCreateShader(GLenum type)
{
    for (int i = 1; i < 32; i++) {
        if (!g_shaders[i].used) {
            g_shaders[i].used = 1;
            g_shaders[i].type = (int)type;
            g_shaders[i].src[0] = 0;
            return (GLuint)i;
        }
    }
    return 0;
}

void glShaderSource(GLuint sh, GLsizei count, const GLchar *const *str, const GLint *len)
{
    if (sh >= 32 || !g_shaders[sh].used) { sgl.err = GL_INVALID_VALUE; return; }
    char *dst = g_shaders[sh].src;
    size_t used = 0;
    for (GLsizei i = 0; i < count; i++) {
        if (!str || !str[i]) continue;
        size_t n = len && len[i] > 0 ? (size_t)len[i] : strlen(str[i]);
        if (used + n >= sizeof(g_shaders[sh].src) - 1) n = sizeof(g_shaders[sh].src) - 1 - used;
        memcpy(dst + used, str[i], n);
        used += n;
    }
    dst[used] = 0;
}

void glCompileShader(GLuint sh) { (void)sh; }
void glGetShaderiv(GLuint sh, GLenum pname, GLint *p)
{
    (void)sh;
    if (!p) return;
    if (pname == GL_COMPILE_STATUS) *p = 1;
    else if (pname == GL_INFO_LOG_LENGTH) *p = 0;
    else *p = 0;
}
void glGetShaderInfoLog(GLuint sh, GLsizei max, GLsizei *len, GLchar *log)
{
    (void)sh;
    if (len) *len = 0;
    if (log && max > 0) log[0] = 0;
}

GLuint glCreateProgram(void)
{
    for (int i = 1; i < SG_MAX_PROG; i++) {
        if (!sgl.prog[i].used) {
            memset(&sgl.prog[i], 0, sizeof(SgProgram));
            sgl.prog[i].used = 1;
            sgl.prog[i].mat_unif = -1;
            sgl.prog[i].color_unif = -1;
            return (GLuint)i;
        }
    }
    return 0;
}

void glAttachShader(GLuint p, GLuint sh)
{
    if (p >= SG_MAX_PROG || !sgl.prog[p].used || sh >= 32) return;
    SgProgram *pg = &sgl.prog[p];
    if (g_shaders[sh].type == GL_VERTEX_SHADER) {
        strncpy(pg->vs, g_shaders[sh].src, sizeof(pg->vs) - 1);
    } else {
        strncpy(pg->fs, g_shaders[sh].src, sizeof(pg->fs) - 1);
    }
}

static int find_unif(SgProgram *pg, const char *name)
{
    for (int i = 0; i < pg->nuni; i++) if (!strcmp(pg->u[i].name, name)) return i;
    return -1;
}

static void parse_uniforms(SgProgram *pg, const char *src)
{
    const char *p = src;
    while ((p = strstr(p, "uniform")) != NULL) {
        char type[32] = {0}, name[64] = {0};
        /* 跳过精度修饰：uniform lowp vec4 u_color */
        const char *q = p + 7;
        char t1[32] = {0};
        while (sscanf(q, " %31s%n", t1, &(int){0}) == 1 &&
               (!strcmp(t1, "lowp") || !strcmp(t1, "mediump") || !strcmp(t1, "highp"))) {
            q += strlen(t1) + 1;
            t1[0] = 0;
        }
        if (sscanf(q, " %31s %63s", type, name) == 2) {
            size_t nl = strlen(name);
            while (nl && (name[nl - 1] == ';' || name[nl - 1] == '[')) name[--nl] = 0;
            if (nl && find_unif(pg, name) < 0 && pg->nuni < SG_MAX_UNIF) {
                SgUnif *u = &pg->u[pg->nuni++];
                snprintf(u->name, sizeof(u->name), "%s", name);
                /* sampler 不能当 vec4 用，否则颜色因子会被误认成采样器 */
                u->kind = !strcmp(type, "mat4") ? 1 : !strcmp(type, "vec4") ? 2 :
                          !strcmp(type, "float") ? 3 : !strcmp(type, "int") ? 4 :
                          strstr(type, "sampler") ? 5 : 2;
            }
        }
        p += 7;
    }
}

void glLinkProgram(GLuint p)
{
    if (p >= SG_MAX_PROG || !sgl.prog[p].used) return;
    SgProgram *pg = &sgl.prog[p];
    pg->nuni = 0;
    parse_uniforms(pg, pg->vs);
    parse_uniforms(pg, pg->fs);
    pg->has_tex = strstr(pg->fs, "texture2D") || strstr(pg->fs, "texture(") ? 1 : 0;

    /* 变换矩阵：VS 里 gl_Position 用到的第一个 mat4 */
    pg->mat_unif = -1;
    for (int i = 0; i < pg->nuni; i++) {
        if (pg->u[i].kind == 1) { pg->mat_unif = i; break; }
    }
    /* 颜色：FS 里与采样结果相乘的 vec4（取第一个 vec4） */
    pg->color_unif = -1;
    for (int i = 0; i < pg->nuni; i++) {
        if (pg->u[i].kind == 2) { pg->color_unif = i; break; }
    }
    for (int i = 0; i < pg->nuni; i++) {
        if (pg->u[i].m[0] == 0 && pg->u[i].kind == 1) {
            for (int k = 0; k < 16; k++) pg->u[i].m[k] = (k % 5 == 0) ? 1.0f : 0.0f;
        }
        pg->u[i].v[3] = 1.0f;
    }
    pg->linked = 1;
}

void glUseProgram(GLuint p) { sgl.cur_prog = (p < SG_MAX_PROG) ? (int)p : 0; }
void glGetProgramiv(GLuint p, GLenum pname, GLint *out)
{
    (void)p;
    if (!out) return;
    if (pname == GL_LINK_STATUS) *out = 1;
    else if (pname == GL_INFO_LOG_LENGTH) *out = 0;
    else *out = 0;
}
void glGetProgramInfoLog(GLuint p, GLsizei max, GLsizei *len, GLchar *log)
{
    (void)p;
    if (len) *len = 0;
    if (log && max > 0) log[0] = 0;
}
void glValidateProgram(GLuint p) { (void)p; }
void glDeleteProgram(GLuint p) { if (p < SG_MAX_PROG) memset(&sgl.prog[p], 0, sizeof(SgProgram)); }
void glDeleteShader(GLuint s) { if (s < 32) memset(&g_shaders[s], 0, sizeof(SgShader)); }
void glReleaseShaderCompiler(void) {}
void glShaderBinary(GLsizei n, const GLuint *s, GLenum f, const void *b, GLsizei l) { (void)n; (void)s; (void)f; (void)b; (void)l; }

GLint glGetUniformLocation(GLuint p, const GLchar *name)
{
    if (p >= SG_MAX_PROG || !sgl.prog[p].used || !name) return -1;
    return find_unif(&sgl.prog[p], name);
}

GLint glGetAttribLocation(GLuint p, const GLchar *name)
{
    (void)p;
    if (!name) return -1;
    if (!strcmp(name, "a_position")) return 0;
    if (!strcmp(name, "a_texcoord")) return 1;
    if (!strcmp(name, "position")) return 0;
    if (!strcmp(name, "texcoord") || !strcmp(name, "texCoords")) return 1;
    return -1;
}

GLint glGetAttribLocation_std(GLuint p, const GLchar *name) { return glGetAttribLocation(p, name); }
void glBindAttribLocation(GLuint p, GLuint index, const GLchar *name) { (void)p; (void)index; (void)name; }

static void set_unif(int loc, int kind, const void *v)
{
    if (sgl.cur_prog <= 0 || loc < 0 || loc >= SG_MAX_UNIF) return;
    SgProgram *pg = &sgl.prog[sgl.cur_prog];
    if (loc >= pg->nuni) return;
    pg->u[loc].kind = kind;
    if (kind == 1) memcpy(pg->u[loc].m, v, 16 * sizeof(float));
    else if (kind == 2) memcpy(pg->u[loc].v, v, 4 * sizeof(float));
    else if (kind == 3) pg->u[loc].v[0] = *(const float *)v;
    else pg->u[loc].v[0] = (float)*(const int *)v;
}

void glUniform1f(GLint loc, GLfloat x) { set_unif(loc, 3, &x); }
void glUniform1i(GLint loc, GLint x) { set_unif(loc, 4, &x); }
void glUniform4f(GLint loc, GLfloat a, GLfloat b, GLfloat c, GLfloat d)
{ float v[4] = {a, b, c, d}; set_unif(loc, 2, v); }
void glUniform4fv(GLint loc, GLsizei n, const GLfloat *v) { (void)n; set_unif(loc, 2, v); }
void glUniform2f(GLint loc, GLfloat a, GLfloat b) { float v[4] = {a, b, 0, 0}; set_unif(loc, 2, v); }
void glUniform3f(GLint loc, GLfloat a, GLfloat b, GLfloat c) { float v[4] = {a, b, c, 0}; set_unif(loc, 2, v); }
void glUniformMatrix4fv(GLint loc, GLsizei n, GLboolean tr, const GLfloat *m)
{
    (void)n;
    if (tr) return;
    set_unif(loc, 1, m);
}

/* ---------------- 顶点数组 ---------------- */
void glEnableVertexAttribArray(GLuint i) { if (i < 16) sgl.attr[i].enabled = 1; }
void glDisableVertexAttribArray(GLuint i) { if (i < 16) sgl.attr[i].enabled = 0; }
void glVertexAttribPointer(GLuint i, GLint size, GLenum type, GLboolean norm, GLsizei stride, const void *ptr)
{
    if (i >= 16) return;
    sgl.attr[i].enabled = 1;
    sgl.attr[i].size = size;
    sgl.attr[i].type = (int)type;
    sgl.attr[i].normalized = norm;
    sgl.attr[i].stride = stride ? stride : (size * (type == GL_FLOAT ? 4 : type == GL_SHORT ? 2 : type == GL_UNSIGNED_SHORT ? 2 : 1));
    sgl.attr[i].ptr = ptr;
}
void glVertexAttrib4f(GLuint i, GLfloat a, GLfloat b, GLfloat c, GLfloat d) { (void)i; (void)a; (void)b; (void)c; (void)d; }
void glVertexAttrib2f(GLuint i, GLfloat a, GLfloat b) { glVertexAttrib4f(i, a, b, 0, 1); }
void glVertexAttrib3f(GLuint i, GLfloat a, GLfloat b, GLfloat c) { glVertexAttrib4f(i, a, b, c, 1); }
void glVertexAttrib4fv(GLuint i, const GLfloat *v) { glVertexAttrib4f(i, v[0], v[1], v[2], v[3]); }

/* 缓冲对象：极简，只保存数据块 */
typedef struct { int used; size_t size; void *data; } SgBuf;
static SgBuf g_bufs[32];
static int g_cur_buf;

void glGenBuffers(GLsizei n, GLuint *ids)
{
    for (GLsizei i = 0; i < n; i++) {
        int slot = -1;
        for (int k = 1; k < 32; k++) if (!g_bufs[k].used) { slot = k; break; }
        if (slot < 0) { ids[i] = 0; continue; }
        g_bufs[slot].used = 1; g_bufs[slot].data = NULL; g_bufs[slot].size = 0;
        ids[i] = (GLuint)slot;
    }
}
void glBindBuffer(GLenum t, GLuint id) { (void)t; g_cur_buf = (id < 32) ? (int)id : 0; }
void glBufferData(GLenum t, GLsizeiptr size, const void *data, GLenum usage)
{
    (void)t; (void)usage;
    if (g_cur_buf <= 0) return;
    SgBuf *b = &g_bufs[g_cur_buf];
    free(b->data);
    b->data = malloc((size_t)size);
    b->size = (size_t)size;
    if (data) memcpy(b->data, data, (size_t)size);
    else memset(b->data, 0, (size_t)size);
}
void glDeleteBuffers(GLsizei n, const GLuint *ids)
{
    for (GLsizei i = 0; i < n; i++) if (ids[i] < 32) { free(g_bufs[ids[i]].data); memset(&g_bufs[ids[i]], 0, sizeof(SgBuf)); }
}

/* ---------------- 状态 ---------------- */
void glViewport(GLint x, GLint y, GLsizei w, GLsizei h)
{
    /* w/h 为 0 视作「整屏」，不少合成器第一帧就这么传 */
    int sw = 0, sh = 0;
    cur_pixels(&sw, &sh);
    sgl.vp_x = x; sgl.vp_y = y;
    sgl.vp_w = w > 0 ? w : sw;
    sgl.vp_h = h > 0 ? h : sh;
}
void glScissor(GLint x, GLint y, GLsizei w, GLsizei h) { sgl.sc_x = x; sgl.sc_y = y; sgl.sc_w = w; sgl.sc_h = h; }
void glEnable(GLenum c)
{
    if (c == GL_BLEND) sgl.blend_on = 1;
    else if (c == GL_SCISSOR_TEST) sgl.scissor_on = 1;
    else if (c == GL_DEPTH_TEST) sgl.depth_test = 1;
}
void glDisable(GLenum c)
{
    if (c == GL_BLEND) sgl.blend_on = 0;
    else if (c == GL_SCISSOR_TEST) sgl.scissor_on = 0;
    else if (c == GL_DEPTH_TEST) sgl.depth_test = 0;
}
GLboolean glIsEnabled(GLenum c)
{
    if (c == GL_BLEND) return (GLboolean)sgl.blend_on;
    if (c == GL_SCISSOR_TEST) return (GLboolean)sgl.scissor_on;
    if (c == GL_DEPTH_TEST) return (GLboolean)sgl.depth_test;
    return 0;
}
void glBlendFunc(GLenum s, GLenum d) { sgl.blend_src = s; sgl.blend_dst = d; }
void glBlendFuncSeparate(GLenum s, GLenum d, GLenum s2, GLenum d2) { (void)s2; (void)d2; glBlendFunc(s, d); }
void glBlendColor(GLfloat r, GLfloat g, GLfloat b, GLfloat a) { (void)r; (void)g; (void)b; (void)a; }
void glClearColor(GLfloat r, GLfloat g, GLfloat b, GLfloat a)
{
    uint32_t R = (uint32_t)(r * 255.0f + 0.5f), G = (uint32_t)(g * 255.0f + 0.5f),
             B = (uint32_t)(b * 255.0f + 0.5f), A = (uint32_t)(a * 255.0f + 0.5f);
    sgl.clear_color = R | (G << 8) | (B << 16) | (A << 24);
}
void glClearDepthf(GLfloat d) { (void)d; }
void glDepthRangef(GLfloat a, GLfloat b) { (void)a; (void)b; }
void glDepthFunc(GLenum f) { (void)f; }
void glDepthMask(GLboolean m) { (void)m; }
void glColorMask(GLboolean r, GLboolean g, GLboolean b, GLboolean a) { (void)r; (void)g; (void)b; (void)a; }
void glStencilFunc(GLenum f, GLint r, GLuint m) { (void)f; (void)r; (void)m; }
void glStencilMask(GLuint m) { (void)m; }
void glStencilOp(GLenum a, GLenum b, GLenum c) { (void)a; (void)b; (void)c; }
void glCullFace(GLenum m) { (void)m; }
void glFrontFace(GLenum m) { (void)m; }
void glLineWidth(GLfloat w) { (void)w; }
void glPolygonOffset(GLfloat a, GLfloat b) { (void)a; (void)b; }
void glSampleCoverage(GLfloat v, GLboolean i) { (void)v; (void)i; }
void glPixelStorei(GLenum p, GLint v) { (void)p; (void)v; }
void glFinish(void) {}
void glFlush(void) {}
GLenum glGetError(void) { GLenum e = sgl.err; sgl.err = GL_NO_ERROR; return e; }

void glClear(GLuint mask)
{
    int w = 0, h = 0;
    uint32_t *px = cur_pixels(&w, &h);
    if (!px) return;
    if (mask & 0x4000) {  /* GL_COLOR_BUFFER_BIT */
        int x0 = sgl.scissor_on ? sgl.sc_x : 0;
        int y0 = sgl.scissor_on ? sgl.sc_y : 0;
        int x1 = sgl.scissor_on ? sgl.sc_x + sgl.sc_w : w;
        int y1 = sgl.scissor_on ? sgl.sc_y + sgl.sc_h : h;
        if (x0 < 0) x0 = 0;
        if (y0 < 0) y0 = 0;
        if (x1 > w) x1 = w;
        if (y1 > h) y1 = h;
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++)
                px[(size_t)y * w + x] = sgl.clear_color;
    }
}

void glGetIntegerv(GLenum p, GLint *v)
{
    if (!v) return;
    int w = 0, h = 0;
    cur_pixels(&w, &h);
    switch (p) {
    case GL_VIEWPORT: v[0] = sgl.vp_x; v[1] = sgl.vp_y; v[2] = sgl.vp_w; v[3] = sgl.vp_h; break;
    case GL_MAX_TEXTURE_SIZE: v[0] = 4096; break;
    default: v[0] = 0; break;
    }
}
void glGetFloatv(GLenum p, GLfloat *v) { GLint t = 0; glGetIntegerv(p, &t); if (v) v[0] = (GLfloat)t; }
const GLubyte *glGetString(GLenum name)
{
    switch (name) {
    case GL_VENDOR: return (const GLubyte *)"ORT-UI";
    case GL_RENDERER: return (const GLubyte *)"andgfx software raster";
    case GL_VERSION: return (const GLubyte *)"OpenGL ES 2.0 ORT-UI-softgl";
    }
    return (const GLubyte *)"";
}

/* ---------------- 光栅化 ---------------- */
typedef struct { float x, y, z, w, u, v; } Vtx;

static inline uint32_t blend(uint32_t dst, uint32_t src, int on, GLenum sf, GLenum df)
{
    if (!on) return src;
    float sa = ((src >> 24) & 0xFF) / 255.0f;
    float da = ((dst >> 24) & 0xFF) / 255.0f;
    float fs = 1.0f, fd = 0.0f;
    if (sf == GL_SRC_ALPHA) fs = sa; else if (sf == GL_ONE) fs = 1.0f; else if (sf == GL_ZERO) fs = 0.0f;
    if (df == GL_ONE_MINUS_SRC_ALPHA) fd = 1.0f - sa; else if (df == GL_ONE) fd = 1.0f;
    else if (df == GL_ZERO) fd = 0.0f; else if (df == GL_SRC_ALPHA) fd = sa;
    float out_a = fs * sa + fd * da;
    if (out_a > 1.0f) out_a = 1.0f;
    uint32_t r = (uint32_t)fminf(255.0f, ((src & 0xFF) * fs + (dst & 0xFF) * fd));
    uint32_t g = (uint32_t)fminf(255.0f, (((src >> 8) & 0xFF) * fs + ((dst >> 8) & 0xFF) * fd));
    uint32_t b = (uint32_t)fminf(255.0f, (((src >> 16) & 0xFF) * fs + ((dst >> 16) & 0xFF) * fd));
    uint32_t a = (uint32_t)(out_a * 255.0f);
    return r | (g << 8) | (b << 16) | (a << 24);
}

static uint32_t sample_tex(const SgTex *t, float u, float v, const float *mul)
{
    uint32_t c = 0xFFFFFFFFu;
    if (t && t->pix && t->w > 0 && t->h > 0) {
        u = u - floorf(u);
        v = v - floorf(v);
        float fx = u * (t->w - 1), fy = v * (t->h - 1);
        int x = (int)(fx + 0.5f), y = (int)(fy + 0.5f);
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        if (x >= t->w) x = t->w - 1;
        if (y >= t->h) y = t->h - 1;
        c = t->pix[(size_t)y * t->w + x];
    }
    if (mul) {
        float r = (c & 0xFF) * mul[0], g = ((c >> 8) & 0xFF) * mul[1],
              b = ((c >> 16) & 0xFF) * mul[2], a = ((c >> 24) & 0xFF) * mul[3];
        if (r > 255) r = 255; if (g > 255) g = 255; if (b > 255) b = 255; if (a > 255) a = 255;
        c = (uint32_t)r | ((uint32_t)g << 8) | ((uint32_t)b << 16) | ((uint32_t)a << 24);
    }
    return c;
}

static void raster_tri(const Vtx *a, const Vtx *b, const Vtx *c, const SgTex *tex, const float *mul)
{
    int w = 0, h = 0;
    uint32_t *px = cur_pixels(&w, &h);
    if (!px) return;

    float x0 = a->x, y0 = a->y, x1 = b->x, y1 = b->y, x2 = c->x, y2 = c->y;
    float area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0);
    if (fabsf(area) < 1e-6f) return;

    int minx = (int)floorf(fminf(x0, fminf(x1, x2)));
    int maxx = (int)ceilf(fmaxf(x0, fmaxf(x1, x2)));
    int miny = (int)floorf(fminf(y0, fminf(y1, y2)));
    int maxy = (int)ceilf(fmaxf(y0, fmaxf(y1, y2)));
    if (minx < 0) minx = 0;
    if (miny < 0) miny = 0;
    if (maxx > w - 1) maxx = w - 1;
    if (maxy > h - 1) maxy = h - 1;
    if (sgl.scissor_on) {
        if (minx < sgl.sc_x) minx = sgl.sc_x;
        if (miny < sgl.sc_y) miny = sgl.sc_y;
        if (maxx > sgl.sc_x + sgl.sc_w - 1) maxx = sgl.sc_x + sgl.sc_w - 1;
        if (maxy > sgl.sc_y + sgl.sc_h - 1) maxy = sgl.sc_y + sgl.sc_h - 1;
    }
    if (maxx < minx || maxy < miny) return;

    float inv = 1.0f / area;
    for (int y = miny; y <= maxy; y++) {
        for (int x = minx; x <= maxx; x++) {
            float px_c = x + 0.5f, py_c = y + 0.5f;
            float w0 = ((x1 - px_c) * (y2 - py_c) - (x2 - px_c) * (y1 - py_c)) * inv;
            float w1 = ((x2 - px_c) * (y0 - py_c) - (x0 - px_c) * (y2 - py_c)) * inv;
            float w2 = 1.0f - w0 - w1;
            if (w0 < 0 || w1 < 0 || w2 < 0) continue;
            float u = a->u * w0 + b->u * w1 + c->u * w2;
            float v = a->v * w0 + b->v * w1 + c->v * w2;
            uint32_t src = sample_tex(tex, u, v, mul);
            uint32_t *dstp = &px[(size_t)y * w + x];
            *dstp = blend(*dstp, src, sgl.blend_on, sgl.blend_src, sgl.blend_dst);
        }
    }
}

static void fetch_attrib(int idx, int vert, const SgAttrib *at, float *out, int n)
{
    memset(out, 0, sizeof(float) * (size_t)n);
    if (!at->enabled || !at->ptr) return;
    const uint8_t *base = (const uint8_t *)at->ptr;
    if (g_cur_buf > 0 && g_bufs[g_cur_buf].data) {
        base = (const uint8_t *)g_bufs[g_cur_buf].data + (size_t)(uintptr_t)at->ptr;
    }
    const uint8_t *p = base + (size_t)vert * at->stride;
    for (int i = 0; i < n && i < at->size; i++) {
        if (at->type == GL_FLOAT) out[i] = ((const float *)p)[i];
        else if (at->type == GL_SHORT) out[i] = ((const int16_t *)p)[i] / (at->normalized ? 32767.0f : 1.0f);
        else if (at->type == GL_UNSIGNED_SHORT) out[i] = ((const uint16_t *)p)[i] / (at->normalized ? 65535.0f : 1.0f);
        else out[i] = p[i] / (at->normalized ? 255.0f : 1.0f);
    }
}

static void draw_arrays(GLenum mode, GLint first, GLsizei count)
{
    SgProgram *pg = (sgl.cur_prog > 0) ? &sgl.prog[sgl.cur_prog] : NULL;
    const float *M = NULL;
    const float *mul = NULL;
    if (pg) {
        if (pg->mat_unif >= 0 && pg->mat_unif < pg->nuni) M = pg->u[pg->mat_unif].m;
        if (pg->color_unif >= 0 && pg->color_unif < pg->nuni) mul = pg->u[pg->color_unif].v;
    }
    const SgTex *tex = NULL;
    if (sgl.bound_tex > 0 && sgl.bound_tex < SG_MAX_TEX) tex = &sgl.tex[sgl.bound_tex];

    float vpw = (float)(sgl.vp_w > 0 ? sgl.vp_w : 1), vph = (float)(sgl.vp_h > 0 ? sgl.vp_h : 1);

    Vtx *buf = (Vtx *)malloc(sizeof(Vtx) * (size_t)count);
    if (!buf) return;
    for (GLsizei i = 0; i < count; i++) {
        int vi = first + i;
        float pos[4], tc[4];
        fetch_attrib(0, vi, &sgl.attr[0], pos, 4);
        /* 4 个 unsigned short 表示两个字节坐标（SurfaceFlinger 常见写法） */
        if (sgl.attr[1].enabled && sgl.attr[1].type == GL_UNSIGNED_SHORT && sgl.attr[1].size == 4) {
            const uint8_t *base = (const uint8_t *)sgl.attr[1].ptr;
            if (g_cur_buf > 0 && g_bufs[g_cur_buf].data)
                base = (const uint8_t *)g_bufs[g_cur_buf].data + (size_t)(uintptr_t)sgl.attr[1].ptr;
            const uint16_t *p = (const uint16_t *)(base + (size_t)vi * sgl.attr[1].stride);
            tc[0] = (float)(p[0] & 0xFF) / 255.0f;
            tc[1] = (float)((p[0] >> 8) & 0xFF) / 255.0f;
        } else {
            fetch_attrib(1, vi, &sgl.attr[1], tc, 4);
        }
        float x = pos[0], y = pos[1], z = pos[2], w = (sgl.attr[0].size >= 4 && sgl.attr[0].size == 4) ? pos[3] : 1.0f;
        if (sgl.attr[0].size < 4) w = 1.0f;
        if (M) {
            float cx = M[0] * x + M[4] * y + M[8] * z + M[12] * w;
            float cy = M[1] * x + M[5] * y + M[9] * z + M[13] * w;
            float cz = M[2] * x + M[6] * y + M[10] * z + M[14] * w;
            float cw = M[3] * x + M[7] * y + M[11] * z + M[15] * w;
            x = cx; y = cy; z = cz; w = cw;
        }
        if (w == 0) w = 1e-6f;
        float ndc_x = x / w, ndc_y = y / w;
        buf[i].x = (ndc_x * 0.5f + 0.5f) * vpw + sgl.vp_x;
        buf[i].y = (1.0f - (ndc_y * 0.5f + 0.5f)) * vph + sgl.vp_y;
        buf[i].z = z / w;
        buf[i].w = w;
        buf[i].u = tc[0];
        buf[i].v = tc[1];
    }

    if (mode == GL_TRIANGLES) {
        for (GLsizei i = 0; i + 2 < count; i += 3) raster_tri(&buf[i], &buf[i + 1], &buf[i + 2], tex, mul);
    } else if (mode == GL_TRIANGLE_STRIP) {
        for (GLsizei i = 0; i + 2 < count; i++) {
            if (i & 1) raster_tri(&buf[i + 1], &buf[i], &buf[i + 2], tex, mul);
            else raster_tri(&buf[i], &buf[i + 1], &buf[i + 2], tex, mul);
        }
    } else if (mode == GL_TRIANGLE_FAN) {
        for (GLsizei i = 1; i + 1 < count; i++) raster_tri(&buf[0], &buf[i], &buf[i + 1], tex, mul);
    }
    free(buf);
}

void glDrawArrays(GLenum mode, GLint first, GLsizei count)
{
    if (count <= 0) return;
    draw_arrays(mode, first, count);
}

void glDrawElements(GLenum mode, GLsizei count, GLenum type, const void *indices)
{
    if (count <= 0) return;
    /* 展开索引：把索引值重排成顺序数组再画 */
    GLsizei maxv = 0;
    for (GLsizei i = 0; i < count; i++) {
        GLint v = (type == GL_UNSIGNED_SHORT) ? ((const uint16_t *)indices)[i]
                                               : (GLint)((const uint8_t *)indices)[i];
        if (v > maxv) maxv = v;
    }
    /* 直接按索引取值：重建临时 attribs 代价高，这里用一次性烘焙 */
    int saved[4];
    for (int k = 0; k < 2; k++) {
        saved[k] = sgl.attr[k].stride;
        (void)saved[k];
    }
    for (GLsizei i = 0; i + 2 < count; i += 3) {
        GLint idx[3];
        for (int k = 0; k < 3; k++) {
            int j = i + k;
            idx[k] = (type == GL_UNSIGNED_SHORT) ? ((const uint16_t *)indices)[j]
                                                 : (GLint)((const uint8_t *)indices)[j];
        }
        Vtx tri[3];
        for (int k = 0; k < 3; k++) {
            Vtx one;
            GLenum m = GL_TRIANGLES;
            /* 复用 draw_arrays 的单点路径：构造一个只画 1 顶点的调用不划算，
               这里直接内联一次变换 */
            const SgProgram *pg = (sgl.cur_prog > 0) ? &sgl.prog[sgl.cur_prog] : NULL;
            const float *M = (pg && pg->mat_unif >= 0 && pg->mat_unif < pg->nuni) ? pg->u[pg->mat_unif].m : NULL;
            float pos[4], tc[4];
            fetch_attrib(0, idx[k], &sgl.attr[0], pos, 4);
            fetch_attrib(1, idx[k], &sgl.attr[1], tc, 4);
            float x = pos[0], y = pos[1], z = pos[2], w = (sgl.attr[0].size == 4) ? pos[3] : 1.0f;
            if (M) {
                float cx = M[0] * x + M[4] * y + M[8] * z + M[12] * w;
                float cy = M[1] * x + M[5] * y + M[9] * z + M[13] * w;
                float cz = M[2] * x + M[6] * y + M[10] * z + M[14] * w;
                float cw = M[3] * x + M[7] * y + M[11] * z + M[15] * w;
                x = cx; y = cy; z = cz; w = cw;
            }
            if (w == 0) w = 1e-6f;
            one.x = ((x / w) * 0.5f + 0.5f) * (float)(sgl.vp_w ? sgl.vp_w : 1) + sgl.vp_x;
            one.y = (1.0f - ((y / w) * 0.5f + 0.5f)) * (float)(sgl.vp_h ? sgl.vp_h : 1) + sgl.vp_y;
            one.z = z / w; one.w = w; one.u = tc[0]; one.v = tc[1];
            tri[k] = one;
            (void)m;
        }
        const SgTex *tex = (sgl.bound_tex > 0 && sgl.bound_tex < SG_MAX_TEX) ? &sgl.tex[sgl.bound_tex] : NULL;
        const SgProgram *pg = (sgl.cur_prog > 0) ? &sgl.prog[sgl.cur_prog] : NULL;
        const float *mul = (pg && pg->color_unif >= 0 && pg->color_unif < pg->nuni) ? pg->u[pg->color_unif].v : NULL;
        raster_tri(&tri[0], &tri[1], &tri[2], tex, mul);
    }
    (void)maxv;
}

void glReadPixels(GLint x, GLint y, GLsizei w, GLsizei h, GLenum fmt, GLenum type, void *data)
{
    int sw = 0, sh = 0;
    uint32_t *px = cur_pixels(&sw, &sh);
    if (!px || !data) return;
    uint8_t *out = (uint8_t *)data;
    for (int r = 0; r < h; r++) {
        for (int c = 0; c < w; c++) {
            int sx = x + c, sy = sh - 1 - (y + r);
            if (sx < 0 || sy < 0 || sx >= sw || sy >= sh) continue;
            uint32_t p = px[(size_t)sy * sw + sx];
            if (type == GL_UNSIGNED_BYTE) {
                size_t o = ((size_t)r * w + c) * (fmt == GL_RGBA ? 4 : 3);
                out[o] = (uint8_t)(p & 0xFF);
                out[o + 1] = (uint8_t)((p >> 8) & 0xFF);
                out[o + 2] = (uint8_t)((p >> 16) & 0xFF);
                if (fmt == GL_RGBA) out[o + 3] = (uint8_t)((p >> 24) & 0xFF);
            }
        }
    }
}
/* ---- 给 libEGL.so 用的导出面（状态只在本库里存一份） ---- */
AgSurface *ortui_surface_new(int w, int h) { return ag_surface_new(w, h); }
void ortui_surface_free(AgSurface *s) { ag_surface_free(s); }
void ortui_bind(AgSurface *s) { sg_bind_surface(s); }
void ortui_present(AgSurface *s) { if (s) ag_present(s); }
void ortui_size(int *w, int *h) { ag_query_size(w, h); }
int ortui_tap(int x, int y) { return ag_tap(x, y); }
