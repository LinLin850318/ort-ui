/* SPDX-License-Identifier: GPL-3.0-or-later */
/* AuroraGPU 实现：EGL pbuffer + GLES3 离屏 FBO，真 GLSL 着色器 + 硬件光栅。
 * 读回后与软件路径同一套 asurf，所以 VNC / 合成不需要区分后端。 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>

#include "agl.h"

struct agpu {
    EGLDisplay dpy;
    EGLContext ctx;
    EGLSurface surf;
    EGLConfig cfg;
    int w, h;
    int ok;
    GLuint fbo, color_rb, depth_rb;
    GLuint prog;
    GLuint tex;
    GLuint vbo;
    GLuint vao;
    char renderer[128];
    char error[256];
};

static const char *DEF_VS =
    "#version 300 es\n"
    "layout(location=0) in vec3 aPos;\n"
    "layout(location=1) in vec3 aNrm;\n"
    "layout(location=2) in vec2 aUv;\n"
    "layout(location=3) in vec4 aCol;\n"
    "uniform mat4 uMvp;\n"
    "uniform vec3 uLight;\n"
    "uniform float uAmbient;\n"
    "out vec2 vUv;\n"
    "out vec3 vNrm;\n"
    "out vec4 vCol;\n"
    "void main() {\n"
    "  vUv = aUv;\n"
    "  vNrm = aNrm;\n"
    "  float nd = max(dot(normalize(aNrm), normalize(uLight)), 0.0);\n"
    "  vCol = aCol * (uAmbient + (1.0 - uAmbient) * nd);\n"
    "  gl_Position = uMvp * vec4(aPos, 1.0);\n"
    "}\n";

static const char *DEF_FS =
    "#version 300 es\n"
    "precision mediump float;\n"
    "in vec2 vUv;\n"
    "in vec3 vNrm;\n"
    "in vec4 vCol;\n"
    "uniform sampler2D uTex;\n"
    "out vec4 oColor;\n"
    "void main() {\n"
    "  oColor = texture(uTex, vUv) * vCol;\n"
    "}\n";

static void set_err(agpu *g, const char *msg)
{
    if (!g) return;
    snprintf(g->error, sizeof(g->error), "%s", msg);
    g->ok = 0;
}

static GLuint compile(agpu *g, GLenum type, const char *src)
{
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, NULL);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetShaderInfoLog(s, sizeof(log), NULL, log);
        snprintf(g->error, sizeof(g->error), "shader: %s", log);
        glDeleteShader(s);
        return 0;
    }
    return s;
}

agpu *agpu_new(int w, int h)
{
    agpu *g = calloc(1, sizeof(*g));
    if (!g) return NULL;
    g->w = w;
    g->h = h;

    g->dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (g->dpy == EGL_NO_DISPLAY) { set_err(g, "no EGL display"); return g; }
    if (!eglInitialize(g->dpy, NULL, NULL)) { set_err(g, "eglInitialize failed"); return g; }

    EGLint attr[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 24,
        EGL_NONE
    };
    EGLint n = 0;
    if (!eglChooseConfig(g->dpy, attr, &g->cfg, 1, &n) || n < 1) {
        set_err(g, "no EGL config for ES3");
        return g;
    }
    EGLint pb[] = { EGL_WIDTH, w, EGL_HEIGHT, h, EGL_NONE };
    g->surf = eglCreatePbufferSurface(g->dpy, g->cfg, pb);
    if (g->surf == EGL_NO_SURFACE) { set_err(g, "pbuffer failed"); return g; }
    EGLint ctxattr[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    g->ctx = eglCreateContext(g->dpy, g->cfg, EGL_NO_CONTEXT, ctxattr);
    if (g->ctx == EGL_NO_CONTEXT) { set_err(g, "ES3 context failed"); return g; }
    if (!eglMakeCurrent(g->dpy, g->surf, g->surf, g->ctx)) { set_err(g, "makeCurrent failed"); return g; }

    const char *r = (const char *)glGetString(GL_RENDERER);
    snprintf(g->renderer, sizeof(g->renderer), "%s", r ? r : "unknown");

    glGenFramebuffers(1, &g->fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, g->fbo);
    glGenRenderbuffers(1, &g->color_rb);
    glBindRenderbuffer(GL_RENDERBUFFER, g->color_rb);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, w, h);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, g->color_rb);
    glGenRenderbuffers(1, &g->depth_rb);
    glBindRenderbuffer(GL_RENDERBUFFER, g->depth_rb);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, w, h);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, g->depth_rb);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
        set_err(g, "FBO incomplete");
        return g;
    }

    GLuint vs = compile(g, GL_VERTEX_SHADER, DEF_VS);
    if (!vs) return g;
    GLuint fs = compile(g, GL_FRAGMENT_SHADER, DEF_FS);
    if (!fs) { glDeleteShader(vs); return g; }
    g->prog = glCreateProgram();
    glAttachShader(g->prog, vs);
    glAttachShader(g->prog, fs);
    glLinkProgram(g->prog);
    GLint linked = 0;
    glGetProgramiv(g->prog, GL_LINK_STATUS, &linked);
    glDeleteShader(vs);
    glDeleteShader(fs);
    if (!linked) { set_err(g, "program link failed"); return g; }

    glGenTextures(1, &g->tex);
    glBindTexture(GL_TEXTURE_2D, g->tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
    {   /* 默认 1x1 白纹理：没绑材质时也要"有光照的实体"，不能整块黑 */
        const uint8_t white[4] = { 255, 255, 255, 255 };
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, white);
    }

    glGenVertexArrays(1, &g->vao);
    glGenBuffers(1, &g->vbo);
    glBindVertexArray(g->vao);
    glBindBuffer(GL_ARRAY_BUFFER, g->vbo);
    const GLsizei stride = sizeof(a3d_vertex);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, stride, (void *)0);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, stride, (void *)(sizeof(float) * 4));
    glEnableVertexAttribArray(2);
    glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, stride, (void *)(sizeof(float) * 7));
    glEnableVertexAttribArray(3);
    glVertexAttribPointer(3, 4, GL_FLOAT, GL_FALSE, stride, (void *)(sizeof(float) * 9));

    glViewport(0, 0, w, h);
    glEnable(GL_DEPTH_TEST);
    glDepthFunc(GL_LESS);
    glClearColor(0, 0, 0, 1);
    g->ok = 1;
    return g;
}

void agpu_free(agpu *g)
{
    if (!g) return;
    if (g->dpy && g->dpy != EGL_NO_DISPLAY) {
        eglMakeCurrent(g->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (g->ctx != EGL_NO_CONTEXT) eglDestroyContext(g->dpy, g->ctx);
        if (g->surf != EGL_NO_SURFACE) eglDestroySurface(g->dpy, g->surf);
        eglTerminate(g->dpy);
    }
    free(g);
}

int agpu_ok(const agpu *g) { return g && g->ok; }
const char *agpu_renderer(const agpu *g) { return g ? g->renderer : ""; }
const char *agpu_error(const agpu *g) { return g ? g->error : "no context"; }

void agpu_clear(agpu *g, uint32_t color, float depth)
{
    if (!agpu_ok(g)) return;
    float r = ((color >> 16) & 0xff) / 255.0f;
    float gg = ((color >> 8) & 0xff) / 255.0f;
    float b = (color & 0xff) / 255.0f;
    glClearColor(r, gg, b, 1.0f);
    glClearDepthf(depth);
    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
}

static int build_program(agpu *g, const char *vs_src, const char *fs_src)
{
    GLuint vs = compile(g, GL_VERTEX_SHADER, vs_src);
    if (!vs) return 0;
    GLuint fs = compile(g, GL_FRAGMENT_SHADER, fs_src);
    if (!fs) { glDeleteShader(vs); return 0; }
    GLuint p = glCreateProgram();
    glAttachShader(p, vs);
    glAttachShader(p, fs);
    glLinkProgram(p);
    GLint linked = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &linked);
    glDeleteShader(vs);
    glDeleteShader(fs);
    if (!linked) {
        char log[512];
        glGetProgramInfoLog(p, sizeof(log), NULL, log);
        snprintf(g->error, sizeof(g->error), "link: %s", log);
        glDeleteProgram(p);
        return 0;
    }
    if (g->prog) glDeleteProgram(g->prog);
    g->prog = p;
    return 1;
}

int agpu_draw(agpu *g, const float mvp[16], const a3d_vertex *v, int count,
              const atex *tex, const char *vs, const char *fs)
{
    if (!agpu_ok(g) || !v || count < 3) return 0;
    if (vs || fs) {
        if (!build_program(g, vs ? vs : DEF_VS, fs ? fs : DEF_FS)) return 0;
    }
    glUseProgram(g->prog);
    GLint loc = glGetUniformLocation(g->prog, "uMvp");
    if (loc >= 0 && mvp) glUniformMatrix4fv(loc, 1, GL_FALSE, mvp);
    float light[3] = {-0.45f, 0.75f, 0.55f};
    GLint lloc = glGetUniformLocation(g->prog, "uLight");
    if (lloc >= 0) glUniform3fv(lloc, 1, light);
    GLint aloc = glGetUniformLocation(g->prog, "uAmbient");
    if (aloc >= 0) glUniform1f(aloc, 0.28f);

    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, g->tex);
    if (tex && tex->w > 0 && tex->h > 0) {
        uint8_t *rgba = malloc((size_t)tex->w * tex->h * 4);
        if (rgba) {
            for (int i = 0; i < tex->w * tex->h; i++) {
                uint32_t p = tex->px[i];
                rgba[i * 4 + 0] = (uint8_t)((p >> 16) & 0xff);
                rgba[i * 4 + 1] = (uint8_t)((p >> 8) & 0xff);
                rgba[i * 4 + 2] = (uint8_t)(p & 0xff);
                rgba[i * 4 + 3] = 0xff;
            }
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, tex->w, tex->h, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            free(rgba);
        }
    }
    GLint tloc = glGetUniformLocation(g->prog, "uTex");
    if (tloc >= 0) glUniform1i(tloc, 0);

    glBindVertexArray(g->vao);
    glBindBuffer(GL_ARRAY_BUFFER, g->vbo);
    glBufferData(GL_ARRAY_BUFFER, (GLsizeiptr)(sizeof(a3d_vertex) * count), v, GL_STREAM_DRAW);
    glDrawArrays(GL_TRIANGLES, 0, count);
    glFinish();
    return count / 3;
}

int agpu_read(agpu *g, asurf *out)
{
    if (!agpu_ok(g) || !out) return -1;
    int w = g->w < out->w ? g->w : out->w;
    int h = g->h < out->h ? g->h : out->h;
    uint8_t *buf = malloc((size_t)g->w * g->h * 4);
    if (!buf) return -1;
    glReadPixels(0, 0, g->w, g->h, GL_RGBA, GL_UNSIGNED_BYTE, buf);
    for (int y = 0; y < h; y++) {
        const uint8_t *row = buf + (size_t)(g->h - 1 - y) * g->w * 4;
        for (int x = 0; x < w; x++) {
            uint32_t r = row[x * 4 + 0], gg = row[x * 4 + 1], b = row[x * 4 + 2];
            out->px[(size_t)y * out->stride + x] = 0xff000000u | (r << 16) | (gg << 8) | b;
        }
    }
    free(buf);
    return 0;
}