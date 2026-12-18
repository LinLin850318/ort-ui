/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Aurora 场景自检：合成一张画面 → PPM + 校验和；可选起 VNC 服务。 */
#include "aurora.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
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

static asurf *texture(int w, int h)
{
    asurf *t = asurf_new(w, h);
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            /* 棋盘 + 斜向渐变，缩放/旋转时一眼能看出采样质量 */
            int check = ((x / 16) + (y / 16)) & 1;
            uint8_t r = (uint8_t)(x * 255 / (w - 1));
            uint8_t g = (uint8_t)(y * 255 / (h - 1));
            uint8_t b = check ? 200 : 40;
            t->px[y * t->stride + x] = 0xff000000u | ((uint32_t)r << 16) | ((uint32_t)g << 8) | b;
        }
    return t;
}

int main(int argc, char **argv)
{
    const char *ppm = NULL;
    int vnc_port = 0;
    int frames = 1;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--ppm") && i + 1 < argc) ppm = argv[++i];
        else if (!strcmp(argv[i], "--vnc") && i + 1 < argc) vnc_port = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--frames") && i + 1 < argc) frames = atoi(argv[++i]);
    }

    asurf *s = asurf_new(640, 360);
    asurf *tex = texture(128, 128);
    if (!s || !tex) return 2;

    vnc_server *vs = NULL;
    if (vnc_port > 0) {
        vs = vnc_start(vnc_port, s);
        if (!vs) { fprintf(stderr, "vnc: %s\n", vnc_last_error()); return 3; }
        fprintf(stderr, "aurora: vnc 127.0.0.1:%d\n", vnc_port);
    }

    for (int f = 0; f < frames; f++) {
        a_gradient(s, 0, 0, s->w, s->h, 0xff101a2c, 0xff05070d);

        asurf_clip(s, 0, 0, s->w, s->h);
        a_fill_round(s, 24, 24, s->w - 48, 120, 20, 0x40ffffffu);
        a_fill_round(s, 24, 24, s->w - 48, 120, 20, 0x20a0d8ffu);

        /* 纹理：一份原尺寸，一份放大 2.5 倍，一份旋转 */
        a_blit(s, tex, 40, 160, 255);
        a_blit_scaled(s, tex, 190, 160, 320, 160, 235);

        float angle = 0.35f + (float)f * 0.05f;
        float ca = cosf(angle) * 0.6f, sa = sinf(angle) * 0.6f;
        float m[6] = { ca, -sa, 540.0f, sa, ca, 200.0f };
        a_blit_affine(s, tex, m, 220);

        a_circle(s, 90, 84, 34, 0xff3ea0ff);
        a_circle(s, 90, 84, 22, 0xff9fd0ff);
        a_line(s, 140, 60, 520, 60, 0x80ffffffu);
        a_fill(s, 140, 76, 220, 8, 0xff2b6fff);
        a_fill(s, 140, 90, 140, 8, 0xff66d18b);

        vnc_dirty(vs, 0, 0, s->w, s->h);
        if (vs) for (int t = 0; t < 50; t++) vnc_pump(vs, 10);
    }

    printf("cs=%08x\n", checksum(s));
    if (ppm) {
        FILE *o = fopen(ppm, "wb");
        if (!o) return 4;
        fprintf(o, "P6\n%d %d\n255\n", s->w, s->h);
        for (int y = 0; y < s->h; y++)
            for (int x = 0; x < s->w; x++) {
                uint32_t p = s->px[y * s->stride + x];
                uint8_t rgb[3] = { (uint8_t)(p >> 16), (uint8_t)(p >> 8), (uint8_t)p };
                fwrite(rgb, 1, 3, o);
            }
        fclose(o);
    }
    if (vs) vnc_stop(vs);
    asurf_free(tex);
    asurf_free(s);
    return 0;
}
