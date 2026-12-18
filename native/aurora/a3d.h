/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Aurora3D —— Aurora 的三维管线：顶点/片元着色器 VM、裁剪、透视校正光栅、
 * 深度缓冲、纹理采样、Blinn-Phong 光照、virgl-lite 命令解释。
 * 全部软件实现，不依赖 GLES / Vulkan，也不依赖宿主 GPU。 */
#ifndef A3D_H
#define A3D_H

#include <stdint.h>
#include "aurora.h"

#define A3D_MAX_SHADER 96

enum {
    AOP_END = 0,
    AOP_MOV,      /* dst = a */
    AOP_IMM,      /* dst = imm */
    AOP_MUL,      /* dst = a * b */
    AOP_ADD,      /* dst = a + b */
    AOP_MAD,      /* dst = a * b + imm */
    AOP_DP3,      /* dst.x = dot3(a,b) */
    AOP_DP4,      /* dst.x = dot4(a,b) */
    AOP_NRM,      /* dst = normalize3(a) */
    AOP_SAMPLE,   /* dst = texture(a.xy) */
    AOP_LERP,     /* dst = lerp(a, b, imm.x) */
    AOP_POW,      /* dst.x = pow(a.x, imm.x) */
    AOP_MAX,      /* dst = max(a, b) 逐分量 */
    AOP_MIN,      /* dst = min(a, b) 逐分量 */
    AOP_SUB,      /* dst = a - b */
    AOP_BCW,      /* dst.xyz = a.xyz, dst.w = b.x（vec4(vec3, w) 用） */
    AOP_SWZ,      /* dst[k] = a[imm[k]] */
    AOP_MAT4,     /* dst = prog->mat * a */
    AOP_NEG,      /* dst = -a */
    AOP_INS,      /* dst[a] = b[imm[0]]（components 写回） */
    AOP_CMP,      /* dst.x = (a.x < b.x) ? 1 : 0 */
    AOP_IF,       /* a.x != 0 才执行到 ELSE/ENDIF，否则跳到 ELSE/ENDIF 之后 */
    AOP_ELSE,
    AOP_ENDIF,
    AOP_KIL,      /* a.x <= 0 时丢弃片元 */
    AOP_SIN, AOP_COS, AOP_ABS, AOP_FLOOR, AOP_FRAC, AOP_SQRT, AOP_NOP
};

typedef struct {
    uint8_t op, dst, a, b, c;
    float imm[4];
} ainsn;

/** 一段着色器：寄存器文件 16 个 vec4，r0..r3 为输入，执行到 AOP_END。 */
typedef struct {
    ainsn code[A3D_MAX_SHADER];
    int n;
    const char *name;
    float mat[16];      /* AOP_MAT4 用的矩阵（列主序） */
    int ok;
    int skip;           /* 上一次执行的 KIL 置位，片元被丢弃 */
    char error[192];
} aprog;

typedef struct {
    int w, h;
    uint32_t *px;       /* 0xAARRGGBB */
} atex;

typedef struct {
    float x, y, z, w;
} avec4;

typedef struct {
    float m[16];        /* 列主序，与 GL 一致 */
} amat4;

/* 着色器装载与执行（给测试与自检用） */
int a3d_prog_push(aprog *p, int op, int dst, int a, int b, int c);
int a3d_prog_imm(aprog *p, int op, int dst, int a, float i0, float i1, float i2, float i3);
int a3d_prog_run(const aprog *p, float regs[16][4], const atex *tex);

/* 矩阵 */
void a3d_mat_identity(amat4 *m);
void a3d_mat_mul(amat4 *out, const amat4 *a, const amat4 *b);
void a3d_mat_perspective(amat4 *m, float fovy_deg, float aspect, float zn, float zf);
void a3d_mat_lookat(amat4 *m, const float eye[3], const float at[3], const float up[3]);
void a3d_mat_translate(amat4 *m, float x, float y, float z);
void a3d_mat_rotate(amat4 *m, float ax, float ay, float az, float deg);
void a3d_mat_scale(amat4 *m, float x, float y, float z);

/* 管线 */
typedef struct a3d_ctx a3d_ctx;

typedef struct {
    float pos[4];
    float nrm[3];
    float uv[2];
    float col[4];
} a3d_vertex;

a3d_ctx *a3d_new(asurf *fb, int w, int h);
void a3d_free(a3d_ctx *c);
void a3d_clear(a3d_ctx *c, uint32_t color, float depth);
void a3d_set_programs(a3d_ctx *c, const aprog *vert, const aprog *frag);
void a3d_set_mvp(a3d_ctx *c, const amat4 *mvp);
void a3d_set_texture(a3d_ctx *c, const atex *t);
void a3d_set_light(a3d_ctx *c, const float dir[3], float ambient, uint32_t color);
void a3d_set_blend(a3d_ctx *c, int enabled);
void a3d_set_cull(a3d_ctx *c, int cull_backface);
long a3d_draw_triangles(a3d_ctx *c, const a3d_vertex *v, int count); /* 返回实际光栅的三角形数 */
long a3d_pixels(a3d_ctx *c);

/* 内置着色器：程序化生成，不依赖外部字符串 */
const aprog *a3d_default_vertex(void);
const aprog *a3d_default_fragment(void);

/* virgl-lite：解释 virtio-gpu 的 3D 命令流。返回处理的命令数，*unsupported 记录不认识的数量。 */
typedef const void *(*a3d_map_fn)(void *user, uint64_t addr, uint64_t len);

int a3d_virgl_exec(a3d_ctx *c, const uint32_t *cmd, int dwords, int *unsupported);
int a3d_virgl_exec2(a3d_ctx *c, const uint32_t *cmd, int dwords,
                    a3d_map_fn map, void *user, int *unsupported);

#endif