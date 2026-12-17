/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Aurora3D 回归：软件光栅 vs GPU(GLES3+GLSL) 同场景对比 + virgl-lite 命令解码。
 * 跑法：./a3d_test  （没有 EGL 的机器只跑软件部分，GPU 段标记 SKIP） */
#include "a3d.h"
#include "agl.h"
#include "agsl.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

static atex *checker(int w, int h)
{
    atex *t = malloc(sizeof(*t));
    t->w = w; t->h = h;
    t->px = malloc(sizeof(uint32_t) * (size_t)w * h);
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            int c = ((x / 8) + (y / 8)) & 1;
            t->px[y * w + x] = 0xff000000u | (c ? 0x00d0d0u : 0x003030u) |
                               ((uint32_t)(x * 255 / (w - 1)) << 16);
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

static int agpu_map_state;
static const void *test_map(void *user, uint64_t addr, uint64_t len)
{
    (void)len;
    if (addr == 0x1000) return user;                 /* 顶点缓冲 = quad 原始数据 */
    if (addr == 0x2000) { static uint16_t idx[6] = {0, 1, 2, 0, 2, 3}; return idx; }
    if (addr == 0x3000) {
        static uint8_t tex[8 * 8 * 4];
        static int init;
        if (!init) {
            for (int y = 0; y < 8; y++)
                for (int x = 0; x < 8; x++) {
                    uint8_t *q = tex + (y * 8 + x) * 4;
                    int on = ((x / 2) + (y / 2)) & 1;
                    q[0] = on ? 230 : 30; q[1] = on ? 60 : 30; q[2] = on ? 50 : 30; q[3] = 255;
                }
            init = 1;
        }
        return tex;
    }
    return NULL;
}

int main(void)
{
    const int W = 320, H = 200;
    asurf *sw = asurf_new(W, H);
    atex *tex = checker(64, 64);
    a3d_ctx *c = a3d_new(sw, W, H);

    amat4 proj, view, model, mv, mvp;
    float eye[3] = {2.0f, 1.7f, 2.6f}, at[3] = {0, 0, 0}, up[3] = {0, 1, 0};
    a3d_mat_perspective(&proj, 50.0f, (float)W / H, 0.2f, 30.0f);
    a3d_mat_lookat(&view, eye, at, up);
    a3d_mat_rotate(&model, 0, 1, 0.2f, 28.0f);
    a3d_mat_mul(&mv, &view, &model);
    a3d_mat_mul(&mvp, &proj, &mv);

    a3d_vertex v[64];
    int n = 0;
    scene(v, &n);

    a3d_clear(c, 0xff101820, 1.0f);
    a3d_set_mvp(c, &mvp);
    a3d_set_texture(c, tex);
    a3d_set_cull(c, 0);
    long tris = a3d_draw_triangles(c, v, n);
    printf("software: tris=%ld px=%ld\n", tris, a3d_pixels(c));
    if (tris < 10 || a3d_pixels(c) < 1000) {
        printf("FAIL software path rendered too little\n");
        return 1;
    }

    /* virgl-lite：CLEAR 命令必须真的清屏 */
    uint32_t cmds[4];
    cmds[0] = (3u << 16) | 0x07u;      /* 长度 3 dword，CLEAR */
    cmds[1] = 0xff204060u;
    cmds[2] = 0u;
    int miss = -1;
    a3d_virgl_exec(c, cmds, 3, &miss);
    uint32_t px0 = sw->px[0];
    if (px0 != 0xff204060u) {
        printf("FAIL virgl CLEAR: got %08x\n", px0);
        return 1;
    }
    printf("virgl-lite: CLEAR ok, unsupported=%d\n", miss);

    /* GPU 对比 */
    agpu *g = agpu_new(W, H);
    if (!agpu_ok(g)) {
        printf("GPU: SKIP (%s)\n", agpu_error(g));
    } else {
        asurf *gb = asurf_new(W, H);
        a3d_clear(c, 0xff101820, 1.0f);
        a3d_draw_triangles(c, v, n);
        agpu_clear(g, 0xff101820, 1.0f);
        agpu_draw(g, mvp.m, v, n, tex, NULL, NULL);
        if (agpu_read(g, gb) != 0) {
            printf("FAIL gpu readback\n");
            return 1;
        }
        long diff = 0;
        double mean = 0;
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                uint32_t a = sw->px[y * sw->stride + x], b = gb->px[y * gb->stride + x];
                int d = abs((int)((a >> 16) & 0xff) - (int)((b >> 16) & 0xff)) +
                        abs((int)((a >> 8) & 0xff) - (int)((b >> 8) & 0xff)) +
                        abs((int)(a & 0xff) - (int)(b & 0xff));
                if (d > 24) diff++;
                mean += d;
            }
        mean /= (double)W * H * 3;
        printf("gpu: %s diff_px=%ld mean=%.2f\n", agpu_renderer(g), diff, mean);
        /* 边缘采样规则不同：判据放在平均误差与差异面积上，两者都收得很紧。 */
        if (diff > (long)W * H * 8 / 100 || mean > 2.0) {
            printf("FAIL software/GPU disagree on %.2f%% pixels (mean %.2f)\n",
                   100.0 * diff / (W * H), mean);
            return 1;
        }
        /* 分支 + 循环 + 任意四参构造：同一份 GLSL，软件编译结果和 GPU 对比 */
        const char *FS_BRANCH =
            "#version 300 es\n"
            "precision mediump float;\n"
            "in vec2 vUv;\n"
            "in vec3 vNrm;\n"
            "in vec4 vCol;\n"
            "uniform sampler2D uTex;\n"
            "out vec4 oColor;\n"
            "void main() {\n"
            "  vec4 c = texture(uTex, vUv) * vCol;\n"
            "  float l = dot(c.rgb, vec3(0.33, 0.33, 0.34));\n"
            "  if (l < 0.12) {\n"
            "    c = vec4(0.25, 0.45, 0.85, 1.0);\n"
            "  } else {\n"
            "    for (int i = 0; i < 3; i++) {\n"
            "      c = c * 0.92;\n"
            "    }\n"
            "  }\n"
            "  oColor = c;\n"
            "}\n";
        aprog fsb;
        if (agsl_compile(FS_BRANCH, 1, &fsb) != 0) {
            printf("FAIL branch glsl: %s\n", fsb.error);
            return 1;
        }
        if (getenv("ISADUMP")) {
            printf("fsb n=%d err=%s\n", fsb.n, fsb.error);
            for (int i = 0; i < fsb.n; i++)
                printf("  %d op=%d dst=%d a=%d b=%d imm=%g,%g\n", i, fsb.code[i].op,
                       fsb.code[i].dst, fsb.code[i].a, fsb.code[i].b,
                       fsb.code[i].imm[0], fsb.code[i].imm[1]);
            float r[16][4];
            memset(r, 0, sizeof(r));
            r[0][0] = 0.3f; r[0][1] = 0.3f;
            r[3][0] = r[3][1] = r[3][2] = 0.6f; r[3][3] = 1.0f;
            a3d_prog_run(&fsb, r, tex);
            printf("  shade -> %g %g %g %g skip=%d\n", r[15][0], r[15][1], r[15][2], r[15][3], fsb.skip);
        }
        a3d_clear(c, 0xff101820, 1.0f);
        a3d_set_programs(c, NULL, &fsb);
        a3d_draw_triangles(c, v, n);
        agpu_clear(g, 0xff101820, 1.0f);
        agpu_draw(g, mvp.m, v, n, tex, NULL, FS_BRANCH);
        asurf *gb2 = asurf_new(W, H);
        agpu_read(g, gb2);
        long d2 = 0;
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                uint32_t p = sw->px[y * sw->stride + x], q = gb2->px[y * gb2->stride + x];
                int d = abs((int)((p >> 16) & 0xff) - (int)((q >> 16) & 0xff)) +
                        abs((int)((p >> 8) & 0xff) - (int)((q >> 8) & 0xff)) +
                        abs((int)(p & 0xff) - (int)(q & 0xff));
                if (d > 24) d2++;
            }
        printf("branch/loop: fs %d insns, diff_px=%ld\n", fsb.n, d2);
        if (getenv("DUMP")) {
            FILE *o = fopen("/tmp/branch_sw.ppm", "wb");
            fprintf(o, "P6\n%d %d\n255\n", W, H);
            for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
                uint32_t p = sw->px[y * sw->stride + x];
                fputc((p >> 16) & 0xff, o); fputc((p >> 8) & 0xff, o); fputc(p & 0xff, o);
            }
            fclose(o);
            o = fopen("/tmp/branch_gpu.ppm", "wb");
            fprintf(o, "P6\n%d %d\n255\n", W, H);
            for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
                uint32_t p = gb2->px[y * gb2->stride + x];
                fputc((p >> 16) & 0xff, o); fputc((p >> 8) & 0xff, o); fputc(p & 0xff, o);
            }
            fclose(o);
        }
        if (d2 > (long)W * H * 8 / 100) {
            printf("FAIL 分支/循环着色器与 GPU 不一致\n");
            return 1;
        }
        asurf_free(gb2);
        /* virgl v2：真顶点缓冲 + 索引绘制 + 资源自动绑纹理，和直接调用的结果必须逐像素一致 */
        {
            static uint8_t texbuf[8 * 8 * 4];
            for (int y = 0; y < 8; y++)
                for (int x = 0; x < 8; x++) {
                    uint8_t *q = texbuf + (y * 8 + x) * 4;
                    int on = ((x / 2) + (y / 2)) & 1;
                    q[0] = on ? 230 : 30; q[1] = on ? 60 : 30; q[2] = on ? 50 : 30; q[3] = 255;
                }
            static a3d_vertex quad[4];
            memset(quad, 0, sizeof(quad));
            float P[4][3] = {{-2, -1, 1}, {2, -1, 1}, {2, 1, 1}, {-2, 1, 1}};
            for (int i = 0; i < 4; i++) {
                quad[i].pos[0] = P[i][0]; quad[i].pos[1] = P[i][1]; quad[i].pos[2] = P[i][2];
                quad[i].pos[3] = 1.0f;
                quad[i].nrm[1] = 1.0f;
                quad[i].uv[0] = i == 1 || i == 2 ? 1.0f : 0.0f;
                quad[i].uv[1] = i >= 2 ? 1.0f : 0.0f;
                quad[i].col[0] = quad[i].col[1] = quad[i].col[2] = quad[i].col[3] = 1.0f;
            }
            static float vbuf[4 * 12];
            for (int i = 0; i < 4; i++) {
                float *f = vbuf + i * 12;
                f[0] = quad[i].pos[0]; f[1] = quad[i].pos[1]; f[2] = quad[i].pos[2];
                f[3] = quad[i].nrm[0]; f[4] = quad[i].nrm[1]; f[5] = quad[i].nrm[2];
                f[6] = quad[i].uv[0]; f[7] = quad[i].uv[1];
                f[8] = 1.0f; f[9] = 1.0f; f[10] = 1.0f; f[11] = 1.0f;
            }
            static uint16_t idx[6] = {0, 1, 2, 0, 2, 3};
            atex t2;
            t2.w = 8; t2.h = 8;
            t2.px = malloc(64 * 4);
            for (int i = 0; i < 64; i++)
                t2.px[i] = 0xff000000u | ((uint32_t)texbuf[i * 4] << 16) |
                           ((uint32_t)texbuf[i * 4 + 1] << 8) | texbuf[i * 4 + 2];

            static a3d_vertex refv[6];
            for (int k = 0; k < 6; k++) refv[k] = quad[idx[k]];
            asurf *ref = asurf_new(W, H);
            a3d_ctx *rc = a3d_new(ref, W, H);
            a3d_set_mvp(rc, &mvp);
            a3d_set_texture(rc, &t2);
            a3d_set_cull(rc, 0);
            a3d_clear(rc, 0xff101820, 1.0f);
            long rd = a3d_draw_triangles(rc, refv, 6);
            if (getenv("ISADUMP")) printf("  ref px=%ld tris=%ld mvp0=%g\n", a3d_pixels(rc), rd, mvp.m[0]);

            static uint32_t cmdbuf[128];
            int n = 0;
#define VH(op, l) (cmdbuf[n++] = ((uint32_t)(l) << 16) | (uint32_t)(op))
            VH(0x0f, 17);                      /* SET_MVP */
            for (int k = 0; k < 16; k++) memcpy(&cmdbuf[n++], &mvp.m[k], 4);
            VH(0x0c, 5);                       /* SET_TEXTURE_RESOURCE(addr,w,h) */
            uint64_t ta = 0x3000; memcpy(&cmdbuf[n], &ta, 8); n += 2;
            cmdbuf[n++] = 8; cmdbuf[n++] = 8;
            VH(0x0a, 5);                       /* SET_VERTEX_BUFFERS(addr,stride,n) */
            uint64_t va = 0x1000; memcpy(&cmdbuf[n], &va, 8); n += 2;
            cmdbuf[n++] = 12; cmdbuf[n++] = 4;
            VH(0x0b, 5);                       /* SET_INDEX_BUFFER(addr,count,32bit) */
            uint64_t ia = 0x2000; memcpy(&cmdbuf[n], &ia, 8); n += 2;
            cmdbuf[n++] = 6; cmdbuf[n++] = 0;
            VH(0x06, 4);                       /* DRAW_VBO(mode,start,count,flags) */
            cmdbuf[n++] = 0; cmdbuf[n++] = 0; cmdbuf[n++] = 4; cmdbuf[n++] = 1;
            int miss = 0;
            a3d_clear(c, 0xff101820, 1.0f);
            a3d_set_programs(c, a3d_default_vertex(), a3d_default_fragment());
            a3d_set_texture(c, NULL);
            a3d_set_cull(c, 0);
            agpu_map_state = 1;
            long p0 = a3d_pixels(c);
            int done = a3d_virgl_exec2(c, cmdbuf, n, test_map, vbuf, &miss);
            if (getenv("ISADUMP")) printf("  exec2 px=%ld handled=%d\n", a3d_pixels(c) - p0, done);
            agpu_map_state = 0;
            long d3 = 0;
            for (int y = 0; y < H; y++)
                for (int x = 0; x < W; x++)
                    if (ref->px[y * ref->stride + x] != sw->px[y * sw->stride + x]) d3++;
            /* 函数内联 + 定长数组 + while 展开：同一份 GLSL 再跟 GPU 对一次 */
        const char *FS_FN =
            "#version 300 es\n"
            "precision mediump float;\n"
            "in vec2 vUv; in vec3 vNrm; in vec4 vCol;\n"
            "uniform sampler2D uTex;\n"
            "out vec4 oColor;\n"
            "vec4 tone(vec4 c) {\n"
            "  vec4 t = c * 0.85;\n"
            "  t = t + vec4(0.06, 0.03, 0.10, 0.0);\n"
            "  return t;\n"
            "}\n"
            "void main() {\n"
            "  vec4 c = texture(uTex, vUv) * vCol;\n"
            "  vec4 acc[2];\n"
            "  acc[0] = tone(c);\n"
            "  acc[1] = tone(acc[0]);\n"
            "  c = acc[1];\n"
            "  int k = 0;\n"
            "  while (k < 2) { c = c * 0.95; k = k + 1; }\n"
            "  oColor = c;\n"
            "}\n";
        aprog fsf;
        if (agsl_compile(FS_FN, 1, &fsf) != 0) {
            printf("FAIL 函数/数组/while 编译：%s\n", fsf.error);
            return 1;
        }
        a3d_clear(c, 0xff101820, 1.0f);
        a3d_set_programs(c, NULL, &fsf);
        a3d_draw_triangles(c, v, n);
        agpu_clear(g, 0xff101820, 1.0f);
        agpu_draw(g, mvp.m, v, n, tex, NULL, FS_FN);
        asurf *gb3 = asurf_new(W, H);
        agpu_read(g, gb3);
        long d4 = 0, sum4 = 0;
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                uint32_t p = sw->px[y * sw->stride + x], q = gb3->px[y * gb3->stride + x];
                int dd = abs((int)((p >> 16) & 0xff) - (int)((q >> 16) & 0xff)) +
                         abs((int)((p >> 8) & 0xff) - (int)((q >> 8) & 0xff)) +
                         abs((int)(p & 0xff) - (int)(q & 0xff));
                sum4 += dd;
                if (dd > 24) d4++;
            }
        double mean4 = (double)sum4 / ((double)W * H * 3.0);
        printf("fn/array/while: fs %d insns, diff_px=%ld mean=%.2f\n", fsf.n, d4, mean4);
        if (d4 > (long)W * H * 12 / 100 && mean4 > 2.0) {
            printf("FAIL 函数/数组/while 与 GPU 不一致\n");
            return 1;
        }
        asurf_free(gb3);
        printf("virgl v2: cmd=%d handled=%d miss=%d diff_px=%ld\n", n, done, miss, d3);
            if (getenv("DUMP")) {
                FILE *o = fopen("/tmp/v2_ref.ppm", "wb");
                fprintf(o, "P6\n%d %d\n255\n", W, H);
                for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
                    uint32_t q = ref->px[y * ref->stride + x];
                    fputc((q >> 16) & 0xff, o); fputc((q >> 8) & 0xff, o); fputc(q & 0xff, o);
                }
                fclose(o);
                o = fopen("/tmp/v2_got.ppm", "wb");
                fprintf(o, "P6\n%d %d\n255\n", W, H);
                for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
                    uint32_t q = sw->px[y * sw->stride + x];
                    fputc((q >> 16) & 0xff, o); fputc((q >> 8) & 0xff, o); fputc(q & 0xff, o);
                }
                fclose(o);
            }
            if (done < 5 || miss != 0 || d3 != 0) {
                printf("FAIL virgl v2 顶点缓冲/索引绘制/纹理绑定\n");
                return 1;
            }
            free(t2.px);
            asurf_free(ref);
            a3d_free(rc);
        }
        printf("PASS software == GPU, virgl CLEAR ok\n");
        asurf_free(gb);
    }
    agpu_free(g);
    a3d_free(c);
    free(tex->px);
    free(tex);
    asurf_free(sw);
    return 0;
}