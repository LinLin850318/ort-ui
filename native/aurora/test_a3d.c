/* Aurora3D 回归：软件光栅 vs GPU(GLES3+GLSL) 同场景对比 + virgl-lite 命令解码。
 * 跑法：./a3d_test  （没有 EGL 的机器只跑软件部分，GPU 段标记 SKIP） */
#include "a3d.h"
#include "agl.h"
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