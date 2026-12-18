/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Aurora3D 自检：旋转立方体 + 地面 + 纹理 + 双光源 → PPM + 校验和。
 * 三维路径不经任何 GL，属于引擎自己的光栅器；VNC 可选。 */
#include "a3d.h"
#include "agl.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

static uint32_t checksum(const asurf *s)
{
    uint32_t h = 2166136261u;
    for (int y = 0; y < s->h; y++)
        for (int x = 0; x < s->w; x++) {
            uint32_t p = s->px[y * s->stride + x];
            for (int i = 0; i < 4; i++) { h ^= (p >> (i * 8)) & 0xff; h *= 16777619u; }
        }
    return h;
}

static void quad(a3d_vertex *v, int *n, const float c[4][3], const float nrm[3], uint32_t col)
{
    const int order[6] = {0, 1, 2, 0, 2, 3};
    for (int i = 0; i < 6; i++) {
        a3d_vertex *o = &v[(*n)++];
        int k = order[i];
        o->pos[0] = c[k][0]; o->pos[1] = c[k][1]; o->pos[2] = c[k][2]; o->pos[3] = 1.0f;
        memcpy(o->nrm, nrm, sizeof(float) * 3);
        o->uv[0] = (i == 0 || i == 3 || i == 5) ? 0.0f : 1.0f;
        o->uv[1] = (i < 2 || i == 3) ? 0.0f : 1.0f;
        o->col[0] = ((col >> 16) & 0xff) / 255.0f;
        o->col[1] = ((col >> 8) & 0xff) / 255.0f;
        o->col[2] = (col & 0xff) / 255.0f;
        o->col[3] = 1.0f;
    }
}

static atex *make_tex(int w, int h)
{
    atex *t = malloc(sizeof(*t));
    t->w = w; t->h = h;
    t->px = malloc(sizeof(uint32_t) * (size_t)w * h);
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            int check = ((x / 8) + (y / 8)) & 1;
            uint32_t r = (uint32_t)(x * 255 / (w - 1));
            uint32_t g = (uint32_t)(y * 255 / (h - 1));
            uint32_t b = check ? 0xd0 : 0x30;
            t->px[y * w + x] = 0xff000000u | (r << 16) | (g << 8) | b;
        }
    return t;
}

int main(int argc, char **argv)
{
    const char *ppm = NULL;
    int vnc_port = 0, frames = 1, use_gpu = 0;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--ppm") && i + 1 < argc) ppm = argv[++i];
        else if (!strcmp(argv[i], "--vnc") && i + 1 < argc) vnc_port = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--frames") && i + 1 < argc) frames = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--gpu")) use_gpu = 1;
    }

    asurf *s = asurf_new(640, 360);
    atex *tex = make_tex(128, 128);
    a3d_ctx *c = a3d_new(s, s->w, s->h);
    if (!s || !tex || !c) return 2;

    agpu *gp = use_gpu ? agpu_new(s->w, s->h) : NULL;
    asurf *gs = use_gpu ? asurf_new(s->w, s->h) : NULL;
    if (use_gpu) {
        if (!agpu_ok(gp)) fprintf(stderr, "gpu: %s\n", agpu_error(gp));
        else fprintf(stderr, "gpu: %s\n", agpu_renderer(gp));
    }

    vnc_server *vs = NULL;
    if (vnc_port > 0) {
        vs = vnc_start(vnc_port, s);
        if (!vs) { fprintf(stderr, "vnc: %s\n", vnc_last_error()); return 3; }
        fprintf(stderr, "aurora3d: vnc 127.0.0.1:%d\n", vnc_port);
    }

    for (int f = 0; f < frames; f++) {
        float ang = frames > 1 ? 360.0f * f / frames : 32.0f;
        amat4 proj, view, model, mv, mvp;
        float eye[3] = {2.4f, 1.9f, 3.2f};
        float at[3] = {0, 0.45f, 0};
        float up[3] = {0, 1, 0};
        a3d_mat_perspective(&proj, 52.0f, (float)s->w / s->h, 0.2f, 40.0f);
        a3d_mat_lookat(&view, eye, at, up);
        a3d_mat_rotate(&model, 0, 1, 0.3f, ang);
        a3d_mat_mul(&mv, &view, &model);
        a3d_mat_mul(&mvp, &proj, &mv);

        float light[3] = {-0.45f, 0.75f, 0.55f};
        a3d_clear(c, 0xff0a1020, 1.0f);
        a3d_set_mvp(c, &mvp);
        a3d_set_texture(c, tex);
        a3d_set_light(c, light, 0.28f, 0xffffffff);
        a3d_set_cull(c, 0);

        a3d_vertex v[64];
        int n = 0;
        /* 立方体：六个面各四个角，逆时针（从外面看） */
        const float X = 0.55f;
        struct { float n[3]; float c[4][3]; } faces[6] = {
            {{0,0,1},  {{-X,-X, X},{ X,-X, X},{ X, X, X},{-X, X, X}}},
            {{0,0,-1}, {{ X,-X,-X},{-X,-X,-X},{-X, X,-X},{ X, X,-X}}},
            {{1,0,0},  {{ X,-X, X},{ X,-X,-X},{ X, X,-X},{ X, X, X}}},
            {{-1,0,0}, {{-X,-X,-X},{-X,-X, X},{-X, X, X},{-X, X,-X}}},
            {{0,1,0},  {{-X, X, X},{ X, X, X},{ X, X,-X},{-X, X,-X}}},
            {{0,-1,0}, {{-X,-X,-X},{ X,-X,-X},{ X,-X, X},{-X,-X, X}}},
        };
        for (int fc = 0; fc < 6; fc++) {
            float cc[4][3];
            for (int k = 0; k < 4; k++) {
                cc[k][0] = faces[fc].c[k][0];
                cc[k][1] = faces[fc].c[k][1];
                cc[k][2] = faces[fc].c[k][2];
            }
            quad(v, &n, cc, faces[fc].n, 0xffffffff);
        }
        a3d_draw_triangles(c, v, n);

        /* 地面：法线朝上，灰蓝色，用来验证深度与透视校正 */
        amat4 gproj, gview, gmodel, gmv, gmvp;
        a3d_mat_perspective(&gproj, 52.0f, (float)s->w / s->h, 0.2f, 40.0f);
        a3d_mat_lookat(&gview, eye, at, up);
        a3d_mat_scale(&gmodel, 1, 1, 1);
        a3d_mat_mul(&gmv, &gview, &gmodel);
        a3d_mat_mul(&gmvp, &gproj, &gmv);
        a3d_set_mvp(c, &gmvp);
        const float gn[3] = {0, 1, 0};
        float gc[4][3] = {{-1.6f,0,-1.6f},{1.6f,0,-1.6f},{1.6f,0,1.6f},{-1.6f,0,1.6f}};
        int gn2 = 0;
        a3d_vertex gv[8];
        quad(gv, &gn2, gc, gn, 0xff50607a);
        a3d_draw_triangles(c, gv, gn2);

        if (gs && agpu_ok(gp)) {
            agpu_clear(gp, 0xff0a1020, 1.0f);
            agpu_draw(gp, mvp.m, v, n, tex, NULL, NULL);
            agpu_draw(gp, gmvp.m, gv, gn2, tex, NULL, NULL);
            agpu_read(gp, gs);
            if (ppm && f == 0) {
                char gp2[512];
                snprintf(gp2, sizeof(gp2), "%s.gpu.ppm", ppm);
                FILE *o = fopen(gp2, "wb");
                if (o) {
                    fprintf(o, "P6\n%d %d\n255\n", gs->w, gs->h);
                    for (int y = 0; y < gs->h; y++)
                        for (int x = 0; x < gs->w; x++) {
                            uint32_t p = gs->px[y * gs->stride + x];
                            fputc((p >> 16) & 0xff, o); fputc((p >> 8) & 0xff, o); fputc(p & 0xff, o);
                        }
                    fclose(o);
                }
            }
            long diff = 0;
            double sum = 0;
            for (int y = 0; y < s->h; y++)
                for (int x = 0; x < s->w; x++) {
                    uint32_t a = s->px[y * s->stride + x], b = gs->px[y * gs->stride + x];
                    int dr = (int)((a >> 16) & 0xff) - (int)((b >> 16) & 0xff);
                    int dg = (int)((a >> 8) & 0xff) - (int)((b >> 8) & 0xff);
                    int db = (int)(a & 0xff) - (int)(b & 0xff);
                    int d = abs(dr) + abs(dg) + abs(db);
                    if (d > 24) diff++;
                    sum += d;
                }
            printf("gpu  cs=%08x diff_px=%ld/%.0f mean=%.2f\n",
                   checksum(gs), diff, (double)s->w * s->h, sum / ((double)s->w * s->h * 3));
        }

        if (ppm && f == 0) {
            FILE *o = fopen(ppm, "wb");
            if (o) {
                fprintf(o, "P6\n%d %d\n255\n", s->w, s->h);
                for (int y = 0; y < s->h; y++)
                    for (int x = 0; x < s->w; x++) {
                        uint32_t p = s->px[y * s->stride + x];
                        fputc((p >> 16) & 0xff, o); fputc((p >> 8) & 0xff, o); fputc(p & 0xff, o);
                    }
                fclose(o);
            }
        }
        printf("frame %d px=%ld cs=%08x\n", f, a3d_pixels(c), checksum(s));
        if (vs) {
            vnc_dirty(vs, 0, 0, s->w, s->h);
            vnc_pump(vs, 30);
        }
    }
    a3d_free(c);
    free(tex->px); free(tex);
    if (vs) vnc_stop(vs);
    asurf_free(s);
    return 0;
}
