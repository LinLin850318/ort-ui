/* SPDX-License-Identifier: GPL-3.0-or-later */
/* ORT-UI 软件 GL 后端：内部状态与入口声明 */
#ifndef SOFTGL_H
#define SOFTGL_H

#include <stdint.h>
#include "andgfx.h"

typedef unsigned int GLenum;
typedef unsigned int GLuint;
typedef int GLint;
typedef int GLsizei;
typedef float GLfloat;
typedef int GLboolean;
typedef unsigned char GLubyte;
typedef char GLchar;
typedef intptr_t GLintptr;
typedef ptrdiff_t GLsizeiptr;
typedef void GLvoid;

/* ---- EGL 类型（只用指针语义） ---- */
typedef void *EGLDisplay;
typedef void *EGLConfig;
typedef void *EGLSurface;
typedef void *EGLContext;
typedef void *EGLNativeWindowType;
typedef int EGLint;
typedef unsigned int EGLBoolean;
typedef unsigned int EGLenum;

/* ---- 软后端内部 ---- */
#define SG_MAX_TEX 16
#define SG_MAX_PROG 16
#define SG_MAX_UNIF 64
#define SG_MAX_FBO 8

#define SG_MAX_MIP 12

typedef struct {
    int used, w, h;
    uint32_t *pix;        /* RGBA8888 */
    GLenum fmt;
    int linear;
    int nmip;
    uint32_t *mip[SG_MAX_MIP];   /* 0 就是 pix 的副本，逐级盒式降采样 */
    int mip_w[SG_MAX_MIP], mip_h[SG_MAX_MIP];
} SgTex;

typedef struct {
    char name[64];
    GLenum type;
    int kind;             /* 0=none 1=mat4 2=vec4 3=float 4=int */
    GLfloat m[16];
    GLfloat v[4];
} SgUnif;

typedef struct {
    int used, linked;
    char vs[4096], fs[4096];
    SgUnif u[SG_MAX_UNIF];
    int nuni;
    int has_tex;          /* 片元里用了 texture2D */
    int color_unif;       /* 与颜色相乘的 vec4 槽位，-1 表示无 */
    int mat_unif;         /* 变换矩阵槽位，-1 表示单位阵 */
    void *vm;             /* 复杂片元着色器的解释器实例（GLSL 子集） */
} SgProgram;

typedef struct {
    int used, w, h;
    uint32_t *pix;
    int attached_tex;
    int attach_tex[4];   /* MRT：最多 4 个颜色附件 */
} SgFbo;

typedef struct {
    int enabled, size, type, stride;
    const void *ptr;
    int normalized;
} SgAttrib;

typedef struct {
    AgSurface *target;      /* 当前绘制目标 */
    SgFbo fbo[SG_MAX_FBO];
    int cur_fbo;

    SgTex tex[SG_MAX_TEX];
    int bound_tex;
    int active_unit;

    SgProgram prog[SG_MAX_PROG];
    int cur_prog;

    SgAttrib attr[16];

    uint32_t clear_color;
    int vp_x, vp_y, vp_w, vp_h;
    int scissor_on, sc_x, sc_y, sc_w, sc_h;
    int blend_on;
    GLenum blend_src, blend_dst;
    int depth_test, depth_func, depth_mask;
    float clear_depth;
    int stencil_on, st_zpass, st_fail;
    int st_func, st_ref, st_mask;
    float *zbuf;
    unsigned char *sbuf;
    int zw, zh;
    int draw_buffers[4], ndraw;
    GLenum err;
} SgState;

extern SgState sgl;

/* 供 egl 层调用：绑定默认绘制表面 */
void sg_bind_surface(AgSurface *s);
void sg_frame_done(void);

#endif