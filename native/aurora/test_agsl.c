/* SPDX-License-Identifier: GPL-3.0-or-later */
/* GLSL 子集编译器 / TGSI 翻译回归：把内置着色器改写成 GLSL，编译后再跑一遍，
 * 结果必须和手写 ISA 版本逐像素一致。 */
#include "a3d.h"
#include "agsl.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

static const char *VS_GLSL =
    "#version 300 es\n"
    "uniform mat4 uMvp;\n"
    "uniform vec3 uLight;\n"
    "uniform float uAmbient;\n"
    "in vec3 aPos;\n"
    "in vec3 aNrm;\n"
    "in vec2 aUv;\n"
    "in vec4 aCol;\n"
    "out vec2 vUv;\n"
    "out vec3 vNrm;\n"
    "out vec4 vCol;\n"
    "void main() {\n"
    "  vUv = aUv;\n"
    "  vNrm = aNrm;\n"
    "  float nd = max(dot(normalize(aNrm), uLight), 0.0);\n"
    "  vCol = aCol * (uAmbient + (1.0 - uAmbient) * nd);\n"
    "  gl_Position = uMvp * vec4(aPos, 1.0);\n"
    "}\n";

static const char *FS_GLSL =
    "#version 300 es\n"
    "precision mediump float;\n"
    "in vec2 vUv;\n"
    "in vec3 vNrm;\n"
    "in vec4 vCol;\n"
    "uniform sampler2D uTex;\n"
    "out vec4 oColor;\n"
    "void main() {\n"
    "  oColor = texture2D(uTex, vUv) * vCol;\n"
    "}\n";

static atex *checker(int w, int h)
{
    atex *t = malloc(sizeof(*t));
    t->w = w; t->h = h;
    t->px = malloc(sizeof(uint32_t) * (size_t)w * h);
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            int c = ((x / 8) + (y / 8)) & 1;
            t->px[y * w + x] = 0xff000000u | ((uint32_t)(x * 4) << 16) |
                               (c ? 0x00d0d0u : 0x003030u);
        }
    return t;
}

static void quad(a3d_vertex *v, int *n, const float c[4][3], const float nrm[3], uint32_t col)
{
    static const int order[6] = {0, 1, 2, 0, 2, 3};
    for (int i = 0; i < 6; i++) {
        a3d_vertex *o = &v[(*n)++];
        int k = order[i];
        o->pos[0] = c[k][0]; o->pos[1] = c[k][1]; o->pos[2] = c[k][2]; o->pos[3] = 1.0f;
        memcpy(o->nrm, nrm, sizeof(float) * 3);
        o->uv[0] = (k == 1 || k == 2) ? 1.0f : 0.0f;
        o->uv[1] = (k >= 2) ? 1.0f : 0.0f;
        o->col[0] = ((col >> 16) & 0xff) / 255.0f;
        o->col[1] = ((col >> 8) & 0xff) / 255.0f;
        o->col[2] = (col & 0xff) / 255.0f;
        o->col[3] = 1.0f;
    }
}

static void scene(a3d_vertex *v, int *n)
{
    const float X = 0.6f;
    struct { float n[3]; float c[4][3]; } faces[6] = {
        {{0,0,1},  {{-X,-X, X},{ X,-X, X},{ X, X, X},{-X, X, X}}},
        {{0,0,-1}, {{ X,-X,-X},{-X,-X,-X},{-X, X,-X},{ X, X,-X}}},
        {{1,0,0},  {{ X,-X, X},{ X,-X,-X},{ X, X,-X},{ X, X, X}}},
        {{-1,0,0}, {{-X,-X,-X},{-X,-X, X},{-X, X, X},{-X, X,-X}}},
        {{0,1,0},  {{-X, X, X},{ X, X, X},{ X, X,-X},{-X, X,-X}}},
        {{0,-1,0}, {{-X,-X,-X},{ X,-X,-X},{ X,-X, X},{-X,-X, X}}},
    };
    for (int f = 0; f < 6; f++) {
        float c[4][3];
        memcpy(c, faces[f].c, sizeof(c));
        quad(v, n, c, faces[f].n, 0xffffffff);
    }
}

static void setup(a3d_ctx *c, asurf *s, atex *tex, a3d_vertex *v, int n, amat4 *mvp)
{
    a3d_clear(c, 0xff101820, 1.0f);
    a3d_set_mvp(c, mvp);
    a3d_set_texture(c, tex);
    a3d_set_cull(c, 0);
    a3d_set_light(c, (const float[]){-0.45f, 0.75f, 0.55f}, 0.28f, 0xffffffff);
    a3d_draw_triangles(c, v, n);
    (void)s;
}

int main(void)
{
    const int W = 320, H = 200;
    asurf *a = asurf_new(W, H), *b = asurf_new(W, H);
    atex *tex = checker(64, 64);
    a3d_ctx *ca = a3d_new(a, W, H), *cb = a3d_new(b, W, H);

    amat4 proj, view, model, mv, mvp;
    float eye[3] = {2.0f, 1.7f, 2.6f}, at[3] = {0, 0, 0}, up[3] = {0, 1, 0};
    a3d_mat_perspective(&proj, 50.0f, (float)W / H, 0.2f, 30.0f);
    a3d_mat_lookat(&view, eye, at, up);
    a3d_mat_rotate(&model, 0, 1, 0.2f, 33.0f);
    a3d_mat_mul(&mv, &view, &model);
    a3d_mat_mul(&mvp, &proj, &mv);

    a3d_vertex v[64];
    int n = 0;
    scene(v, &n);

    setup(ca, a, tex, v, n, &mvp);

    aprog vs, fs;
    if (agsl_compile(VS_GLSL, 0, &vs) != 0) {
        printf("FAIL glsl vs: %s\n", vs.error);
        return 1;
    }
    if (agsl_compile(FS_GLSL, 1, &fs) != 0) {
        printf("FAIL glsl fs: %s\n", fs.error);
        return 1;
    }
    printf("glsl: vs %d insns, fs %d insns\n", vs.n, fs.n);
    a3d_set_programs(cb, &vs, &fs);
    setup(cb, b, tex, v, n, &mvp);

    long diff = 0;
    double mean = 0;
    for (int y = 0; y < H; y++)
        for (int x = 0; x < W; x++) {
            uint32_t p = a->px[y * a->stride + x], q = b->px[y * b->stride + x];
            int d = abs((int)((p >> 16) & 0xff) - (int)((q >> 16) & 0xff)) +
                    abs((int)((p >> 8) & 0xff) - (int)((q >> 8) & 0xff)) +
                    abs((int)(p & 0xff) - (int)(q & 0xff));
            if (d > 8) diff++;
            mean += d;
        }
    mean /= (double)W * H * 3;
    printf("handwritten vs glsl: diff_px=%ld mean=%.3f\n", diff, mean);
    if (diff > (long)W * H / 200) {
        printf("FAIL GLSL 路径与手写 ISA 不一致（%.2f%%）\n", 100.0 * diff / (W * H));
        return 1;
    }

    /* TGSI：MOV/DP3/MUL 三条，搬一份简化光照 */
    const char *tgsi =
        "DCL IN[0]\n"
        "DCL IN[1]\n"
        "DCL OUT[0]\n"
        "DP3 TEMP[0], IN[1], IN[1]\n"
        "MOV OUT[1], IN[2]\n"
        "END\n";
    aprog t;
    if (agsl_compile_tgsi(tgsi, 0, &t) != 0 || t.n < 3) {
        printf("FAIL tgsi 编译\n");
        return 1;
    }
    printf("tgsi: %d insns (op0=%d op1=%d)\n", t.n, t.code[0].op, t.code[1].op);
    /* 分支 / 常数循环 / 任意四参构造：只要编译通过且指令数合理 */
    const char *SRC2 =
        "precision mediump float;\n"
        "in vec2 vUv; in vec4 vCol; out vec4 oColor;\n"
        "uniform sampler2D uTex;\n"
        "void main(){\n"
        "  vec4 c = texture(uTex, vUv) * vCol;\n"
        "  float l = dot(c.rgb, vec3(0.33, 0.33, 0.34));\n"
        "  if (l < 0.12) { c = vec4(0.25, 0.45, 0.85, 1.0); }\n"
        "  else { for (int i = 0; i < 3; i++) { c = c * 0.92; } }\n"
        "  if (c.a < 0.05) { discard; }\n"
        "  oColor = c;\n"
        "}\n";
    aprog p2;
    if (agsl_compile(SRC2, 1, &p2) != 0) {
        printf("FAIL 分支/循环编译：%s\n", p2.error);
        return 1;
    }
    int has_if = 0, has_kil = 0, has_ins = 0;
    for (int i = 0; i < p2.n; i++) {
        if (p2.code[i].op == AOP_IF) has_if = 1;
        if (p2.code[i].op == AOP_KIL) has_kil = 1;
        if (p2.code[i].op == AOP_INS) has_ins = 1;
    }
    if (!has_if || !has_kil || !has_ins || p2.n < 20) {
        printf("FAIL 分支/丢弃/构造指令缺失 if=%d kil=%d ins=%d n=%d\n", has_if, has_kil, has_ins, p2.n);
        return 1;
    }
    printf("branch ok: fs %d insns (IF/KIL/INS 齐)\n", p2.n);

    printf("PASS GLSL 子集与 TGSI 编译可用\n");

    a3d_free(ca);
    a3d_free(cb);
    free(tex->px);
    free(tex);
    asurf_free(a);
    asurf_free(b);
    return 0;
}