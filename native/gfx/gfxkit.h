/* SPDX-License-Identifier: GPL-3.0-or-later */
/* gfxkit.h —— 客机侧画图小工具（帧缓冲 + 圆角矩形 + TTF 文字）。
 *
 * mocomp（合成器）和 gapp（客机里的应用）都用它，所以抽出来放一处。
 * 只依赖 stb_truetype + libc，静态链接后自成一体，不碰 Android 的图形栈。
 */
#ifndef ORTUI_GFXKIT_H
#define ORTUI_GFXKIT_H

#define _GNU_SOURCE 1
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <math.h>

#define STB_TRUETYPE_IMPLEMENTATION
#include "../../third_party/stb/stb_truetype.h"

typedef struct {
    int w, h;
    unsigned char *px;   /* RGB24 */
} FB;

static void fb_alloc(FB *fb, int w, int h)
{
    fb->w = w;
    fb->h = h;
    fb->px = (unsigned char *)calloc((size_t)w * h * 3 + 8, 1);
}

static inline void put_px(FB *fb, int x, int y, int r, int g, int b)
{
    if (x < 0 || y < 0 || x >= fb->w || y >= fb->h) return;
    unsigned char *p = fb->px + ((size_t)y * fb->w + x) * 3;
    p[0] = (unsigned char)r;
    p[1] = (unsigned char)g;
    p[2] = (unsigned char)b;
}

static inline void blend_px(FB *fb, int x, int y, int r, int g, int b, int a)
{
    if (a <= 0) return;
    if (x < 0 || y < 0 || x >= fb->w || y >= fb->h) return;
    if (a >= 255) { put_px(fb, x, y, r, g, b); return; }
    unsigned char *p = fb->px + ((size_t)y * fb->w + x) * 3;
    p[0] = (unsigned char)((r * a + p[0] * (255 - a)) / 255);
    p[1] = (unsigned char)((g * a + p[1] * (255 - a)) / 255);
    p[2] = (unsigned char)((b * a + p[2] * (255 - a)) / 255);
}

static void fill_rect(FB *fb, int x, int y, int w, int h, int r, int g, int b)
{
    for (int j = y; j < y + h; j++)
        for (int i = x; i < x + w; i++) put_px(fb, i, j, r, g, b);
}

static void vgrad(FB *fb, int x, int y, int w, int h,
                  int r0, int g0, int b0, int r1, int g1, int b1)
{
    if (h <= 0) return;
    for (int j = 0; j < h; j++) {
        double t = (double)j / (double)(h > 1 ? h - 1 : 1);
        int r = (int)(r0 + (r1 - r0) * t);
        int g = (int)(g0 + (g1 - g0) * t);
        int b = (int)(b0 + (b1 - b0) * t);
        for (int i = x; i < x + w; i++) put_px(fb, i, y + j, r, g, b);
    }
}

/* 圆角矩形，2x2 超采样，边缘不毛 */
static void round_rect(FB *fb, int x, int y, int w, int h, int rad,
                       int r, int g, int b, int alpha)
{
    if (rad * 2 > w) rad = w / 2;
    if (rad * 2 > h) rad = h / 2;
    for (int j = 0; j < h; j++) {
        for (int i = 0; i < w; i++) {
            int cov = 0;
            for (int sy = 0; sy < 2; sy++) {
                for (int sx = 0; sx < 2; sx++) {
                    double px = i + 0.25 + sx * 0.5;
                    double py = j + 0.25 + sy * 0.5;
                    double cx = px < rad ? rad : (px > w - rad ? w - rad : px);
                    double cy = py < rad ? rad : (py > h - rad ? h - rad : py);
                    double dx = px - cx, dy = py - cy;
                    if (dx * dx + dy * dy <= (double)rad * rad + 0.001) cov++;
                }
            }
            if (cov) blend_px(fb, x + i, y + j, r, g, b, alpha * cov / 4);
        }
    }
}

static void round_stroke(FB *fb, int x, int y, int w, int h, int rad, int th,
                         int r, int g, int b, int alpha)
{
    round_rect(fb, x, y, w, h, rad, r, g, b, alpha);
    round_rect(fb, x + th, y + th, w - th * 2, h - th * 2,
               rad - th > 0 ? rad - th : 0, 0, 0, 0, 0);
}

typedef struct {
    unsigned char *data;
    stbtt_fontinfo info;
    int ok;
} Font;

static unsigned char *gk_read_file(const char *path, size_t *out_len)
{
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (n <= 0) { fclose(f); return NULL; }
    unsigned char *d = (unsigned char *)malloc((size_t)n);
    if (!d) { fclose(f); return NULL; }
    size_t got = fread(d, 1, (size_t)n, f);
    fclose(f);
    if (got != (size_t)n) { free(d); return NULL; }
    if (out_len) *out_len = got;
    return d;
}

static int font_try(Font *f, const char *path)
{
    size_t len = 0;
    unsigned char *d = gk_read_file(path, &len);
    if (!d) return 0;
    int off = stbtt_GetFontOffsetForIndex(d, 0);
    if (off < 0 || !stbtt_InitFont(&f->info, d, off)) { free(d); return 0; }
    f->data = d;
    f->ok = 1;
    return 1;
}

static unsigned utf8_next(const char **s)
{
    const unsigned char *p = (const unsigned char *)*s;
    unsigned c = p[0];
    if (c < 0x80) { *s += 1; return c; }
    if ((c & 0xE0) == 0xC0) { *s += 2; return ((c & 0x1F) << 6) | (p[1] & 0x3F); }
    if ((c & 0xF0) == 0xE0) { *s += 3; return ((c & 0x0F) << 12) | ((p[1] & 0x3F) << 6) | (p[2] & 0x3F); }
    if ((c & 0xF8) == 0xF0) { *s += 4; return ((c & 0x07) << 18) | ((p[1] & 0x3F) << 12) | ((p[2] & 0x3F) << 6) | (p[3] & 0x3F); }
    *s += 1;
    return '?';
}

static int font_has(const Font *f, unsigned cp)
{
    return f->ok && stbtt_FindGlyphIndex(&f->info, (int)cp) > 0;
}

static int text_width(FB *fb, Font *f, Font *fb2, int px, const char *s)
{
    (void)fb;
    int wsum = 0;
    const char *p = s;
    while (*p) {
        unsigned cp = utf8_next(&p);
        Font *use = font_has(f, cp) ? f : (fb2 && font_has(fb2, cp) ? fb2 : f);
        int adv = 0, lsb = 0;
        stbtt_GetCodepointHMetrics(&use->info, (int)cp, &adv, &lsb);
        double usc = stbtt_ScaleForPixelHeight(&use->info, (float)px);
        wsum += (int)(adv * usc);
    }
    return wsum;
}

/* align: 0 左 1 中 2 右；y 是基线 */
static void draw_text(FB *fb, Font *f, Font *fb2, int x, int y, int px,
                      int r, int g, int b, int alpha, int align, const char *s)
{
    if (!f->ok) return;
    int w = text_width(fb, f, fb2, px, s);
    if (align == 1) x -= w / 2;
    else if (align == 2) x -= w;
    const char *p = s;
    int cx = x;
    while (*p) {
        unsigned cp = utf8_next(&p);
        Font *use = font_has(f, cp) ? f : (fb2 && font_has(fb2, cp) ? fb2 : f);
        double usc = stbtt_ScaleForPixelHeight(&use->info, (float)px);
        int adv = 0, lsb = 0;
        stbtt_GetCodepointHMetrics(&use->info, (int)cp, &adv, &lsb);
        int gi = stbtt_FindGlyphIndex(&use->info, (int)cp);
        if (gi > 0) {
            int gw = 0, gh = 0, gx = 0, gy = 0;
            unsigned char *bm = stbtt_GetCodepointBitmap(&use->info, 0, (float)usc,
                                                         (int)cp, &gw, &gh, &gx, &gy);
            if (bm) {
                int ox = cx + gx, oy = y + gy;
                for (int j = 0; j < gh; j++)
                    for (int i = 0; i < gw; i++) {
                        int a = bm[j * gw + i];
                        if (a) blend_px(fb, ox + i, oy + j, r, g, b, a * alpha / 255);
                    }
                stbtt_FreeBitmap(bm, NULL);
            }
        }
        cx += (int)(adv * usc);
    }
}

/* 读 PPM(P6) 到帧缓冲，尺寸由文件头决定 */
static int read_ppm(const char *path, FB *fb)
{
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    char magic[3] = {0};
    int w = 0, h = 0, maxv = 0;
    if (fscanf(f, "%2s %d %d %d", magic, &w, &h, &maxv) != 4 || strcmp(magic, "P6") != 0 ||
        w <= 0 || h <= 0 || w > 8192 || h > 8192) {
        fclose(f);
        return -1;
    }
    fgetc(f);   /* 头部后那一个空白 */
    fb_alloc(fb, w, h);
    if (!fb->px) { fclose(f); return -1; }
    size_t want = (size_t)w * h * 3;
    size_t got = fread(fb->px, 1, want, f);
    fclose(f);
    return got == want ? 0 : -1;
}

static void write_ppm(const char *path, FB *fb)
{
    FILE *f = fopen(path, "wb");
    if (!f) return;
    fprintf(f, "P6\n%d %d\n255\n", fb->w, fb->h);
    fwrite(fb->px, 1, (size_t)fb->w * fb->h * 3, f);
    fclose(f);
}

#endif /* ORTUI_GFXKIT_H */