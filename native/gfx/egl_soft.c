/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * 软件 EGL —— 给客机用户态一个不需要 host GPU 的 EGL 1.4 表面。
 * 窗口表面直接落在 andgfx 的软件 framebuffer 上，SwapBuffers 时推到 fb0。
 */
#include "softgl.h"

/* 状态在 libGLESv2 里只有一份，EGL 只做转发 */
extern AgSurface *ortui_surface_new(int w, int h);
extern void ortui_surface_free(AgSurface *s);
extern void ortui_bind(AgSurface *s);
extern void ortui_present(AgSurface *s);
extern void ortui_size(int *w, int *h);
extern int ortui_tap(int x, int y);

#include <stdlib.h>
#include <string.h>
#include <stdio.h>

#define EGL_TRUE 1
#define EGL_FALSE 0
#define EGL_SUCCESS 0x3000
#define EGL_NOT_INITIALIZED 0x3001
#define EGL_BAD_ACCESS 0x3002
#define EGL_BAD_PARAMETER 0x3003
#define EGL_BAD_DISPLAY 0x3008

#define EGL_NONE 0x3038
#define EGL_RED_SIZE 0x3024
#define EGL_GREEN_SIZE 0x3023
#define EGL_BLUE_SIZE 0x3022
#define EGL_ALPHA_SIZE 0x3021
#define EGL_DEPTH_SIZE 0x3025
#define EGL_STENCIL_SIZE 0x3026
#define EGL_SURFACE_TYPE 0x3033
#define EGL_RENDERABLE_TYPE 0x3040
#define EGL_WINDOW_BIT 0x0004
#define EGL_PBUFFER_BIT 0x0001
#define EGL_OPENGL_ES2_BIT 0x0004
#define EGL_OPENGL_ES_API 0x30A0
#define EGL_WIDTH 0x3057
#define EGL_HEIGHT 0x3056
#define EGL_CONTEXT_CLIENT_VERSION 0x3098
#define EGL_VENDOR 0x3053
#define EGL_VERSION 0x3054
#define EGL_EXTENSIONS 0x3055

typedef struct EglSurfaceRec {
    int used, is_pbuffer, w, h;
    AgSurface *s;
} EglSurfaceRec;

typedef struct EglCtxRec { int used, version; } EglCtxRec;

static EGLint g_err = EGL_SUCCESS;
static EglSurfaceRec g_surfaces[8];
static EglCtxRec g_ctx[8];
static EglSurfaceRec *g_current = NULL;
static int g_inited = 0;

static EGLint ctx_attr[32];

EGLDisplay eglGetDisplay(void *native)
{
    (void)native;
    return (EGLDisplay)(uintptr_t)1;
}
EGLint eglGetError(void) { EGLint e = g_err; g_err = EGL_SUCCESS; return e; }

EGLBoolean eglInitialize(EGLDisplay dpy, EGLint *major, EGLint *minor)
{
    (void)dpy;
    g_inited = 1;
    if (major) *major = 1;
    if (minor) *minor = 4;
    return EGL_TRUE;
}

EGLBoolean eglTerminate(EGLDisplay dpy) { (void)dpy; g_inited = 0; return EGL_TRUE; }

EGLBoolean eglChooseConfig(EGLDisplay dpy, const EGLint *attr, EGLConfig *cfgs, EGLint n, EGLint *num)
{
    (void)dpy; (void)attr;
    if (cfgs && n > 0) cfgs[0] = (EGLConfig)(uintptr_t)0x10;
    if (num) *num = 1;
    return EGL_TRUE;
}

EGLBoolean eglGetConfigAttrib(EGLDisplay dpy, EGLConfig cfg, EGLint attr, EGLint *value)
{
    (void)dpy; (void)cfg;
    if (!value) return EGL_FALSE;
    switch (attr) {
    case EGL_RED_SIZE: case EGL_GREEN_SIZE: case EGL_BLUE_SIZE: *value = 8; break;
    case EGL_ALPHA_SIZE: *value = 8; break;
    case EGL_DEPTH_SIZE: case EGL_STENCIL_SIZE: *value = 0; break;
    case EGL_SURFACE_TYPE: *value = EGL_WINDOW_BIT | EGL_PBUFFER_BIT; break;
    case EGL_RENDERABLE_TYPE: *value = EGL_OPENGL_ES2_BIT; break;
    default: *value = 0; break;
    }
    return EGL_TRUE;
}

EGLSurface eglCreateWindowSurface(EGLDisplay dpy, EGLConfig cfg, EGLNativeWindowType win, const EGLint *attr)
{
    (void)dpy; (void)cfg; (void)attr;
    for (int i = 1; i < 8; i++) {
        if (!g_surfaces[i].used) {
            int w = 0, h = 0;
            ortui_size(&w, &h);
            g_surfaces[i].used = 1;
            g_surfaces[i].is_pbuffer = 0;
            g_surfaces[i].s = ortui_surface_new(w, h);
            g_surfaces[i].w = w;
            g_surfaces[i].h = h;
            (void)win;
            return (EGLSurface)&g_surfaces[i];
        }
    }
    g_err = EGL_BAD_ACCESS;
    return (EGLSurface)0;
}

EGLSurface eglCreatePbufferSurface(EGLDisplay dpy, EGLConfig cfg, const EGLint *attr)
{
    (void)dpy; (void)cfg;
    int w = 16, h = 16;
    if (attr) {
        for (int i = 0; attr[i] != EGL_NONE; i += 2) {
            if (attr[i] == EGL_WIDTH) w = attr[i + 1];
            if (attr[i] == EGL_HEIGHT) h = attr[i + 1];
        }
    }
    for (int i = 1; i < 8; i++) {
        if (!g_surfaces[i].used) {
            g_surfaces[i].used = 1;
            g_surfaces[i].is_pbuffer = 1;
            g_surfaces[i].w = w;
            g_surfaces[i].h = h;
            g_surfaces[i].s = ortui_surface_new(w, h);
            return (EGLSurface)&g_surfaces[i];
        }
    }
    return (EGLSurface)0;
}

EGLContext eglCreateContext(EGLDisplay dpy, EGLConfig cfg, EGLContext share, const EGLint *attr)
{
    (void)dpy; (void)cfg; (void)share;
    int ver = 2;
    if (attr) {
        for (int i = 0; attr[i] != EGL_NONE; i += 2) {
            if (attr[i] == EGL_CONTEXT_CLIENT_VERSION) ver = attr[i + 1];
        }
    }
    for (int i = 1; i < 8; i++) {
        if (!g_ctx[i].used) {
            g_ctx[i].used = 1;
            g_ctx[i].version = ver;
            return (EGLContext)&g_ctx[i];
        }
    }
    return (EGLContext)0;
}

EGLBoolean eglMakeCurrent(EGLDisplay dpy, EGLSurface draw, EGLSurface read, EGLContext ctx)
{
    (void)dpy; (void)read;
    EglSurfaceRec *surf = (EglSurfaceRec *)draw;
    if (!ctx) {
        g_current = NULL;
        ortui_bind(NULL);
        return EGL_TRUE;
    }
    if (!surf || !surf->used || !surf->s) { g_err = EGL_BAD_PARAMETER; return EGL_FALSE; }
    g_current = surf;
    ortui_bind(surf->s);
    return EGL_TRUE;
}

EGLBoolean eglSwapBuffers(EGLDisplay dpy, EGLSurface surf)
{
    (void)dpy;
    EglSurfaceRec *s = (EglSurfaceRec *)surf;
    if (s && s->used && s->s && !s->is_pbuffer) ortui_present(s->s);
    return EGL_TRUE;
}

EGLBoolean eglDestroySurface(EGLDisplay dpy, EGLSurface surf)
{
    (void)dpy;
    EglSurfaceRec *s = (EglSurfaceRec *)surf;
    if (s && s->used) { ortui_surface_free(s->s); memset(s, 0, sizeof(*s)); }
    return EGL_TRUE;
}

EGLBoolean eglDestroyContext(EGLDisplay dpy, EGLContext ctx)
{
    (void)dpy;
    EglCtxRec *c = (EglCtxRec *)ctx;
    if (c) memset(c, 0, sizeof(*c));
    return EGL_TRUE;
}

EGLBoolean eglQuerySurface(EGLDisplay dpy, EGLSurface surf, EGLint attr, EGLint *value)
{
    (void)dpy;
    EglSurfaceRec *s = (EglSurfaceRec *)surf;
    if (!s || !value) return EGL_FALSE;
    if (attr == EGL_WIDTH) *value = s->w;
    else if (attr == EGL_HEIGHT) *value = s->h;
    else *value = 0;
    return EGL_TRUE;
}

EGLBoolean eglBindAPI(EGLenum api) { (void)api; return EGL_TRUE; }
EGLenum eglQueryAPI(void) { return EGL_OPENGL_ES_API; }
EGLBoolean eglReleaseThread(void) { return EGL_TRUE; }
EGLBoolean eglSwapInterval(EGLDisplay dpy, EGLint i) { (void)dpy; (void)i; return EGL_TRUE; }
const char *eglQueryString(EGLDisplay dpy, EGLint name)
{
    (void)dpy;
    if (name == EGL_VENDOR) return "ORT-UI";
    if (name == EGL_VERSION) return "1.4 ORT-UI-softgl";
    if (name == EGL_EXTENSIONS) return "";
    return "";
}

EGLContext eglGetCurrentContext(void)
{
    for (int i = 1; i < 8; i++) if (g_ctx[i].used) return (EGLContext)&g_ctx[i];
    return (EGLContext)0;
}
EGLSurface eglGetCurrentSurface(EGLint which) { (void)which; return (EGLSurface)g_current; }
EGLDisplay eglGetCurrentDisplay(void) { return (EGLDisplay)(uintptr_t)1; }
EGLBoolean eglWaitGL(void) { return EGL_TRUE; }
EGLBoolean eglWaitNative(EGLint e) { (void)e; return EGL_TRUE; }
EGLBoolean eglCopyBuffers(EGLDisplay d, EGLSurface s, void *n) { (void)d; (void)s; (void)n; return EGL_TRUE; }
EGLBoolean eglSurfaceAttrib(EGLDisplay d, EGLSurface s, EGLint a, EGLint v) { (void)d; (void)s; (void)a; (void)v; return EGL_TRUE; }
EGLBoolean eglBindTexImage(EGLDisplay d, EGLSurface s, EGLint b) { (void)d; (void)s; (void)b; return EGL_TRUE; }
EGLBoolean eglReleaseTexImage(EGLDisplay d, EGLSurface s, EGLint b) { (void)d; (void)s; (void)b; return EGL_TRUE; }