/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Aurora3D 实现：着色器 VM + 三维光栅化 + 纹理 + virgl-lite 解码。 */
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include "a3d.h"
#include "agsl.h"

#define A3D_PI 3.14159265358979f

/* ---------------- 着色器 VM ---------------- */

int a3d_prog_push(aprog *p, int op, int dst, int a, int b, int c)
{
    if (!p || p->n >= A3D_MAX_SHADER) return -1;
    ainsn *i = &p->code[p->n++];
    memset(i, 0, sizeof(*i));
    i->op = (uint8_t)op;
    i->dst = (uint8_t)dst;
    i->a = (uint8_t)a;
    i->b = (uint8_t)b;
    i->c = (uint8_t)c;
    return 0;
}

int a3d_prog_imm(aprog *p, int op, int dst, int a, float i0, float i1, float i2, float i3)
{
    if (a3d_prog_push(p, op, dst, a, 0, 0) != 0) return -1;
    ainsn *i = &p->code[p->n - 1];
    i->imm[0] = i0;
    i->imm[1] = i1;
    i->imm[2] = i2;
    i->imm[3] = i3;
    return 0;
}

static int find_else(const aprog *p, int from)
{
    int depth = 0;
    for (int i = from; i < p->n; i++) {
        int op = p->code[i].op;
        if (op == AOP_IF) depth++;
        else if (op == AOP_ENDIF) {
            if (depth == 0) return i;
            depth--;
        } else if (op == AOP_ELSE && depth == 0) return -2 - i;   /* 负数编码：ELSE 位置 */
    }
    return p->n;
}

int a3d_prog_run(const aprog *p, float regs[16][4], const atex *tex)
{
    if (!p) return -1;
    ((aprog *)p)->skip = 0;
    int skipping = 0;
    for (int pc = 0; pc < p->n; pc++) {
        const ainsn *in = &p->code[pc];
        if (in->op == AOP_END) break;
        float *d = regs[in->dst & 15];
        const float *a = regs[in->a & 15];
        const float *b = regs[in->b & 15];
        const float *c = regs[in->c & 15];
        switch (in->op) {
        case AOP_MOV:
            memcpy(d, a, sizeof(float) * 4);
            break;
        case AOP_IMM:
            memcpy(d, in->imm, sizeof(float) * 4);
            break;
        case AOP_MUL:
            for (int k = 0; k < 4; k++) d[k] = a[k] * b[k];
            break;
        case AOP_ADD:
            for (int k = 0; k < 4; k++) d[k] = a[k] + b[k];
            break;
        case AOP_MAD:
            for (int k = 0; k < 4; k++) d[k] = a[k] * b[k] + c[k];
            break;
        case AOP_DP3: {
            float v = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
            d[0] = d[1] = d[2] = d[3] = v;
            break;
        }
        case AOP_DP4: {
            float v = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3];
            d[0] = d[1] = d[2] = d[3] = v;
            break;
        }
        case AOP_NRM: {
            float len = sqrtf(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
            if (len < 1e-8f) len = 1e-8f;
            d[0] = a[0] / len;
            d[1] = a[1] / len;
            d[2] = a[2] / len;
            d[3] = 0.0f;
            break;
        }
        case AOP_SAMPLE: {
            if (!tex || tex->w <= 0 || tex->h <= 0) {
                d[0] = d[1] = d[2] = d[3] = 1.0f;
                break;
            }
            /* 双线性 + repeat：uv 小数部分取模后按纹素中心采样。 */
            float u = a[0] - floorf(a[0]);
            float v = a[1] - floorf(a[1]);
            float fx = u * tex->w - 0.5f;
            float fy = v * tex->h - 0.5f;
            int x0 = (int)floorf(fx), y0 = (int)floorf(fy);
            float tx = fx - x0, ty = fy - y0;
            float acc[4] = {0, 0, 0, 0};
            for (int j = 0; j < 2; j++) {
                for (int i = 0; i < 2; i++) {
                    int sx = ((x0 + i) % tex->w + tex->w) % tex->w;
                    int sy = ((y0 + j) % tex->h + tex->h) % tex->h;
                    uint32_t px = tex->px[sy * tex->w + sx];
                    float w = (i ? tx : 1.0f - tx) * (j ? ty : 1.0f - ty);
                    acc[0] += w * ((px >> 16) & 0xff) / 255.0f;
                    acc[1] += w * ((px >> 8) & 0xff) / 255.0f;
                    acc[2] += w * (px & 0xff) / 255.0f;
                    acc[3] += w * ((px >> 24) & 0xff) / 255.0f;
                }
            }
            memcpy(d, acc, sizeof(acc));
            break;
        }
        case AOP_LERP:
            for (int k = 0; k < 4; k++) d[k] = a[k] + (b[k] - a[k]) * in->imm[0];
            break;
        case AOP_POW:
            d[0] = powf(a[0] < 0 ? 0 : a[0], in->imm[0]);
            d[1] = d[2] = d[3] = d[0];
            break;
        case AOP_MAX:
            for (int k = 0; k < 4; k++) d[k] = a[k] > b[k] ? a[k] : b[k];
            break;
        case AOP_MIN:
            for (int k = 0; k < 4; k++) d[k] = a[k] < b[k] ? a[k] : b[k];
            break;
        case AOP_BCW:
            d[0] = a[0]; d[1] = a[1]; d[2] = a[2]; d[3] = b[0];
            break;
        case AOP_SUB:
            for (int k = 0; k < 4; k++) d[k] = a[k] - b[k];
            break;
        case AOP_IF: {
            if (!skipping) {
                int target = find_else(p, pc + 1);
                if (regs[in->a & 15][0] == 0.0f) {
                    if (target < 0) pc = (-target - 2);      /* 有 ELSE：跳到 ELSE 之后的下一条 */
                    else pc = target;                        /* 没有 ELSE：跳到 ENDIF */
                }
            }
            break;
        }
        case AOP_ELSE: {
            /* 走到 ELSE 说明 then 分支执行完，跳到本层 ENDIF（嵌套按深度配平） */
            int depth = 0;
            for (int i = pc + 1; i < p->n; i++) {
                int op = p->code[i].op;
                if (op == AOP_IF) depth++;
                else if (op == AOP_ENDIF) {
                    if (depth == 0) { pc = i; break; }
                    depth--;
                }
            }
            break;
        }
        case AOP_ENDIF:
            break;
        case AOP_KIL:
            if (a[0] <= 0.0f) ((aprog *)p)->skip = 1;
            break;
        case AOP_CMP:
            d[0] = d[1] = d[2] = d[3] = (a[0] < b[0]) ? 1.0f : 0.0f;
            break;
        case AOP_NEG:
            for (int k = 0; k < 4; k++) d[k] = -a[k];
            break;
        case AOP_INS:          /* 只写一个分量，其余分量保留 dst 原值 */
            d[(int)in->imm[0] & 3] = a[(int)in->imm[1] & 3];
            break;
        case AOP_SIN:
            for (int k = 0; k < 4; k++) d[k] = sinf(a[k]);
            break;
        case AOP_COS:
            for (int k = 0; k < 4; k++) d[k] = cosf(a[k]);
            break;
        case AOP_ABS:
            for (int k = 0; k < 4; k++) d[k] = fabsf(a[k]);
            break;
        case AOP_FLOOR:
            for (int k = 0; k < 4; k++) d[k] = floorf(a[k]);
            break;
        case AOP_FRAC:
            for (int k = 0; k < 4; k++) { float f = floorf(a[k]); d[k] = a[k] - f; }
            break;
        case AOP_NOP:
            break;
        case AOP_SQRT:
            for (int k = 0; k < 4; k++) d[k] = sqrtf(a[k] < 0 ? 0 : a[k]);
            break;
        case AOP_SWZ:
            for (int k = 0; k < 4; k++) d[k] = a[(int)in->imm[k] & 3];
            break;
        case AOP_MAT4: {
            float t[4];
            for (int row = 0; row < 4; row++)
                t[row] = p->mat[row] * a[0] + p->mat[4 + row] * a[1] +
                         p->mat[8 + row] * a[2] + p->mat[12 + row] * a[3];
            memcpy(d, t, sizeof(t));
            break;
        }
        default:
            break;
        }
    }
    return 0;
}

static aprog g_vprog, g_fprog;
static int g_prog_ready;

static void build_programs(void)
{
    if (g_prog_ready) return;
    /* 顶点：r0 clip / r1 法线 / r2 世界坐标 / r3 uv / r4 光方向 / r5 基色
     * r13 = 0.75、r14 = 0.30 由管线每次绘制写入；输出 r8 uv、r9 法线、r10 颜色。 */
    aprog *v = &g_vprog;
    v->n = 0;
    v->name = "aurora3d.basic.vs";
    a3d_prog_imm(v, AOP_IMM, 12, 0, 0, 0, 0, 0);
    a3d_prog_push(v, AOP_NRM, 6, 2, 0, 0);
    a3d_prog_push(v, AOP_DP3, 7, 6, 13, 0);
    a3d_prog_push(v, AOP_MAX, 7, 7, 12, 0);
    a3d_prog_push(v, AOP_MAD, 7, 7, 15, 14);
    a3d_prog_push(v, AOP_MUL, 10, 4, 7, 0);
    a3d_prog_push(v, AOP_MOV, 8, 3, 0, 0);
    a3d_prog_push(v, AOP_MOV, 9, 6, 0, 0);
    a3d_prog_push(v, AOP_END, 0, 0, 0, 0);

    /* 片元：r0 uv / r1 法线 / r2 视线 / r3 顶点色，输出 r15。 */
    aprog *f = &g_fprog;
    f->n = 0;
    f->name = "aurora3d.basic.fs";
    a3d_prog_push(f, AOP_SAMPLE, 4, 0, 0, 0);
    a3d_prog_push(f, AOP_MUL, 5, 4, 3, 0);
    a3d_prog_push(f, AOP_MOV, 15, 5, 0, 0);
    a3d_prog_push(f, AOP_END, 0, 0, 0, 0);
    g_prog_ready = 1;
}

const aprog *a3d_default_vertex(void)
{
    build_programs();
    return &g_vprog;
}

const aprog *a3d_default_fragment(void)
{
    build_programs();
    return &g_fprog;
}

/* ---------------- 矩阵 ---------------- */

void a3d_mat_identity(amat4 *m)
{
    memset(m->m, 0, sizeof(m->m));
    m->m[0] = m->m[5] = m->m[10] = m->m[15] = 1.0f;
}

void a3d_mat_mul(amat4 *out, const amat4 *a, const amat4 *b)
{
    amat4 t;
    for (int col = 0; col < 4; col++) {
        for (int row = 0; row < 4; row++) {
            float s = 0;
            for (int k = 0; k < 4; k++) s += a->m[k * 4 + row] * b->m[col * 4 + k];
            t.m[col * 4 + row] = s;
        }
    }
    *out = t;
}

void a3d_mat_perspective(amat4 *m, float fovy_deg, float aspect, float zn, float zf)
{
    a3d_mat_identity(m);
    float f = 1.0f / tanf(fovy_deg * A3D_PI / 360.0f);
    m->m[0] = f / (aspect <= 0 ? 1.0f : aspect);
    m->m[5] = f;
    m->m[10] = (zf + zn) / (zn - zf);
    m->m[11] = -1.0f;
    m->m[14] = (2.0f * zf * zn) / (zn - zf);
    m->m[15] = 0.0f;
}

void a3d_mat_lookat(amat4 *m, const float eye[3], const float at[3], const float up[3])
{
    float f[3] = {at[0] - eye[0], at[1] - eye[1], at[2] - eye[2]};
    float fl = sqrtf(f[0] * f[0] + f[1] * f[1] + f[2] * f[2]);
    if (fl < 1e-8f) fl = 1e-8f;
    f[0] /= fl; f[1] /= fl; f[2] /= fl;
    float s[3] = {f[1] * up[2] - f[2] * up[1], f[2] * up[0] - f[0] * up[2], f[0] * up[1] - f[1] * up[0]};
    float sl = sqrtf(s[0] * s[0] + s[1] * s[1] + s[2] * s[2]);
    if (sl < 1e-8f) sl = 1e-8f;
    s[0] /= sl; s[1] /= sl; s[2] /= sl;
    float u[3] = {s[1] * f[2] - s[2] * f[1], s[2] * f[0] - s[0] * f[2], s[0] * f[1] - s[1] * f[0]};
    a3d_mat_identity(m);
    m->m[0] = s[0]; m->m[4] = s[1]; m->m[8] = s[2];
    m->m[1] = u[0]; m->m[5] = u[1]; m->m[9] = u[2];
    m->m[2] = -f[0]; m->m[6] = -f[1]; m->m[10] = -f[2];
    m->m[12] = -(s[0] * eye[0] + s[1] * eye[1] + s[2] * eye[2]);
    m->m[13] = -(u[0] * eye[0] + u[1] * eye[1] + u[2] * eye[2]);
    m->m[14] = f[0] * eye[0] + f[1] * eye[1] + f[2] * eye[2];
}

void a3d_mat_translate(amat4 *m, float x, float y, float z)
{
    a3d_mat_identity(m);
    m->m[12] = x; m->m[13] = y; m->m[14] = z;
}

void a3d_mat_scale(amat4 *m, float x, float y, float z)
{
    a3d_mat_identity(m);
    m->m[0] = x; m->m[5] = y; m->m[10] = z;
}

void a3d_mat_rotate(amat4 *m, float ax, float ay, float az, float deg)
{
    float r = deg * A3D_PI / 180.0f;
    float cx = cosf(ax * r), sx = sinf(ax * r);
    float cy = cosf(ay * r), sy = sinf(ay * r);
    float cz = cosf(az * r), sz = sinf(az * r);
    amat4 mx, my, mz, t;
    a3d_mat_identity(&mx); mx.m[5] = cx; mx.m[6] = sx; mx.m[9] = -sx; mx.m[10] = cx;
    a3d_mat_identity(&my); my.m[0] = cy; my.m[2] = -sy; my.m[8] = sy; my.m[10] = cy;
    a3d_mat_identity(&mz); mz.m[0] = cz; mz.m[1] = sz; mz.m[4] = -sz; mz.m[5] = cz;
    a3d_mat_mul(&t, &mz, &my);
    a3d_mat_mul(m, &t, &mx);
}

/* ---------------- 管线 ---------------- */

struct a3d_ctx {
    asurf *fb;
    int w, h;
    float *depth;
    amat4 mvp;
    const aprog *vs, *fs;
    const atex *tex;
    float light[3];
    float ambient;
    uint32_t light_color;
    int blend, cull;
    long tris, pixels;
};

a3d_ctx *a3d_new(asurf *fb, int w, int h)
{
    a3d_ctx *c = calloc(1, sizeof(*c));
    if (!c) return NULL;
    c->fb = fb;
    c->w = w;
    c->h = h;
    c->depth = malloc(sizeof(float) * (size_t)w * (size_t)h);
    if (!c->depth) {
        free(c);
        return NULL;
    }
    for (long i = 0; i < (long)w * h; i++) c->depth[i] = 1.0f;
    a3d_mat_identity(&c->mvp);
    c->vs = a3d_default_vertex();
    c->fs = a3d_default_fragment();
    c->light[0] = -0.4f; c->light[1] = 0.7f; c->light[2] = 0.6f;
    c->ambient = 0.30f;
    c->light_color = 0xffffffff;
    c->blend = 0;
    c->cull = 1;
    return c;
}

void a3d_free(a3d_ctx *c)
{
    if (!c) return;
    free(c->depth);
    free(c);
}

void a3d_clear(a3d_ctx *c, uint32_t color, float depth)
{
    if (!c) return;
    if (c->fb) a_clear(c->fb, color);
    for (long i = 0; i < (long)c->w * c->h; i++) c->depth[i] = depth;
}

void a3d_set_programs(a3d_ctx *c, const aprog *vert, const aprog *frag)
{
    if (!c) return;
    if (vert) c->vs = vert;
    if (frag) c->fs = frag;
}

void a3d_set_mvp(a3d_ctx *c, const amat4 *mvp) { if (c && mvp) c->mvp = *mvp; }
void a3d_set_texture(a3d_ctx *c, const atex *t) { if (c) c->tex = t; }
void a3d_set_blend(a3d_ctx *c, int enabled) { if (c) c->blend = enabled; }
void a3d_set_cull(a3d_ctx *c, int on) { if (c) c->cull = on; }

void a3d_set_light(a3d_ctx *c, const float dir[3], float ambient, uint32_t color)
{
    if (!c) return;
    float len = sqrtf(dir[0] * dir[0] + dir[1] * dir[1] + dir[2] * dir[2]);
    if (len < 1e-8f) len = 1e-8f;
    c->light[0] = dir[0] / len;
    c->light[1] = dir[1] / len;
    c->light[2] = dir[2] / len;
    c->ambient = ambient;
    c->light_color = color;
}

long a3d_pixels(a3d_ctx *c) { return c ? c->pixels : 0; }

/* 裁剪空间顶点 + 4 个插值量（uv2 / nrm3 / col4 压成 9 个 float） */
#define VARY 12

typedef struct {
    float clip[4];
    float vary[VARY];
} cvert;

static void clip_lerp(cvert *out, const cvert *a, const cvert *b, float t, int nvary)
{
    for (int k = 0; k < 4; k++) out->clip[k] = a->clip[k] + (b->clip[k] - a->clip[k]) * t;
    for (int k = 0; k < nvary; k++) out->vary[k] = a->vary[k] + (b->vary[k] - a->vary[k]) * t;
}

/* 对一个平面裁剪：inside 判定 + 插值，最多输出 8 个顶点。 */
static int clip_plane(const cvert *in, int n, cvert *out, int plane, int nvary)
{
    int m = 0;
    for (int i = 0; i < n; i++) {
        const cvert *a = &in[i];
        const cvert *b = &in[(i + 1) % n];
        float da, db;
        switch (plane) {
        case 0: da = a->clip[3] + a->clip[2]; db = b->clip[3] + b->clip[2]; break; /* near */
        case 1: da = a->clip[3] - a->clip[2]; db = b->clip[3] - b->clip[2]; break; /* far */
        case 2: da = a->clip[3] + a->clip[0]; db = b->clip[3] + b->clip[0]; break; /* left */
        case 3: da = a->clip[3] - a->clip[0]; db = b->clip[3] - b->clip[0]; break; /* right */
        case 4: da = a->clip[3] + a->clip[1]; db = b->clip[3] + b->clip[1]; break; /* bottom */
        default: da = a->clip[3] - a->clip[1]; db = b->clip[3] - b->clip[1]; break;      /* top */
        }
        int ina = da >= 0.0f, inb = db >= 0.0f;
        if (ina) out[m++] = *a;
        if (ina != inb) {
            float t = da / (da - db);
            clip_lerp(&out[m], a, b, t, nvary);
            m++;
        }
        if (m >= 8) break;
    }
    return m;
}

/* 屏幕上的一点：属性已乘 1/w，深度为 ndc 线性值。 */
typedef struct {
    float x, y, z, iw;
    float vary[VARY];
} svert;

static void shade_pixel(a3d_ctx *c, int px, int py, const svert *v0, const svert *v1, const svert *v2,
                        float l0, float l1, float l2)
{
    float iw = l0 * v0->iw + l1 * v1->iw + l2 * v2->iw;
    if (iw < 1e-12f) return;
    float inv = 1.0f / iw;
    float uv[2], nrm[3], col[4];
    for (int k = 0; k < 2; k++)
        uv[k] = (l0 * v0->vary[k] * v0->iw + l1 * v1->vary[k] * v1->iw + l2 * v2->vary[k] * v2->iw) * inv;
    for (int k = 0; k < 3; k++) {
        int o = 2 + k;
        nrm[k] = (l0 * v0->vary[o] * v0->iw + l1 * v1->vary[o] * v1->iw + l2 * v2->vary[o] * v2->iw) * inv;
    }
    for (int k = 0; k < 4; k++) {
        int o = 5 + k;
        col[k] = (l0 * v0->vary[o] * v0->iw + l1 * v1->vary[o] * v1->iw + l2 * v2->vary[o] * v2->iw) * inv;
    }
    float regs[16][4];
    memset(regs, 0, sizeof(regs));
    regs[0][0] = uv[0]; regs[0][1] = uv[1];
    memcpy(regs[1], nrm, sizeof(nrm));
    memcpy(regs[3], col, sizeof(col));
    a3d_prog_run(c->fs, regs, c->tex);
    if (c->fs && c->fs->skip) return;          /* KIL / discard */
    float r = regs[15][0], g = regs[15][1], b = regs[15][2], a = regs[15][3];
    if (r < 0.0f) r = 0.0f;
    if (r > 1.0f) r = 1.0f;
    if (g < 0.0f) g = 0.0f;
    if (g > 1.0f) g = 1.0f;
    if (b < 0.0f) b = 0.0f;
    if (b > 1.0f) b = 1.0f;
    if (a < 0.0f) a = 0.0f;
    if (a > 1.0f) a = 1.0f;
    uint32_t *dst = &c->fb->px[(size_t)py * c->fb->stride + px];
    if (c->blend && a < 0.999f) {
        acolor d = ac(*dst);
        float ia = 1.0f - a;
        acolor o;
        o.r = (uint8_t)(r * 255.0f * a + d.r * ia);
        o.g = (uint8_t)(g * 255.0f * a + d.g * ia);
        o.b = (uint8_t)(b * 255.0f * a + d.b * ia);
        o.a = 0xff;
        *dst = argb(o);
    } else {
        acolor o;
        o.r = (uint8_t)(r * 255.0f);
        o.g = (uint8_t)(g * 255.0f);
        o.b = (uint8_t)(b * 255.0f);
        o.a = 0xff;
        *dst = argb(o);
    }
    c->pixels++;
}

static void raster_tri(a3d_ctx *c, const svert *v0, const svert *v1, const svert *v2)
{
    float area = (v1->x - v0->x) * (v2->y - v0->y) - (v2->x - v0->x) * (v1->y - v0->y);
    if (fabsf(area) < 1e-6f) return;
    if (c->cull && area < 0) return;          /* 逆时针为正面 */
    int minx = (int)floorf(fminf(v0->x, fminf(v1->x, v2->x)));
    int maxx = (int)ceilf(fmaxf(v0->x, fmaxf(v1->x, v2->x)));
    int miny = (int)floorf(fminf(v0->y, fminf(v1->y, v2->y)));
    int maxy = (int)ceilf(fmaxf(v0->y, fmaxf(v1->y, v2->y)));
    if (minx < 0) minx = 0;
    if (miny < 0) miny = 0;
    if (maxx > c->w - 1) maxx = c->w - 1;
    if (maxy > c->h - 1) maxy = c->h - 1;
    float inv_area = 1.0f / area;
    for (int y = miny; y <= maxy; y++) {
        for (int x = minx; x <= maxx; x++) {
            float px = x + 0.5f, py = y + 0.5f;
            float w0 = ((v2->x - v1->x) * (py - v1->y) - (v2->y - v1->y) * (px - v1->x)) * inv_area;
            float w1 = ((v0->x - v2->x) * (py - v2->y) - (v0->y - v2->y) * (px - v2->x)) * inv_area;
            float w2 = 1.0f - w0 - w1;
            if (w0 < 0 || w1 < 0 || w2 < 0) continue;
            float z = w0 * v0->z + w1 * v1->z + w2 * v2->z;
            if (z < 0 || z > 1) continue;
            float *d = &c->depth[(size_t)y * c->w + x];
            if (z >= *d) continue;
            *d = z;
            shade_pixel(c, x, y, v0, v1, v2, w0, w1, w2);
        }
    }
}

long a3d_draw_triangles(a3d_ctx *c, const a3d_vertex *verts, int count)
{
    if (!c || !verts || count < 3) return 0;
    long drawn = 0;
    for (int t = 0; t + 2 < count; t += 3) {
        cvert poly[3], clipped[16];
        for (int k = 0; k < 3; k++) {
            const a3d_vertex *v = &verts[t + k];
            float regs[16][4];
            memset(regs, 0, sizeof(regs));
            /* r0 = clip（C 先做 MVP，避免 VM 里塞矩阵） */
            const float *p = v->pos;
            regs[0][0] = c->mvp.m[0] * p[0] + c->mvp.m[4] * p[1] + c->mvp.m[8] * p[2] + c->mvp.m[12] * p[3];
            regs[0][1] = c->mvp.m[1] * p[0] + c->mvp.m[5] * p[1] + c->mvp.m[9] * p[2] + c->mvp.m[13] * p[3];
            regs[0][2] = c->mvp.m[2] * p[0] + c->mvp.m[6] * p[1] + c->mvp.m[10] * p[2] + c->mvp.m[14] * p[3];
            regs[0][3] = c->mvp.m[3] * p[0] + c->mvp.m[7] * p[1] + c->mvp.m[11] * p[2] + c->mvp.m[15] * p[3];
            memcpy(regs[1], v->pos, sizeof(float) * 3);
            memcpy(regs[2], v->nrm, sizeof(v->nrm));
            regs[3][0] = v->uv[0]; regs[3][1] = v->uv[1];
            memcpy(regs[4], v->col, sizeof(v->col));
            regs[13][0] = c->light[0]; regs[13][1] = c->light[1]; regs[13][2] = c->light[2];
            regs[14][0] = regs[14][1] = regs[14][2] = c->ambient;
            regs[15][0] = regs[15][1] = regs[15][2] = 1.0f - c->ambient;
            /* 编译出来的程序用 AOP_MAT4 自己算裁剪坐标，矩阵在绘制时灌进去 */
            memcpy(((aprog *)c->vs)->mat, c->mvp.m, sizeof(c->mvp.m));
            a3d_prog_run(c->vs, regs, c->tex);
            memcpy(poly[k].clip, regs[0], sizeof(poly[k].clip));
            poly[k].vary[0] = regs[8][0];
            poly[k].vary[1] = regs[8][1];
            memcpy(&poly[k].vary[2], regs[9], sizeof(float) * 3);
            memcpy(&poly[k].vary[5], regs[10], sizeof(float) * 4);
        }

        int n = 3;
        cvert buf[16];
        memcpy(buf, poly, sizeof(cvert) * 3);
        int ok = 1;
        for (int plane = 0; plane < 6 && ok; plane++) {
            n = clip_plane(buf, n, clipped, plane, VARY);
            if (n < 3) ok = 0;
            else memcpy(buf, clipped, sizeof(cvert) * (size_t)n);
        }
        if (!ok) continue;

        svert sv[16];
        int valid = 1;
        for (int i = 0; i < n; i++) {
            float w = buf[i].clip[3];
            if (w < 1e-6f) { valid = 0; break; }
            float iw = 1.0f / w;
            sv[i].x = (buf[i].clip[0] * iw * 0.5f + 0.5f) * c->w;
            sv[i].y = (0.5f - buf[i].clip[1] * iw * 0.5f) * c->h;
            sv[i].z = buf[i].clip[2] * iw * 0.5f + 0.5f;
            sv[i].iw = iw;
            for (int k = 0; k < VARY; k++) sv[i].vary[k] = buf[i].vary[k];
        }
        if (!valid) continue;

        for (int i = 1; i + 1 < n; i++) {
            raster_tri(c, &sv[0], &sv[i], &sv[i + 1]);
            drawn++;
        }
    }
    c->tris += drawn;
    return drawn;
}

/* ---------------- virgl-lite v2 ----------------
 * virtio-gpu 的 3D 队列是一条 dword 流，命令头 = (dword 长度 << 16) | 命令号。
 * v2 补齐了三件事：真顶点缓冲（含索引绘制）、着色器对象（TGSI 文本）、
 * 资源到纹理的自动绑定。命令体布局随命令给出。 */
enum {
    VC_CREATE_OBJECT = 0x01,
    VC_BIND_OBJECT = 0x02,
    VC_DESTROY_OBJECT = 0x03,
    VC_DRAW_VBO = 0x06,
    VC_CLEAR = 0x07,
    VC_SET_VIEWPORT = 0x08,
    VC_SET_FRAMEBUFFER = 0x09,
    VC_SET_VERTEX_BUFFERS = 0x0a,
    VC_SET_INDEX_BUFFER = 0x0b,
    VC_SET_TEXTURE_RESOURCE = 0x0c,
    VC_RESOURCE_COPY_REGION = 0x0d,
    VC_BLIT = 0x0e,
    VC_SET_MVP = 0x0f
};

typedef struct {
    int kind;                 /* 0 空 1 顶点 2 片元 */
    char src[1024];
} vobj;

typedef struct {
    vobj obj[8];
    int bound_vs, bound_fs;
    uint64_t vb_addr;
    int vb_n, vb_stride;
    uint64_t ib_addr;
    int ib_n, ib_32;
    uint64_t tex_addr;
    int tex_w, tex_h;
    uint32_t *tex_px;
    aprog vs, fs;
    int prog_ready;
    float mvp[16];
    int mvp_set;
} vstate;

static vstate g_vs_state;

static void virgl_upload_texture(vstate *st, a3d_ctx *c, a3d_map_fn map, void *user)
{
    if (!st->tex_addr || st->tex_w <= 0 || st->tex_h <= 0) return;
    size_t n = (size_t)st->tex_w * st->tex_h * 4;
    const uint8_t *src = map ? (const uint8_t *)map(user, st->tex_addr, n) : NULL;
    if (!src) return;
    uint32_t *px = realloc(st->tex_px, n);
    if (!px) return;
    st->tex_px = px;
    for (size_t i = 0; i < n / 4; i++)
        px[i] = 0xff000000u | ((uint32_t)src[i * 4] << 16) |
                ((uint32_t)src[i * 4 + 1] << 8) | src[i * 4 + 2];
    static atex t;
    t.w = st->tex_w;
    t.h = st->tex_h;
    t.px = px;
    a3d_set_texture(c, &t);
}

static void virgl_compile(vstate *st, a3d_ctx *c)
{
    if (st->bound_vs > 0 && st->obj[st->bound_vs].kind == 1) {
        if (agsl_compile_tgsi(st->obj[st->bound_vs].src, 0, &st->vs) == 0)
            a3d_set_programs(c, &st->vs, NULL);
    }
    if (st->bound_fs > 0 && st->obj[st->bound_fs].kind == 2) {
        if (agsl_compile_tgsi(st->obj[st->bound_fs].src, 1, &st->fs) == 0)
            a3d_set_programs(c, NULL, &st->fs);
    }
}

int a3d_virgl_exec2(a3d_ctx *c, const uint32_t *cmd, int dwords,
                    a3d_map_fn map, void *user, int *unsupported)
{
    if (!c || !cmd) return 0;
    vstate *st = &g_vs_state;
    int i = 0, handled = 0, miss = 0;
    while (i < dwords) {
        uint32_t hdr = cmd[i];
        int len = (int)(hdr >> 16);
        int op = (int)(hdr & 0xff);
        if (len <= 0 || i + len > dwords) break;
        const uint32_t *b = cmd + i + 1;
        switch (op) {
        case VC_CLEAR:
            if (len >= 3) {
                uint32_t rgba = b[0];
                float z = (float)((int32_t)b[1]) / 2147483648.0f;
                uint8_t a = (uint8_t)((rgba >> 24) & 0xff);
                if (a == 0) a = 0xff;
                a3d_clear(c, (uint32_t)a << 24 | (rgba & 0xffffff), z);
            }
            handled++;
            break;
        case VC_CREATE_OBJECT: {
            if (len >= 3) {
                int h = (int)(b[0] & 7);
                int kind = (int)b[1];
                int bytes = (int)b[2];
                if (bytes > (len - 3) * 4) bytes = (len - 3) * 4;
                if (bytes > (int)sizeof(st->obj[0].src) - 1) bytes = (int)sizeof(st->obj[0].src) - 1;
                memcpy(st->obj[h].src, b + 3, (size_t)bytes);
                st->obj[h].src[bytes] = 0;
                st->obj[h].kind = kind;
            }
            handled++;
            break;
        }
        case VC_BIND_OBJECT: {
            if (len >= 2) {
                int h = (int)(b[0] & 7);
                if (st->obj[h].kind == 1) st->bound_vs = h;
                else if (st->obj[h].kind == 2) st->bound_fs = h;
                virgl_compile(st, c);
            }
            handled++;
            break;
        }
        case VC_DESTROY_OBJECT:
            if (len >= 2) st->obj[b[0] & 7].kind = 0;
            handled++;
            break;
        case VC_SET_VERTEX_BUFFERS:
            if (len >= 5) {
                uint64_t a;
                memcpy(&a, b, 8);
                st->vb_addr = a;
                st->vb_stride = (int)b[2];
                st->vb_n = (int)b[3];
            }
            handled++;
            break;
        case VC_SET_INDEX_BUFFER:
            if (len >= 5) {
                uint64_t a;
                memcpy(&a, b, 8);
                st->ib_addr = a;
                st->ib_n = (int)b[2];
                st->ib_32 = (int)b[3];
            }
            handled++;
            break;
        case VC_SET_TEXTURE_RESOURCE:
            if (len >= 5) {
                uint64_t a;
                memcpy(&a, b, 8);
                st->tex_addr = a;
                st->tex_w = (int)b[2];
                st->tex_h = (int)b[3];
                virgl_upload_texture(st, c, map, user);
            }
            handled++;
            break;
        case VC_SET_MVP:
            if (len >= 17) {
                memcpy(st->mvp, b, 64);
                amat4 m;
                memcpy(m.m, st->mvp, sizeof(m.m));
                a3d_set_mvp(c, &m);
                st->mvp_set = 1;
            }
            handled++;
            break;
        case VC_SET_FRAMEBUFFER:
        case VC_SET_VIEWPORT:
            handled++;
            break;
        case VC_DRAW_VBO: {
            /* b[0]=mode b[1]=start b[2]=count b[3]=flags(bit0 索引) */
            int start = len >= 3 ? (int)b[1] : 0;
            int count = len >= 3 ? (int)b[2] : st->vb_n;
            int indexed = len >= 4 ? (int)(b[3] & 1) : 0;
            if (count <= 0) count = indexed ? st->ib_n : st->vb_n;
            int stride = st->vb_stride > 0 ? st->vb_stride : 12;
            if (!map || !st->vb_addr || count < 3 || count > 4096) {
                miss++;
                break;
            }
            size_t vbytes = (size_t)(start + count) * stride * sizeof(float);
            const float *vb = (const float *)map(user, st->vb_addr, vbytes);
            if (!vb) { miss++; break; }
            const uint16_t *ib16 = NULL;
            const uint32_t *ib32 = NULL;
            if (indexed && st->ib_addr && st->ib_n > 0) {
                size_t ibytes = (size_t)st->ib_n * (st->ib_32 ? 4 : 2);
                const void *ib = map(user, st->ib_addr, ibytes);
                if (ib) {
                    if (st->ib_32) ib32 = (const uint32_t *)ib;
                    else ib16 = (const uint16_t *)ib;
                }
            }
            int tri_n = indexed ? st->ib_n : count;
            if (tri_n < 3 || tri_n > 65536) { miss++; break; }
            a3d_vertex *out = calloc((size_t)tri_n, sizeof(a3d_vertex));
            if (!out) { miss++; break; }
            int ok = 1;
            for (int k = 0; k < tri_n; k++) {
                int idx = indexed ? (ib32 ? (int)ib32[k] : ib16 ? (int)ib16[k] : -1)
                                  : start + k;
                if (idx < 0 || idx >= start + count) { ok = 0; break; }
                const float *f = vb + (size_t)idx * stride;
                out[k].pos[0] = f[0]; out[k].pos[1] = f[1]; out[k].pos[2] = f[2]; out[k].pos[3] = 1.0f;
                out[k].nrm[0] = f[3]; out[k].nrm[1] = f[4]; out[k].nrm[2] = f[5];
                out[k].uv[0] = f[6]; out[k].uv[1] = f[7];
                out[k].col[0] = f[8]; out[k].col[1] = f[9];
                out[k].col[2] = f[10]; out[k].col[3] = f[11];
            }
            if (ok) a3d_draw_triangles(c, out, tri_n);
            else miss++;
            free(out);
            handled++;
            break;
        }
        case VC_BLIT:
        case VC_RESOURCE_COPY_REGION:
            miss++;
            break;
        default:
            miss++;
            break;
        }
        i += len;
    }
    if (unsupported) *unsupported = miss;
    return handled;
}

int a3d_virgl_exec(a3d_ctx *c, const uint32_t *cmd, int dwords, int *unsupported)
{
    return a3d_virgl_exec2(c, cmd, dwords, NULL, NULL, unsupported);
}
